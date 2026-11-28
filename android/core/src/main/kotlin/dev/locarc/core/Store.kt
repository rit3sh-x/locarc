package dev.locarc.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import kotlin.math.abs

/** Wall-clock time, injectable so tests drive it. */
fun interface Clock {
    fun now(): Long
}

/**
 * The phone's clock is never trusted alone (the spike phone's was 20 days off). Each sync gives
 * a sample: offset = server time − the midpoint of send and receive, ± half the round trip; the
 * uncertainty then grows by a 50 ppm drift bound. The lowest-uncertainty sample wins, until one
 * contradicts it: then the phone's clock was stepped (automatic time, a user) and the newer holds.
 */
class ClockSync(
    private val local: Clock,
) : Clock {
    var offsetMs = 0.0
        private set
    private var sampleUncertainty = UNKNOWN_MS
    private var sampleAt = 0L

    fun sample(
        sentAt: Long,
        receivedAt: Long,
        serverTime: Long,
    ) {
        // The phone's clock stepped back during the request: it says nothing about the offset.
        if (receivedAt < sentAt) return
        val uncertainty = (receivedAt - sentAt) / 2.0 + 1
        val offset = serverTime - (sentAt + receivedAt) / 2.0
        val current = uncertaintyMs()
        if (uncertainty <= current || abs(offset - offsetMs) > uncertainty + current) {
            offsetMs = offset
            sampleUncertainty = uncertainty
            sampleAt = receivedAt
        }
    }

    fun uncertaintyMs(): Double =
        if (sampleUncertainty >= UNKNOWN_MS) UNKNOWN_MS else sampleUncertainty + abs(local.now() - sampleAt) * DRIFT

    /** Corrected time: what every Scan boundary is computed on. */
    override fun now(): Long = local.now() + Math.round(offsetMs)

    fun restore(
        offset: Double,
        uncertainty: Double,
        at: Long,
    ) {
        offsetMs = offset
        sampleUncertainty = uncertainty
        sampleAt = at
    }

    fun snapshot() = Triple(offsetMs, sampleUncertainty, sampleAt)

    companion object {
        const val DRIFT = 50e-6
        const val UNKNOWN_MS = 3_600_000.0
    }
}

/**
 * Everything the phone must not lose, as plain files: one per item, written to a temporary name
 * and renamed. Send order: the newest Reading, calibration results, error reports, then the
 * backlog oldest first, at most 256 KB and 250 Readings per sync. Items older than 24 h are
 * dropped and counted.
 */
