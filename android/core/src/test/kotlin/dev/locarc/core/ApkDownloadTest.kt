package dev.locarc.core

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The APK comes from a route that checks the Receiver's token, not from a bearer storage URL. */
class ApkDownloadTest {
    private class Backend : HttpTransport {
        var minted = 0
        val asked = mutableListOf<String>()
        val bearers = mutableListOf<String?>()

        override suspend fun post(
            url: String,
            body: String,
            bearer: String?,
        ): HttpResponse {
            asked += body
            return when {
                "receiverAuth:token" in body -> {
                    minted++
                    HttpResponse(200, """{"status":"success","value":{"token":"t$minted","expiresAt":9e15}}""")
                }
                "releases:downloadUrl" in body ->
                    HttpResponse(200, """{"status":"success","value":{"url":"https://x.convex.site/receiver/apk","sha256":"ab"}}""")
                else -> HttpResponse(404, "{}")
            }
        }

        // The first token has gone stale on the backend; the re-minted one is good.
        override suspend fun download(
            url: String,
            bearer: String?,
        ): ByteArray {
            bearers += bearer
            if (bearer != "t2") throw ConvexCallException("UNAUTHENTICATED", "HTTP 401")
            return byteArrayOf(1, 2, 3)
        }
    }

    @Test
    fun `asks for the checked route and downloads with a token, re-minting once on 401`() =
        runTest {
            val backend = Backend()
            val api = ConvexHttp("https://x.convex.cloud", backend)
            val sync = SyncClient(api, ReceiverAuth(api, { 0L }, { "secret" }))
            val (url, sha256) = sync.downloadUrl()!!
            assertEquals("ab", sha256)
            assertEquals(true, backend.asked.any { "releases:downloadUrl" in it && "\"authenticated\":true" in it })
            assertEquals(listOf(1, 2, 3), sync.download(url).map { it.toInt() })
            assertEquals(listOf<String?>("t1", "t2"), backend.bearers)
        }
}
