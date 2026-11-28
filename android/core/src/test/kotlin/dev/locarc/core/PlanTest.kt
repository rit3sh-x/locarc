package dev.locarc.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What the driver asks the HackRF to sweep for a plan. */
class PlanTest {
    private fun ranges(vararg mhz: Pair<Long, Long>) =
        SweepPlan(mhz.map { Segment(it.first * 1_000_000, it.second * 1_000_000) }, 12_500).sweepRanges()

    @Test
    fun `each segment is swept in whole 20 MHz steps from its whole-MHz start`() {
        assertEquals(listOf(400 to 420), ranges(400L to 420L))
        assertEquals(listOf(433 to 453), SweepPlan(listOf(Segment(433_050_000, 434_790_000)), 12_500).sweepRanges())
        assertEquals(listOf(88 to 108, 430 to 450, 863 to 883), ranges(88L to 108L, 430L to 440L, 863L to 870L))
    }

    @Test
    fun `segments a sweep step would run across are swept as one range`() {
        assertEquals(listOf(430 to 470), ranges(430L to 440L, 445L to 460L))
        assertEquals(listOf(100 to 140), ranges(100L to 122L, 123L to 130L))
        assertEquals(listOf(863 to 883), ranges(863L to 870L, 870L to 876L))
        // Back to back on the step grid, nothing is covered twice.
        assertEquals(listOf(430 to 450, 450 to 470), ranges(430L to 450L, 450L to 470L))
    }

    @Test
    fun `the spur mask moves with the ppm correction`() {
        val plan = SweepPlan(listOf(Segment(5_790_000_000, 5_810_000_000)), 12_500)
        val at = 5_800_000_000 / 12_500
        val near = at - 10..at + 10
        assertEquals((at - 2..at + 2).toList(), near.filter { plan.isSpur(it) })
        // 8 ppm at 5.8 GHz: 46.4 kHz down, to between two Channel centres.
        assertEquals((at - 6..at - 1).toList(), near.filter { plan.isSpur(it, 8.0) })
    }

    @Test
    fun `more segments than libhackrf takes ranges are joined, closest first, and never overlap`() {
        // Ten segments 100 MHz apart, and an eleventh 30 MHz after the last.
        val r = ranges(*Array(10) { 100L + 100 * it to 110L + 100 * it }, 1_040L to 1_050L)
        assertEquals(10, r.size)
        assertEquals(100 to 120, r.first())
        assertEquals(1_000 to 1_060, r.last())
        assertTrue(r.zipWithNext().all { (a, b) -> a.second <= b.first }, "$r")
    }
}