class Outbox(
    private val dir: File,
    private val clock: Clock,
) {
    private val json = Json { ignoreUnknownKeys = true }

    init {
        dir.mkdirs()
    }

    private fun write(
        name: String,
        body: String,
    ) {
        val tmp = File(dir, "$name.tmp")
        tmp.writeText(body)
        check(tmp.renameTo(File(dir, name))) { "outbox rename failed: $name" }
    }

    private fun files(prefix: String) =
        dir.listFiles { f -> f.name.startsWith(prefix) && f.name.endsWith(".json") }.orEmpty().sortedBy {
            it.name
        }

    private fun stamp() = clock.now().toString().padStart(15, '0')

    fun putReading(r: ReadingUpload) = write("r-${stamp()}-${r.runId}-${r.k}.json", r.toJson().toString())

    fun putCalibration(c: CalibrationResult) = write("c-${stamp()}-${c.session}.json", c.toJson().toString())

    fun putError(e: ErrorReport) {
        if (files("e-").size >= MAX_ERRORS) return
        write("e-${stamp()}-${(0..9999).random()}.json", e.toJson().toString())
    }

    private fun stampOf(f: File) = f.name.substring(2, 17).toLongOrNull() ?: 0L

    private fun old(f: File) = clock.now() - stampOf(f) > MAX_AGE_MS

    /**
     * Readings older than 24 h as the clock stands. They are held back from a sync, and dropped by
     * [expire] only if its reply leaves them that old: a wall clock set right under a learned
     * offset makes the whole backlog look days old until a sync corrects it.
     */
    fun stale(): List<File> = files("r-").filter(::old)

    /** Drops those of [held] still older than 24 h; returns how many. */
    fun expire(held: List<File>): Int {
        val gone = held.filter(::old)
        gone.forEach { it.delete() }
        return gone.size
    }

    data class Batch(
        val readings: List<Pair<File, ReadingUpload>>,
        val calibration: List<Pair<File, CalibrationResult>>,
        val errors: List<Pair<File, ErrorReport>>,
    )

    /**
     * One queued item. A file that can't be read (cut short by a power loss) or sent is deleted:
     * retried, it would fail every sync after it.
     */
    private fun <T : Any> read(
        f: File,
        parse: (JsonObject) -> T?,
    ): Pair<File, T>? {
        val item = runCatching { parse(json.parseToJsonElement(f.readText()).jsonObject) }.getOrNull()
        if (item == null) f.delete()
        return item?.let { f to it }
    }

    fun next(held: List<File> = emptyList()): Batch {
        val readings = files("r-") - held.toSet()
        val ordered = listOfNotNull(readings.lastOrNull()) + readings.dropLast(1)
        var bytes = 0
        val batch = mutableListOf<Pair<File, ReadingUpload>>()
        for (f in ordered) {
            if (batch.size >= MAX_BATCH_READINGS) break
            val r = read(f, ::readingUploadFromJson) ?: continue
            if (batch.isNotEmpty() && bytes + r.second.payload.size > MAX_BATCH_BYTES) break
            bytes += r.second.payload.size
            batch += r
        }
        val calibration =
            files("c-").mapNotNull { f ->
                read(f) { o ->
                    // −Infinity and NaN are not JSON: a body carrying them is refused whole.
                    CalibrationResult(o.s("session")!!, o.d("powerDbm")!!, o.d("freqOffsetHz")!!)
                        .takeIf { it.powerDbm.isFinite() && it.freqOffsetHz.isFinite() }
                }
            }
        val errors =
            files("e-").take(10).mapNotNull { f ->
                read(f) { o -> ErrorReport(o.s("kind")!!, o.s("message")!!, o.s("stack"), o.s("context")!!) }
            }
        return Batch(batch, calibration, errors)
    }

    fun depth(): Int = files("r-").size + files("c-").size + files("e-").size

    fun oldestAgeS(): Double {
        val oldest = (files("r-") + files("c-") + files("e-")).minOfOrNull { stampOf(it) } ?: return 0.0
        return (clock.now() - oldest) / 1000.0
    }

    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }

    companion object {
        const val MAX_BATCH_BYTES = 256 * 1024

        /** The backend refuses a sync of more than 300 Readings; small ones fit 256 KB many times over. */
        const val MAX_BATCH_READINGS = 250
        const val MAX_AGE_MS = 24 * 3_600_000L
        const val MAX_ERRORS = 50
    }
}

/** Small persistent state (JSON): what survives a restart besides the outbox and the secret. */
class StateFile(
    private val file: File,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private var cache: JsonObject = runCatching { json.parseToJsonElement(file.readText()).jsonObject }.getOrElse { JsonObject(emptyMap()) }

    fun getLong(key: String): Long? = cache.l(key)

    fun getDouble(key: String): Double? = cache.d(key)

    fun getString(key: String): String? = cache.s(key)

    fun put(values: Map<String, Any?>) {
        cache =
            buildJsonObject {
                cache.forEach { (k, v) -> put(k, v) }
                values.forEach { (k, v) ->
                    when (v) {
                        null -> put(k, ConvexJson.str(null))
                        is Number -> put(k, ConvexJson.num(v))
                        is String -> put(k, v)
                        is Boolean -> put(k, v)
                        else -> error("unsupported state value for $k")
                    }
                }
            }
        val tmp = File(file.path + ".tmp")
        tmp.writeText(cache.toString())
        tmp.renameTo(file)
    }

    fun clear() {
        cache = JsonObject(emptyMap())
        file.delete()
    }
}
