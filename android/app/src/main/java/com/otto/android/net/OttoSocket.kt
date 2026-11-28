package com.otto.android.net

import com.otto.android.core.Proto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.random.Random

/**
 * The /ws socket: JSON control messages + binary PCM frames.
 *
 * Handles reconnect with exponential backoff (like web/app.js scheduleReconnect),
 * a 25 s ping keepalive, and reports close code 4401 (session expired) as fatal.
 */
sealed interface SocketEvent {
    data object Opened : SocketEvent
    data class Control(val message: kotlinx.serialization.json.JsonObject) : SocketEvent
    data class Audio(val bytes: ByteArray) : SocketEvent
    data class Closed(val code: Int, val reason: String) : SocketEvent
}

class OttoSocket(
    private val client: OkHttpClient,
    private val scope: CoroutineScope,
) {
    private var ws: WebSocket? = null
    private var pingJob: Job? = null
    private var reconnectJob: Job? = null
    private var attempt = 0
    private var closing = false
    private var base = ""
    private var token: String? = null

    private val _events = MutableSharedFlow<SocketEvent>(extraBufferCapacity = 256)
    val events: SharedFlow<SocketEvent> = _events.asSharedFlow()

    private val _open = MutableStateFlow(false)
    val open: StateFlow<Boolean> = _open

    val connected: Boolean get() = _open.value

    fun connect(baseUrl: String, sessionToken: String?) {
        closing = false
        base = baseUrl
        token = sessionToken
        openSocket()
    }

    private fun openSocket() {
        val url = base
            .replace("http://", "ws://")
            .replace("https://", "wss://")
            .trimEnd('/') + "/ws"
        val builder = Request.Builder().url(url)
        token?.let { builder.header("Cookie", "otto_session=$it") }
        val socket = client.newWebSocket(builder.build(), Listener())
        ws = socket
    }

    fun disconnect() {
        closing = true
        reconnectJob?.cancel()
        pingJob?.cancel()
        try {
            ws?.close(1000, "bye")
        } catch (e: Exception) {
        }
        ws = null
        _open.value = false
    }

    fun send(json: String): Boolean {
        val socket = ws ?: return false
        return try {
            socket.send(json)
        } catch (e: Exception) {
            false
        }
    }

    fun sendAudio(pcm: ShortArray): Boolean {
        val socket = ws ?: return false
        if (!_open.value) return false
        return try {
            socket.send(Proto.pcmToBytes(pcm).toByteString(0, pcm.size * 2))
        } catch (e: Exception) {
            false
        }
    }

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            attempt = 0
            _open.value = true
            _events.tryEmit(SocketEvent.Opened)
            pingJob?.cancel()
            pingJob = scope.launch {
                while (true) {
                    delay(PING_INTERVAL_MS)
                    send(Proto.ping())
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            Proto.parse(text)?.let { _events.tryEmit(SocketEvent.Control(it)) }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            _events.tryEmit(SocketEvent.Audio(bytes.toByteArray()))
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            finish(code, reason)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            finish(-1, t.message ?: "socket error")
        }

        private fun finish(code: Int, reason: String) {
            pingJob?.cancel()
            _open.value = false
            ws = null
            _events.tryEmit(SocketEvent.Closed(code, reason))
            if (closing) return
            // 4401 = server says the session is gone; never retry that loop.
            if (code == 4401) return
            scheduleReconnect()
        }
    }

    private fun scheduleReconnect() {
        reconnectJob?.cancel()
        attempt += 1
        val delayMs = min(15000.0, 600.0 * Math.pow(1.8, attempt - 1.0)) + Random.nextDouble() * 250.0
        reconnectJob = scope.launch {
            delay(delayMs.toLong())
            if (!closing) openSocket()
        }
    }

    /** Reset backoff after a successful turn of the crank (used on manual retry). */
    fun resetBackoff() {
        attempt = 0
    }

    companion object {
        private const val PING_INTERVAL_MS = 25_000L

        fun newHttpClient(): OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS) // websocket: no read timeout
                .pingInterval(30, TimeUnit.SECONDS)
                .build()
    }
}
