package dev.locarc.core

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

/** Other phones' positions ride every sync reply: one that can't be drawn must not fail the sync. */
class FleetReplyTest {
    private fun reply(items: String) =
        syncReplyFromJson(
            Json.parseToJsonElement(
                """{"serverTime": 1, "readings": [], "board": null, "fleet": {"at": 2, "items": [$items]}}""",
            ),
        )

    private val good = """{"receiver": "a", "name": "Gate", "lat": 12.97, "lng": 77.59, "accuracyM": 5, "pinned": false}"""

    @Test
    fun `fleet entries that aren't drawable points are skipped, the rest kept`() {
        val nanAccuracy = """{"${'$'}float": "AAAAAAAA+H8="}"""
        val nan = """{"receiver": "b", "name": "Bad", "lat": 12.9, "lng": 77.5, "accuracyM": $nanAccuracy, "pinned": false}"""
        val offGlobe = """{"receiver": "c", "name": "Far", "lat": 1000, "lng": 77.5, "accuracyM": 5, "pinned": false}"""
        val missing = """{"receiver": "d", "name": "None", "lng": 77.5, "accuracyM": 5, "pinned": false}"""
        val fleet = reply("$good, $nan, $offGlobe, $missing").fleet
        assertEquals(2L, fleet?.first)
        assertEquals(listOf("a"), fleet?.second?.map { it.receiver })
    }
}
