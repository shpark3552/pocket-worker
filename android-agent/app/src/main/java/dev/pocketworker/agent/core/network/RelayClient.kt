package dev.pocketworker.agent.core.network

import dev.pocketworker.agent.BuildConfig
import dev.pocketworker.agent.R
import dev.pocketworker.agent.core.diag.DiagLog
import dev.pocketworker.agent.tr
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.TimeUnit
import kotlin.random.Random

object NetworkPolicy {
    // The spare phone is opened remotely for long sessions, so a dropped socket must come back
    // within about half a minute instead of waiting up to five minutes between attempts.
    const val MAX_RECONNECT: Long = 45_000L
    fun reconnect(attempt: Int, random: Random = Random.Default): Long {
        val ceiling = minOf(MAX_RECONNECT, 2_000L shl attempt.coerceIn(0,5))
        return random.nextLong(maxOf(2000,ceiling / 2),ceiling + 1)
    }
    fun poll(unchanged: Int, hint: Int): Long = 1000L * maxOf(hint.coerceIn(15,60), when (unchanged) { 0 -> 15; 1 -> 30; else -> 60 })
    // A socket the relay closed on purpose (a stale token, or our own newer socket taking over a
    // half-open one) is reopened at once with a fresh token instead of waiting out the backoff.
    fun quickReconnect(random: Random = Random.Default): Long = random.nextLong(300, 900)
}

private class CredentialRenewed : IOException()

private class SocketEvents : WebSocketListener() {
    val opened = CompletableDeferred<Int>()
    val messages = Channel<String>(32)
    val renewing = AtomicBoolean(false)
    @Volatile var lastInbound = 0L
    @Volatile private var closing: SocketClosed? = null

    fun end(error: IOException) {
        opened.completeExceptionally(error)
        messages.close(error)
    }

    override fun onOpen(webSocket: WebSocket, response: Response) {
        lastInbound = SystemClock.elapsedRealtime()
        opened.complete(response.code)
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        lastInbound = SystemClock.elapsedRealtime()
        if (text != "pong" && (text.length > 24576 || messages.trySend(text).isFailure)) {
            end(IOException(tr(R.string.buffer_full)))
            webSocket.cancel()
        }
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        closing = SocketClosed(code, reason)
        webSocket.close(1000, null)
    }

    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
        end(if (code == 1000 && renewing.get()) CredentialRenewed() else SocketClosed(code, reason))
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        val error = when {
            response != null -> {
                val ray = response.header("CF-Ray")?.takeIf { it.matches(Regex("[0-9a-fA-F]{12,20}-[A-Z]{3}")) }
                HttpFailure(response.code, Transport.retryDelay(response.header("Retry-After")),
                    response.message + (ray?.let { " CF-Ray=$it" } ?: "")).apply { initCause(t) }
            }
            closing != null -> checkNotNull(closing).apply { initCause(t) }
            t is IOException -> t
            else -> IOException("WebSocket failure", t)
        }
        end(error)
    }
}

