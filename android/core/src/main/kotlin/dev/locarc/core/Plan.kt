package dev.locarc.core

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToLong

// The Sweep plan as the control document carries it, and what the phone derives from it. The
// slices match convex/lib/config.ts: each segment splits into 5 MHz slices from its start.

data class Segment(
    val startHz: Long,
    val endHz: Long,
)

data class SweepPlan(
    val segments: List<Segment>,
    val rasterHz: Long,
) {
    /** The plan's 5 MHz slices, in order: each segment from its start, the last one shorter. */
    val slices: List<Segment> =
        segments.flatMap { s ->
            generateSequence(s.startHz) { it + SLICE_HZ }
                .takeWhile { it < s.endHz }
                .map { Segment(it, minOf(s.endHz, it + SLICE_HZ)) }
                .toList()
        }

    /** Index of the slice holding a frequency, or −1 outside the plan. */
    fun sliceOf(freqHz: Double): Int {
        var i = 0
        for (s in segments) {
            val n = ceil((s.endHz - s.startHz).toDouble() / SLICE_HZ).toInt()
            if (freqHz >= s.startHz && freqHz < s.endHz) return i + ((freqHz - s.startHz) / SLICE_HZ).toInt()
            i += n
        }
        return -1
    }

    /** Channel numbers the plan covers, per segment: [first, last). */
    val channelRanges: List<LongRange> =
        segments.map { s ->
            val first = (s.startHz.toDouble() / rasterHz).roundToLong()
            val last = (s.endHz.toDouble() / rasterHz).roundToLong()
            first until last
        }

    val channelCount: Int = channelRanges.sumOf { (it.last - it.first + 1).toInt() }

    /** Dense index of a channel number in the plan, or −1. */
    fun channelIndex(ch: Long): Int {
        var base = 0
        for (r in channelRanges) {
            if (ch in r) return base + (ch - r.first).toInt()
            base += (r.last - r.first + 1).toInt()
        }
        return -1
    }

    /** Channel number of a dense index. */
    fun channelAt(index: Int): Long {
        var rest = index
        for (r in channelRanges) {
            val n = (r.last - r.first + 1).toInt()
            if (rest < n) return r.first + rest
            rest -= n
        }
        error("index $index outside the plan")
    }

    /**
     * The ranges INIT_SWEEP is given, in whole MHz, [start, end): each a multiple of the 20 MHz
     * step, so a range runs on past its segment's end. Segments closer than that are swept as one
     * range (as two, the first would cover the second's Channels again every pass), and libhackrf
     * takes at most [max] ranges: beyond that the closest neighbours are joined.
     */
    fun sweepRanges(max: Int = MAX_RANGES): List<Pair<Int, Int>> {
        val step = (TUNE_HZ / 1_000_000).toInt()
        val r = segments.map { (it.startHz / 1_000_000).toInt() to ceil(it.endHz / 1e6).toInt() }.sortedBy { it.first }.toMutableList()

        fun end(i: Int) = r[i].first + maxOf(1, ceil((r[i].second - r[i].first).toDouble() / step).toInt()) * step
        while (true) {
            val overrun = (0 until r.size - 1).firstOrNull { r[it + 1].first < end(it) }
            val i = overrun ?: if (r.size > max) (0 until r.size - 1).minBy { r[it + 1].first - r[it].second } else break
            r[i] = r[i].first to maxOf(r[i].second, r[i + 1].second)
            r.removeAt(i + 1)
        }
        return r.indices.map { r[it].first to end(it) }
    }

    fun tuneCount(): Int = segments.sumOf { maxOf(1, ceil((it.endHz - it.startHz).toDouble() / TUNE_HZ).toInt()) }

    /** One pass over every segment, as measured (about 0.15 s for the bug bands). */
    fun passMs(): Double = tuneCount() * TUNE_MS

    /**
     * Within ±2 Channels of a 20 MHz multiple: the HackRF's own clock spurs. They sit on the
     * multiples as the HackRF tunes them, so a [ppm] correction moves them with every other Channel.
     */
    fun isSpur(
        ch: Long,
        ppm: Double = 0.0,
    ): Boolean {
        val f = ch * rasterHz / (1 - ppm * 1e-6)
        val nearest = Math.round(f / SPUR_EVERY_HZ) * SPUR_EVERY_HZ
        // A moved spur falls between two Channel centres: every Channel that reaches as near to it
        // as those ±2 do uncorrected, which is one more.
        return abs(f - nearest) < (SPUR_MASK_CHANNELS + 1) * rasterHz
    }

    companion object {
        const val SLICE_HZ = 5_000_000L
        const val TUNE_HZ = 20_000_000L
        const val MAX_RANGES = 10
        const val TUNE_MS = 2.7
        const val SPUR_EVERY_HZ = 20_000_000L
        const val SPUR_MASK_CHANNELS = 2
    }
}

/** What the control document says about the current Run. */
data class RunInfo(
    val runId: String,
    val number: Int,
    val startsAt: Long,
    val periodMs: Long,
    val plan: SweepPlan,
    val fixWindowMs: Long,
    val uploadMarginMs: Long,
    val burstEndsAt: Long?,
) {
    fun boundary(k: Long): Long = startsAt + k * periodMs

    /** The Scan whose slot contains `now` (−1 before the Run starts). */
    fun scanAt(now: Long): Long = Math.floorDiv(now - startsAt, periodMs)

    /** Whether Scan k belongs to the Run (bursts stop at their end). */
    fun inRun(k: Long): Boolean = k >= 0 && (burstEndsAt == null || boundary(k) < burstEndsAt)
}
