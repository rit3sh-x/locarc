package dev.locarc.app

import android.content.Context
import dev.convex.android.AuthProvider
import dev.convex.android.AuthState
import dev.convex.android.ConvexClientWithAuth
import dev.convex.android.ConvexError
import dev.locarc.core.ConvexCallException
import dev.locarc.core.Engine
import dev.locarc.core.ErrorReport
import dev.locarc.core.controlFromJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement

/**
 * The phone's one live subscription, `control:mine`, through the Convex Android client. Writes
 * never go through this client (its mutation retry can run twice); sync uses HTTP.
 */
class ControlFeed(
    private val context: Context,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var refresher: Job? = null

    fun start(
        url: String,
        engine: Engine,
    ) {
        stop()
        job =
            scope.launch {
                val auth = ReceiverTokens(engine)
                val client = ConvexClientWithAuth(url, auth)
                login(client)
                // Push a fresh token before the hour is up, so the socket never drops for expiry.
                refresher =
                    launch {
                        while (isActive) {
                            delay(50 * 60_000L)
                            runCatching { auth.push(engine.auth.token(force = true)) }
                        }
                    }
                while (isActive) {
                    client.subscribe<JsonElement>("control:mine").collect { result ->
                        result
                            .onSuccess { applyControl(engine, it) }
                            .onFailure { e ->
                                // The unauthenticated-socket trap: the client still thinks it's signed
                                // in after a failed refresh. Report it and force a fresh token.
                                if (unauthenticated(e)) {
                                    engine.reportError(
                                        ErrorReport("UnauthenticatedSocket", "control subscription lost auth", null, "control"),
                                    )
                                    if (client.authState.value is AuthState.Authenticated) {
                                        runCatching { auth.push(engine.auth.token(force = true)) }
                                    } else {
                                        login(client)
                                    }
                                }
                            }
                    }
                    delay(5_000)
                }
            }
    }

    /**
     * Signs the client in, for as long as it takes: the first token mint fails with no network
     * (a boot before Wi-Fi is up), and until one login succeeds the client drops every pushed token.
     */
    private suspend fun login(client: ConvexClientWithAuth<String>) {
        var wait = 2_000L
        while (client.loginFromCache().isFailure) {
            delay(wait)
            wait = (wait * 2).coerceAtMost(60_000L)
        }
    }

    /** Production deployments redact the message to "Server Error": the code is in the error's data. */
    private fun unauthenticated(e: Throwable): Boolean {
        val text = "${(e as? ConvexError)?.data} ${e.message}"
        return "UNAUTHENTICATED" in text || "Unauthenticated" in text
    }

    /** A document this build can't read is reported, not allowed to end the feed. */
    private fun applyControl(
        engine: Engine,
        doc: JsonElement,
    ) {
        val control =
            try {
                controlFromJson(doc)
            } catch (e: Exception) {
                engine.reportError(ErrorReport("ControlUnreadable", e.message ?: e.javaClass.name, null, "control"))
                return
            }
        engine.onControl(control)
    }

    fun stop() {
        refresher?.cancel()
        job?.cancel()
        job = null
    }
}

/** Mints Receiver JWTs over HTTP (the engine's auth) and hands them to the Convex client. */
private class ReceiverTokens(
    private val engine: Engine,
) : AuthProvider<String> {
    private var onIdToken: ((String?) -> Unit)? = null

    fun push(token: String) {
        onIdToken?.invoke(token)
    }

    override suspend fun login(
        context: Context,
        onIdToken: (String?) -> Unit,
    ): Result<String> = loginFromCache(onIdToken)

    override suspend fun loginFromCache(onIdToken: (String?) -> Unit): Result<String> {
        this.onIdToken = onIdToken
        return try {
            Result.success(engine.auth.token())
        } catch (e: ConvexCallException) {
            if (e.code == "REVOKED") onIdToken(null)
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun logout(context: Context): Result<Void?> = Result.success(null)

    override fun extractIdToken(authResult: String): String = authResult
}