internal class RelayClient(private val api: RelayApi, private val role: String = "worker") {
    private val http: OkHttpClient = api.http.newBuilder()
        .retryOnConnectionFailure(true).followRedirects(false).followSslRedirects(false)
        .callTimeout(0, TimeUnit.SECONDS).connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS).writeTimeout(20, TimeUnit.SECONDS)
        .pingInterval(30, TimeUnit.SECONDS).build()

    private fun request(url: String, token: String) = Request.Builder().url(url).apply {
        if (role == "worker") {
            header("X-Pocket-Version", BuildConfig.VERSION_NAME)
            header("X-Pocket-Direct-Steps", "2000")
            for (feature in listOf("Direct", "Phone-Control", "Operator", "Resume", "Persistent", "Editor")) {
                header("X-Pocket-" + feature, "1")
            }
        }
    }.header("Authorization", "Bearer " + token).build()

    suspend fun run(
        log: (String) -> Unit,
        state: (Boolean, RelayIssue?) -> Unit = { _, _ -> },
        network: StateFlow<Long?>? = null,
        transport: () -> String = { "UNKNOWN" },
        receive: suspend (WebSocket, ReceiveChannel<String>) -> Unit
    ) {
        val origin = api.base
        val url = origin.replaceFirst("https://", "wss://") + "/v1/$role/socket"
        val refreshUrl = origin + if (role == "worker") "/device/token" else "/oauth/token"
        var attempt = 0
        var sequence = 0
        var rejected: String? = null
        var recovered = false
        while (currentCoroutineContext().isActive && api.base == origin) {
            if (network != null && network.value == null) {
                state(false, RelayIssue.OFFLINE)
                log(tr(R.string.relay_offline))
                network.first { it != null }
            }
            val path = network?.value
            val start = SystemClock.elapsedRealtime()
            val tag = "#${++sequence} ${transport()}"
            var openedAt = 0L
            var token = ""
            var stage = "AUTH"
            state(false, if (rejected != null) RelayIssue.REFRESH else null)
            log("$tag WS $url")
            var quick = false
            val backoff = try {
                token = api.access(role, origin, rejectedToken = rejected)
                rejected = null
                val expiry = JSONObject(api.store.get("relay." + role)).getLong("expires_at")
                stage = "HANDSHAKE"
                val events = SocketEvents()
                val ws = http.newWebSocket(request(url, token), events)
                try {
                    coroutineScope {
                        val watch = network?.let {
                            launch {
                                it.first { handle -> handle != path }
                                events.end(IOException("Default network changed"))
                                ws.cancel()
                            }
                        }
                        val renewal = launch {
                            delay((expiry - System.currentTimeMillis() - 15_000).coerceAtLeast(1_000))
                            events.renewing.set(true)
                            ws.close(1000, "renew session")
                        }
                        // Application heartbeat: the relay answers {"type":"PING"} with PONG through the
                        // hibernating Durable Object, so a dead mobile socket is noticed within a minute
                        // and the status chip no longer shows a stale connection.
                        val heartbeat = launch {
                            while (isActive) {
                                delay(25_000)
                                if (System.currentTimeMillis() >= expiry - 20_000) {
                                    events.renewing.set(true)
                                    ws.close(1000, "renew session")
                                    break
                                }
                                if (events.lastInbound != 0L && SystemClock.elapsedRealtime() - events.lastInbound >= 80_000) {
                                    events.end(IOException("Heartbeat timed out"))
                                    ws.cancel()
                                    break
                                }
                                val sent = try { ws.send("{\"type\":\"PING\"}") } catch (_: Exception) { false }
                                if (!sent) {
                                    events.end(IOException("Heartbeat send failed"))
                                    ws.cancel()
                                    break
                                }
                            }
                        }
                        try {
                            val code = withTimeoutOrNull(45_000) { events.opened.await() }
                                ?: throw SocketTimeoutException("WebSocket upgrade timed out after 45s")
                            openedAt = SystemClock.elapsedRealtime()
                            stage = "SOCKET"
                            state(true, null)
                            log("$tag HTTP $code ${openedAt - start}ms")
                            log(tr(R.string.relay_connected))
                            DiagLog.record("ws_open", "ms" to (openedAt - start), "status" to code)
                            receive(ws, events.messages)
                        } finally {
                            watch?.cancel()
                            renewal.cancel()
                            heartbeat.cancel()
                            state(false, null)
                        }
                    }
                } finally {
                    ws.cancel()
                    events.messages.cancel()
                }
                0L
            } catch (e: CancellationException) {
                throw e
            } catch (_: CredentialRenewed) {
                log("$tag SOCKET close=1000 renew session")
                attempt = 0
                recovered = false
                continue
            } catch (e: IOException) {
                val now = SystemClock.elapsedRealtime()
                val endpoint = if (stage == "AUTH") refreshUrl else url
                val status = (e as? HttpFailure)?.status
                val retryAfter = (e as? HttpFailure)?.retryAfter ?: 0L
                val close = (e as? SocketClosed)?.code
                log("$tag $stage ${now - start}ms $endpoint " + RelayDiagnostics.describe(e, token))
                DiagLog.record("ws_error", "stage" to stage, "ms" to (now - start), "close" to (close ?: 0),
                    "status" to (status ?: 0), "msg" to RelayDiagnostics.describe(e, token))
                if (openedAt != 0L && now - openedAt >= 60_000) {
                    attempt = 0
                    recovered = false
                }
                when {
                    close == 1008 && e is SocketClosed && e.reason == "device revoked" ->
                        throw RelayStopped(RelayIssue.REPAIR)
                    close == 4001 -> {
                        // Another socket with this device's credentials took over the relay slot, most
                        // often our own previous connection that was still half open. Reconnect with a
                        // fresh token after the short backoff instead of pausing until someone opens the app.
                        rejected = token
                        quick = true
                        log("$tag SOCKET close=4001 replaced; reconnecting")
                    }
                    status == 401 || status == 403 -> {
                        if (stage == "AUTH" || recovered) {
                            throw RelayStopped(if (status == 403) RelayIssue.DENIED else RelayIssue.REPAIR)
                        }
                        rejected = token
                        recovered = true
                        state(false, RelayIssue.REFRESH)
                        log(tr(R.string.relay_refresh))
                        if (retryAfter > 0) delay(retryAfter)
                        continue
                    }
                    close == 1008 -> {
                        // The relay ended this socket (for example the device token expired while the
                        // phone slept, or a newer connection replaced it). A fresh token and the short
                        // backoff bring the worker back online without waking anyone up.
                        rejected = token
                        quick = true
                        log("$tag SOCKET close=1008 session ended; refreshing and reconnecting")
                    }
                    status != null && (status in 300..399 || status in listOf(400,404,405,426)) ->
                        throw RelayStopped(RelayIssue.ADDRESS)
                }
                state(false, RelayDiagnostics.transient(e))
                retryAfter
            }
            val wait = maxOf(backoff, if (quick) NetworkPolicy.quickReconnect() else NetworkPolicy.reconnect(attempt++))
            log(tr(R.string.retry_in, (wait + 999) / 1000))
            if (network == null || backoff > 0) delay(wait)
            else withTimeoutOrNull(wait) { network.first { it != path } }
        }
    }
}
