package com.thething.app.net

import com.thething.app.model.ConnectionStatus
import com.thething.app.model.ThingState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

class ThingSocketClient(
    private val url: String = "ws://127.0.0.1:27190",
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }
    private val client = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val _state = MutableStateFlow(ThingState())
    val state: StateFlow<ThingState> = _state.asStateFlow()

    private val _connection = MutableStateFlow(ConnectionStatus.DISCONNECTED)
    val connection: StateFlow<ConnectionStatus> = _connection.asStateFlow()

    private var socket: WebSocket? = null
    private var connectJob: Job? = null

    fun start() {
        if (connectJob?.isActive == true) return
        connectJob = scope.launch {
            while (isActive) {
                if (_connection.value == ConnectionStatus.DISCONNECTED) {
                    connectOnce()
                }
                delay(2000)
            }
        }
    }

    fun stop() {
        connectJob?.cancel()
        socket?.close(1000, "Closing")
        socket = null
        _connection.value = ConnectionStatus.DISCONNECTED
    }

    fun sendJson(payload: String) {
        socket?.send(payload)
    }

    private fun connectOnce() {
        _connection.value = ConnectionStatus.CONNECTING
        val request = Request.Builder().url(url).build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                _connection.value = ConnectionStatus.CONNECTED
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    if (text.contains("\"type\":\"state\"")) {
                        val parsed = json.decodeFromString<ThingState>(text)
                        _state.value = parsed
                    }
                } catch (_: Exception) {
                    // Ignore malformed packets
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                _connection.value = ConnectionStatus.DISCONNECTED
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                _connection.value = ConnectionStatus.DISCONNECTED
            }
        })
    }
}
