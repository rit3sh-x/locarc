package dev.locarc.core

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The control document as the Convex client hands it over: its special floats are objects. */
class ControlDocTest {
    private fun control(
        offsetDb: String,
        ppm: String,
    ) = controlFromJson(
        Json.parseToJsonElement(
            """
            {"run": null, "paused": false, "commands": [], "release": null,
             "config": {"v": 4, "values": {"name": "Gate 2", "lnaDb": 32, "vgaDb": 20, "amp": false,
               "offsetDb": $offsetDb, "ppm": $ppm, "position": {"mode": "gps"}}}}
            """.trimIndent(),
        ),
    )

    @Test
    fun `a calibration offset or ppm that rounds to minus zero still reads`() {
        // Convex sends −0 as {"$float": base64 of its 8 little-endian bytes}, never as a number.
        val minusZero = """{"${'$'}float": "AAAAAAAAAIA="}"""
        val config = assertNotNull(control(minusZero, minusZero)).config
        assertTrue(config.offsetDb == 0.0 && config.ppm == 0.0)
        assertNull(config.problem())
    }

    @Test
    fun `a config value that isn't a number is rejected with a reason, not applied`() {
        val nan = """{"${'$'}float": "AAAAAAAA+H8="}"""
        assertNotNull(assertNotNull(control(nan, "0")).config.problem())
    }
}
