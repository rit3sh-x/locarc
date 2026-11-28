package dev.locarc.core

import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The clock estimate and the outbox, on their own. */
class StoreTest {
    private fun reading(k: Long) =
        ReadingUpload("run1", k, "1.0.0", 32, 20, false, 0.0, 12_000, 80, 67, null, null, null, 21.0, ByteArray(34))

    @Test
    fun `a stepped phone clock is noticed at the next sync, however good the old sample was`() {
        // The server runs 1,000 s ahead of the phone. `elapsed` is real time; `step` is Android resetting the clock.
        var elapsed = 0L
        var step = 0L
        val phone = { 5_000_000L + elapsed + step }
        val server = { 6_000_000L + elapsed }
        val clock = ClockSync { phone() }

        fun sync(roundTripMs: Long) {
            val sent = phone()
            elapsed += roundTripMs / 2
            val serverTime = server()
            elapsed += roundTripMs / 2
            clock.sample(sent, phone(), serverTime)
        }
        sync(40)
        assertTrue(abs(clock.now() - server()) <= 21)
        elapsed += 60_000
        step = 3_000
        sync(120)
        assertTrue(abs(clock.now() - server()) <= 61, "still ${clock.now() - server()} ms off")
        assertTrue(clock.uncertaintyMs() >= 61)
    }

    @Test
    fun `a sync the phone clock stepped back under is not a clock sample`() {
        var local = 5_000_000L
        val clock = ClockSync { local }
        clock.sample(local, local + 40, 6_000_020)
        val offset = clock.offsetMs
        local -= 3_000
        clock.sample(local + 3_000, local + 40, 6_000_060)
        assertEquals(offset, clock.offsetMs)
    }

    @Test
    fun `a sync never carries more Readings than the backend accepts`() {
        var now = 1_000L
        val outbox = Outbox(Files.createTempDirectory("outbox").toFile(), Clock { now++ })
        repeat(301) { outbox.putReading(reading(it.toLong())) }
        val batch = outbox.next().readings.map { it.second.k }
        // convex/sync.ts refuses a sync of more than 300.
        assertTrue(batch.size <= 300, "a batch of ${batch.size}")
        assertEquals(300L, batch.first(), "newest first")
    }

    @Test
    fun `a queued file that can't be read or sent is dropped, not retried for ever`() {
        val dir = Files.createTempDirectory("outbox").toFile()
        val outbox = Outbox(dir, Clock { 1_000 })
        // Cut short by a power loss, and a measurement of nothing from an older build.
        File(dir, "c-000000000000001-s1.json").writeText("")
        File(dir, "c-000000000000002-s2.json").writeText("""{"session":"s2","powerDbm":-Infinity,"freqOffsetHz":NaN}""")
        File(dir, "e-000000000000003-1.json").writeText("\u0000\u0000\u0000")
        File(dir, "e-000000000000004-2.json").writeText("""{"kind":"Crash"}""")
        outbox.putCalibration(CalibrationResult("s3", -40.0, 12.0))
        outbox.putError(ErrorReport("Crash", "boom", null, "engine"))
        val batch = outbox.next()
        assertEquals(listOf("s3"), batch.calibration.map { it.second.session })
        assertEquals(listOf("boom"), batch.errors.map { it.second.message })
        assertEquals(2, outbox.depth())
    }
}
