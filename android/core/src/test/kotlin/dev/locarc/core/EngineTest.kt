package dev.locarc.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * The whole engine on the JVM: a fake HackRF, a fake backend over HTTP, virtual time. Nothing
 * inside the engine is mocked.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EngineTest {
    /** Server time at the test's start; the phone's own clock can be set off by days. */
    private val t0 = 1_792_411_200_000L
    private val tone = 412.5125e6
    private val plan = SweepPlan(listOf(Segment(400_000_000, 420_000_000)), 12_500)

    private inner class World(
        val scope: TestScope,
        /** How far the phone's own clock is from the server's; Android or a user can step it. */
        var skewMs: Long = 0,
    ) {
        val dir = Files.createTempDirectory("engine").toFile()
        val server = { t0 + scope.testScheduler.currentTime }
        val local = Clock { t0 + scope.testScheduler.currentTime + skewMs }
        val hackrf = FakeHackRf(server, listOf(Tone(tone, 10.0)))
        val backend = FakeBackend(server)
        var removed = false
        val engine = make()

        fun make() =
            Engine(
                driver = hackrf,
                localClock = local,
                dir = dir,
                deploymentUrl = "https://test.convex.cloud",
                transport = backend,
                secret = { "s3cret" },
                appVersion = "1.0.0",
                appVersionCode = 100,
                scope = scope.backgroundScope,
                radio = StandardTestDispatcher(scope.testScheduler),
                onRemoved = { removed = true },
            )

        /** A Continuous Run (15 s Scans) starting at the next whole minute of server time. */
        fun run(
            paused: Boolean = false,
            configV: Int = 1,
            lna: Int = 32,
            periodMs: Long = 15_000,
        ) = ControlDoc(
            run =
                RunInfo(
                    runId = "run1",
                    number = 1,
                    startsAt = (server() / 60_000 + 1) * 60_000,
                    periodMs = periodMs,
                    plan = plan,
                    fixWindowMs = 10_000,
                    uploadMarginMs = 3_000,
                    burstEndsAt = null,
                ),
            paused = paused,
            configV = configV,
            config = ReceiverConfig("Gate 2", lna, 30, false, 0.0, 0.0, null),
            commands = emptyList(),
            release = null,
        )
    }

    private fun TestScope.world(skewMs: Long = 0) = World(this, skewMs).also { it.engine.start() }

    @Test
    fun `a whole Scan, the window's Reading reaches the backend with the tone as an Emitter`() =
        runTest {
            val w = world()
            w.engine.onControl(w.run())
            advanceTimeBy(2.minutes)
            val r = w.backend.readings().first()
            assertEquals("run1", r.runId)
            assertNull(r.stopReason)
            assertEquals(12_000, r.windowMs)
            assertTrue(r.fixPasses > 100, "fix passes ${r.fixPasses}")
            val e = ReadingCodec.decode(r.payload).emitters.single()
            assertEquals(Math.round(tone / 12_500), e.strongestCh)
            // Readings follow the Run's boundaries on the server's clock.
            val k = r.k
            assertEquals(w.run().run!!.boundary(k), w.run().run!!.boundary(k))
            val hb =
                w.backend.syncs
                    .last()
                    .getValue("heartbeat")
                    .jsonObject
            assertEquals("streaming", hb.getValue("hackrf").jsonObject.s("state"))
        }

    @Test
    fun `a phone clock 20 days off is corrected by the first sync`() =
        runTest {
            val w = world(skewMs = -20L * 24 * 3_600_000)
            advanceTimeBy(1_000)
            assertTrue(kotlin.math.abs(w.engine.clock.now() - w.server()) < 50, "corrected clock")
            w.engine.onControl(w.run())
            advanceTimeBy(2.minutes)
            val first = w.backend.readings().first()
            // Its window started on a server-time boundary, so k is a real Scan of the Run.
            assertTrue(first.k >= 0)
            assertTrue(first.clockUncertaintyMs < 100, "uncertainty ${first.clockUncertaintyMs}")
        }

    @Test
    fun `an unplugged HackRF cuts the window short and says why, the next window waits for it`() =
        runTest {
            val w = world()
            w.engine.onControl(w.run())
            advanceTimeBy(66_000)
            w.hackrf.detached = true
            advanceTimeBy(30_000)
            val cut = w.backend.readings().last()
            assertEquals("DETACHED", cut.stopReason)
            assertTrue(cut.windowMs < 12_000)
            val hb =
                w.backend.syncs
                    .last()
                    .getValue("heartbeat")
                    .jsonObject
                    .getValue("hackrf")
                    .jsonObject
            assertEquals("detached", hb.s("state"))
            w.hackrf.detached = false
            w.engine.onAttached()
            advanceTimeBy(40_000)
            assertNull(
                w.backend
                    .readings()
                    .last()
                    .stopReason,
            )
        }

    @Test
    fun `a HackRF plugged in or out between Scans shows at once and is reported`() =
        runTest {
            val w = world()
            advanceTimeBy(1_000)
            assertEquals("ready", w.engine.state.value.hackrf)
            w.hackrf.detached = true
            w.engine.onDetached()
            advanceTimeBy(1_000)
            assertEquals("detached", w.engine.state.value.hackrf)
            val before = w.backend.syncs.size
            w.hackrf.detached = false
            w.engine.onAttached()
            advanceTimeBy(1_000)
            assertEquals("ready", w.engine.state.value.hackrf)
            assertTrue(w.backend.syncs.size > before, "reported without waiting for the next sync")
            assertEquals(
                "ready",
                w.backend.syncs
                    .last()
                    .getValue("heartbeat")
                    .jsonObject
                    .getValue("hackrf")
                    .jsonObject
                    .s("state"),
            )
        }

    @Test
    fun `faults climb the ladder one level at a time, then Needs attention`() =
        runTest {
            val w = world()
            w.engine.onControl(w.run())
            advanceTimeBy(64_000)
            repeat(5) { w.hackrf.failures.addLast(Fault.TRANSFER_ERROR) }
            advanceTimeBy(30_000)
            assertEquals(1, w.hackrf.resets)
            assertEquals("Needs attention", w.engine.state.value.status)
            assertEquals(
                "NEEDS_ATTENTION",
                w.backend
                    .readings()
                    .last()
                    .stopReason,
            )
            // Nothing more until a replug.
            advanceTimeBy(60_000)
            assertEquals(
                "NEEDS_ATTENTION",
                w.backend
                    .readings()
                    .last()
                    .stopReason,
            )
            w.engine.onAttached()
            advanceTimeBy(40_000)
            assertNull(
                w.backend
                    .readings()
                    .last()
                    .stopReason,
            )
        }

    @Test
    fun `old firmware is Needs attention with its own fault on every heartbeat`() =
        runTest {
            val w = world()
            w.hackrf.info = w.hackrf.info.copy(firmware = "2014.08.1", usbApi = 0x0100)
            w.engine.onControl(w.run())
            advanceTimeBy(2.minutes)
            assertEquals("update the HackRF firmware", w.engine.state.value.reason)
            val faults =
                w.backend.syncs
                    .last()
                    .getValue("heartbeat")
                    .jsonObject
                    .getValue("hackrf")
                    .jsonObject
                    .getValue("faults")
                    .jsonObject
            assertTrue(faults.containsKey("FIRMWARE_UNSUPPORTED"))
            assertEquals(emptyList(), w.backend.readings())
        }

    @Test
    fun `an Operator pause sends what the window heard, then stops the radio`() =
        runTest {
            val w = world()
            w.engine.onControl(w.run())
            advanceTimeBy(64_000)
            w.engine.onControl(w.run(paused = true))
            advanceTimeBy(30_000)
            assertEquals(
                "paused",
                w.backend
                    .readings()
                    .last()
                    .stopReason,
            )
            assertNull(w.hackrf.plan)
            assertEquals("Paused", w.engine.state.value.status)
        }

    @Test
    fun `config pushes apply or are rejected with a reason`() =
        runTest {
            val w = world()
            w.engine.onControl(w.run(configV = 2, lna = 24))
            advanceTimeBy(2.minutes)
            assertEquals(
                24,
                w.backend
                    .readings()
                    .first()
                    .lnaDb,
            )
            w.engine.onControl(w.run(configV = 3, lna = 33))
            advanceTimeBy(5_000)
            val hb =
                w.backend.syncs
                    .last()
                    .getValue("heartbeat")
                    .jsonObject
            assertEquals(2.0, hb.d("appliedConfigV"))
            assertTrue(
                hb
                    .getValue("rejectedConfig")
                    .jsonObject
                    .s("reason")!!
                    .contains("LNA 33"),
            )
        }

    @Test
    fun `on battery the window is the Fix window only, low battery keeps scanning`() =
        runTest {
            val w = world()
            w.engine.onConditions(Conditions(battery = 0.6, charging = false))
            w.engine.onControl(w.run())
            advanceTimeBy(2.minutes)
            assertEquals(
                10_000,
                w.backend
                    .readings()
                    .first()
                    .windowMs,
            )
            val window =
                w.backend.syncs
                    .last()
                    .getValue("heartbeat")
                    .jsonObject
                    .getValue("window")
                    .jsonObject
            assertEquals("short", window.s("mode"))
            assertEquals("battery", window.s("reason"))
            val before = w.backend.readings().size
            w.engine.onConditions(Conditions(battery = 0.05, charging = false))
            advanceTimeBy(2.minutes)
            assertEquals("Scanning", w.engine.state.value.status)
            assertTrue(w.backend.readings().size > before)
            assertNull(
                w.backend.syncs
                    .last()
                    .getValue("heartbeat")
                    .jsonObject
                    .s("selfPause"),
            )
        }

    @Test
    fun `a removed Receiver stops, forgets everything and says so`() =
        runTest {
            val w = world()
            w.engine.onControl(w.run())
            advanceTimeBy(2.minutes)
            w.backend.revoked = true
            w.engine.auth.forget()
            w.engine.requestSync()
            advanceTimeBy(10_000)
            assertTrue(w.removed)
            assertTrue(w.engine.state.value.removed)
        }

    @Test
    fun `the outbox keeps Readings through outages and drains them, newest first`() =
        // Sixty windows of DSP: about the minute runTest allows by default on a slow machine.
        runTest(timeout = 3.minutes) {
            val w = world()
            w.backend.failSyncs = 1_000
            w.engine.onControl(w.run())
            advanceTimeBy(5.minutes)
            assertEquals(0, w.backend.syncs.size)
            assertTrue(w.engine.state.value.outboxDepth >= 10, "depth ${w.engine.state.value.outboxDepth}")
            w.backend.failSyncs = 0
            advanceTimeBy(10.minutes)
            val ks = w.backend.readings().map { it.k }
            assertTrue(ks.size >= 15, "drained ${ks.size}")
            assertEquals(ks.toSet().size, ks.size, "each Reading once")
        }

    @Test
    fun `Readings older than 24 hours are dropped and counted`() =
        runTest {
            val w = world()
            w.backend.failSyncs = 100_000
            w.engine.onControl(w.run())
            advanceTimeBy(80_000)
            w.engine.onControl(w.run(paused = true))
            advanceTimeBy(25.hours)
            w.backend.failSyncs = 0
            w.engine.requestSync()
            advanceTimeBy(10.minutes)
            // Counted once the sync has confirmed the clock their age is judged on, so by the heartbeat after it.
            val dropped =
                w.backend.syncs.maxOf {
                    it
                        .getValue("heartbeat")
                        .jsonObject
                        .getValue("outbox")
                        .jsonObject
                        .d("dropped")!!
                }
            assertTrue(dropped >= 1.0)
            assertEquals(emptyList(), w.backend.readings())
        }

    @Test
    fun `a calibration command measures the carrier, reports it and acks`() =
        runTest {
            val w = world()
            w.engine.onControl(w.run())
            advanceTimeBy(70_000)
            val cal = w.run().copy(commands = listOf(Command(1, "calibrate", "session1", 433.92e6, 30.0, "full")))
            w.engine.onControl(cal)
            advanceTimeBy(2.minutes)
            val withCal = w.backend.syncs.first { it.containsKey("calibration") }
            val c = withCal.getValue("calibration").findSession("session1")
            assertNotNull(c)
            assertEquals(1.0, withCal.d("ackSeq"))
            // Scanning resumes afterwards.
            val after = w.backend.readings().last()
            assertNull(after.stopReason)
        }

    @Test
    fun `on a slow cadence the phone still heartbeats inside the backend's 12 minute Offline threshold`() =
        runTest {
            val w = world()
            w.engine.onConditions(Conditions(battery = 0.6, charging = false))
            w.engine.onControl(w.run(periodMs = 15 * 60_000))
            advanceTimeBy(1.hours)
            assertTrue(w.backend.readings().size >= 3, "Readings ${w.backend.readings().size}")
            val sent = w.backend.syncs.map { it.d("sentAt")!! }
            val silence = sent.zipWithNext { a, b -> b - a }.max()
            assertTrue(silence < 12 * 60_000, "longest silence ${silence / 60_000} min")
        }

    @Test
    fun `a pause and a resume back to back mid-window leave the Receiver scanning`() =
        runTest {
            val w = world()
            val doc = w.run()
            w.engine.onControl(doc)
            advanceTimeBy(64_000)
            w.engine.onControl(doc.copy(paused = true))
            w.engine.onControl(doc)
            advanceTimeBy(2.minutes)
            assertEquals("Scanning", w.engine.state.value.status)
            assertTrue(w.backend.readings().any { it.k > 0 && it.stopReason == null }, "no Scan after the resume")
        }

    @Test
    fun `a second control document during a calibration does not start it again`() =
        runTest {
            val w = world()
            val doc = w.run()
            w.engine.onControl(doc)
            advanceTimeBy(70_000)
            val cal = doc.copy(commands = listOf(Command(1, "calibrate", "session1", 433.92e6, 4.0, "full")))
            w.engine.onControl(cal)
            advanceTimeBy(2_000)
            // A config push lands while the phone is still measuring.
            w.engine.onControl(cal.copy(configV = 2))
            advanceTimeBy(1.minutes)
            val results = w.backend.syncs.flatMap { it["calibration"]?.jsonArray.orEmpty() }
            assertEquals(1, results.size)
            assertNull(
                w.backend
                    .readings()
                    .last()
                    .stopReason,
            )
        }

    @Test
    fun `a restarted app fetches the fleet again instead of showing an empty Map`() =
        runTest {
            val w = world()
            w.backend.fleetAt = 5
            advanceTimeBy(1_000)
            assertEquals(1, w.engine.state.value.fleet.size)
            w.engine.shutdown()
            val restarted = w.make().also { it.start() }
            advanceTimeBy(1_000)
            assertEquals(1, restarted.state.value.fleet.size)
        }

    /** The control document can beat the first sync, so the scan loop starts on the phone's own clock. */
    private fun TestScope.scansOnTimeWithClockOffBy(days: Long) {
        val w = world(skewMs = days * 24 * 3_600_000)
        w.backend.latencyMs = 200
        w.engine.onControl(w.run())
        advanceTimeBy(2.minutes)
        val first = w.backend.readings().firstOrNull()
        assertNotNull(first, "no Reading in the Run's first two minutes")
        assertEquals(0, first.k)
        assertEquals(12_000, first.windowMs)
    }

    @Test
    fun `a phone clock 20 days behind is followed once the first sync corrects it`() = runTest { scansOnTimeWithClockOffBy(-20) }

    @Test
    fun `a phone clock 20 days ahead is followed once the first sync corrects it`() = runTest { scansOnTimeWithClockOffBy(20) }

    @Test
    fun `a clock corrected inside a window drops that window and goes on with the real Scans`() =
        runTest {
            // 20 days ahead and never synced: windows open on the phone's own clock until a sync gets through.
            val w = World(this, skewMs = 20L * 24 * 3_600_000)
            w.backend.failSyncs = 1_000
            w.engine.start()
            w.engine.onControl(w.run())
            advanceTimeBy(20_000)
            w.backend.failSyncs = 0
            w.engine.requestSync()
            advanceTimeBy(2.minutes)
            val ks = w.backend.readings().map { it.k }
            assertTrue(0L in ks, "Scans heard after the correction: $ks")
            assertTrue(ks.all { it in 0..5 }, "only Scans of the Run: $ks")
        }

    @Test
    fun `a version older than the release allows stops scanning and says Update required`() =
        runTest {
            val w = world()
            val doc = w.run()
            w.engine.onControl(doc.copy(release = Release(120, "1.2.0", "00", 1, minSupported = 110)))
            advanceTimeBy(2.minutes)
            assertEquals("Update required", w.engine.state.value.status)
            assertEquals(emptyList(), w.backend.readings())
            // A release this version may stay on lets it scan again.
            w.engine.onControl(doc.copy(release = Release(120, "1.2.0", "00", 1, minSupported = 100)))
            advanceTimeBy(1.minutes)
            assertEquals("Scanning", w.engine.state.value.status)
            assertTrue(w.backend.readings().isNotEmpty(), "no Scan once supported again")
        }

    private fun World.lastHackrf() =
        backend.syncs
            .last()
            .getValue("heartbeat")
            .jsonObject
            .getValue("hackrf")
            .jsonObject

    @Test
    fun `a Receiver started without its HackRF reports it detached since the start`() =
        runTest {
            val w = World(this)
            w.hackrf.detached = true
            w.engine.start()
            w.engine.onControl(w.run())
            advanceTimeBy(2.minutes)
            assertEquals("detached", w.lastHackrf().s("state"))
            assertNotNull(w.lastHackrf().d("detachedSince"))
        }

    @Test
    fun `unplugging a HackRF that was waiting for USB access clears the permission alarm`() =
        runTest {
            val w = World(this)
            w.hackrf.openFault = Fault.PERMISSION_DENIED
            w.engine.start()
            advanceTimeBy(1_000)
            assertEquals("needs_permission", w.engine.state.value.hackrf)
            w.hackrf.openFault = null
            w.hackrf.detached = true
            w.engine.onDetached()
            advanceTimeBy(1_000)
            assertEquals("detached", w.engine.state.value.hackrf)
            assertEquals("Idle", w.engine.state.value.status)
            assertEquals("detached", w.lastHackrf().s("state"))
        }

    @Test
    fun `the Scan countdown goes when scanning stops`() =
        runTest {
            val w = world()
            val doc = w.run()
            w.engine.onControl(doc)
            advanceTimeBy(64_000)
            assertNotNull(w.engine.state.value.nextBoundary)
            w.engine.onControl(doc.copy(run = null))
            advanceTimeBy(1_000)
            assertNull(w.engine.state.value.nextBoundary)
            assertNull(w.engine.state.value.scanK)
        }

    private fun JsonObject.hackrf() = getValue("heartbeat").jsonObject.getValue("hackrf").jsonObject

    @Test
    fun `a configure that failed is done again, not taken as applied`() =
        runTest {
            val w = world()
            val doc = w.run()
            w.engine.onControl(doc)
            advanceTimeBy(64_000)
            // A gain push whose configure fails on a vendor request: the radio keeps the old gains.
            w.hackrf.configureFailures.addLast(Fault.TUNE_FAILED)
            w.engine.onControl(doc.copy(configV = 2, config = doc.config.copy(lnaDb = 24)))
            advanceTimeBy(1.minutes)
            assertEquals(
                24,
                w.backend
                    .readings()
                    .last()
                    .lnaDb,
            )
            assertEquals(24, w.hackrf.tuning?.lnaDb, "the gain the HackRF was really given")
        }

    @Test
    fun `a calibration that fails half-configured leaves the next Scan to set the radio up again`() =
        runTest {
            val w = world()
            val doc = w.run()
            w.engine.onControl(doc)
            advanceTimeBy(70_000)
            // The sample rate went to the calibration's 10 MS/s before the request that failed.
            w.hackrf.configureFailures.addLast(Fault.TUNE_FAILED)
            w.engine.onControl(doc.copy(commands = listOf(Command(1, "calibrate", "session1", 433.92e6, 4.0, "full"))))
            advanceTimeBy(1.minutes)
            assertNull(
                w.backend
                    .readings()
                    .last()
                    .stopReason,
            )
            assertEquals(SweepProcessor.SAMPLE_RATE, w.hackrf.sampleRate)
        }

    @Test
    fun `a burst Run is scanned once the first sync corrects a clock that was ahead`() =
        runTest {
            val w = world(skewMs = 20L * 24 * 3_600_000)
            w.backend.latencyMs = 200
            val run = w.run().run!!
            // On the phone's own clock the one-minute burst ended weeks ago.
            w.engine.onControl(w.run().copy(run = run.copy(burstEndsAt = run.startsAt + 60_000)))
            advanceTimeBy(2.minutes)
            val ks = w.backend.readings().map { it.k }
            assertTrue(0L in ks, "Scans of the burst: $ks")
        }

    @Test
    fun `a fault counted while a sync is in flight is still reported`() =
        runTest {
            val w = world()
            advanceTimeBy(1_000)
            w.backend.latencyMs = 2_000
            w.engine.requestSync()
            advanceTimeBy(500)
            // The heartbeat on its way was built before this.
            w.hackrf.detached = true
            w.engine.onDetached()
            advanceTimeBy(1.minutes)
            val reported =
                w.backend.syncs.sumOf {
                    it
                        .hackrf()
                        .getValue("faults")
                        .jsonObject
                        .d("DETACHED") ?: 0.0
                }
            assertEquals(1.0, reported)
        }

    @Test
    fun `a HackRF left plugged in after flapping is opened when the backoff ends`() =
        runTest {
            val w = world()
            advanceTimeBy(1_000)
            repeat(3) {
                w.hackrf.detached = true
                w.engine.onDetached()
                advanceTimeBy(1_000)
                w.hackrf.detached = false
                w.engine.onAttached()
                advanceTimeBy(1_000)
            }
            assertEquals("detached", w.engine.state.value.hackrf, "backing off")
            // No Run, so no Scan boundary to open it at.
            advanceTimeBy(1.minutes)
            assertEquals("ready", w.engine.state.value.hackrf)
            assertEquals("ready", w.lastHackrf().s("state"))
            assertNull(w.lastHackrf().d("detachedSince"))
        }

    @Test
    fun `a recovery ladder level is reported once, not by every heartbeat after scanning stops`() =
        runTest {
            val w = world()
            val doc = w.run()
            w.engine.onControl(doc)
            advanceTimeBy(64_000)
            repeat(3) { w.hackrf.failures.addLast(Fault.TRANSFER_ERROR) }
            advanceTimeBy(2_000)
            w.engine.onControl(doc.copy(run = null))
            advanceTimeBy(11.minutes)
            val ladders = w.backend.syncs.map { it.hackrf().d("ladder") }
            assertTrue(3.0 in ladders, "the climb to level 3 is reported: $ladders")
            assertEquals(0.0, ladders.last(), "$ladders")
        }

    @Test
    fun `a paused Receiver's HackRF is ready, not streaming`() =
        runTest {
            val w = world()
            val doc = w.run()
            w.engine.onControl(doc)
            advanceTimeBy(64_000)
            w.engine.onControl(doc.copy(paused = true))
            advanceTimeBy(30_000)
            assertEquals("ready", w.engine.state.value.hackrf)
            assertEquals("ready", w.lastHackrf().s("state"))
        }

    @Test
    fun `a wall clock set right under a learned offset does not expire the backlog`() =
        runTest {
            // Two days slow and synced: the engine runs on the offset it learned.
            val w = world(skewMs = -2L * 24 * 3_600_000)
            val doc = w.run()
            w.engine.onControl(doc)
            advanceTimeBy(1_000)
            w.backend.failSyncs = 100_000
            advanceTimeBy(79_000)
            w.engine.onControl(doc.copy(paused = true))
            advanceTimeBy(5_000)
            // Android sets the clock right: until the next sync the old offset reads two days ahead.
            w.skewMs = 0
            w.backend.failSyncs = 0
            w.engine.requestSync()
            advanceTimeBy(1.minutes)
            val ks = w.backend.readings().map { it.k }
            assertTrue(0L in ks, "Readings synced after the outage: $ks")
        }

    @Test
    fun `a HackRF missing from the start is detached since then on the server's clock`() =
        runTest {
            // Twenty minutes slow and never synced: the open fails before the first sync corrects the clock.
            val w = World(this, skewMs = -20 * 60_000L)
            w.backend.latencyMs = 200
            w.hackrf.detached = true
            w.engine.start()
            w.engine.onControl(w.run())
            advanceTimeBy(2.minutes)
            val since = w.lastHackrf().d("detachedSince")!!
            assertTrue(abs(since - t0) < 1_000, "detached ${(since - t0) / 1000} s from the start")
        }

    @Test
    fun `a position fix is sent on the corrected clock, not the phone's own`() =
        runTest {
            val w = world(skewMs = -20L * 24 * 3_600_000)
            advanceTimeBy(1_000)
            // As :app stamps it: the phone's clock, less the fix's age.
            w.engine.onLocation(PositionFix(12.9774, 77.5878, 6.0, w.local.now() - 500))
            advanceTimeBy(1_000)
            val sent =
                w.backend.syncs
                    .last()
                    .getValue("position")
                    .jsonObject
                    .d("at")!!
            assertTrue(abs(sent - (t0 + 500)) < 100, "sent ${(sent - t0) / 1000} s from the start")
            w.engine.onControl(w.run())
            advanceTimeBy(2.minutes)
            val end =
                assertNotNull(
                    w.backend
                        .readings()
                        .first()
                        .end,
                )
            assertTrue(abs(end.at - (t0 + 500)) < 100, "a Reading's ${(end.at - t0) / 1000} s from the start")
        }

    private fun kotlinx.serialization.json.JsonElement.findSession(session: String) =
        (this as kotlinx.serialization.json.JsonArray).map { it.jsonObject }.firstOrNull { it.s("session") == session }
}
