package com.thething.app.net

import android.net.Uri
import com.thething.app.model.ConnectionStatus
import com.thething.app.model.ThingState
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class ThingSocketClient(
    private val usbUrl: String = "ws://127.0.0.1:27190",
) {
    data class WifiConfig(
        val host: String,
        val port: Int,
        val fingerprint: String,
        val token: String,
    )

    data class PairingResult(
        val ok: Boolean,
        val config: WifiConfig? = null,
        val error: String? = null,
    )

    private data class PairLink(
        val host: String,
        val port: Int,
        val fingerprint: String,
        val code: String,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }
    private val baseClient = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val _state = MutableStateFlow(ThingState())
    val state: StateFlow<ThingState> = _state.asStateFlow()

    private val _connection = MutableStateFlow(ConnectionStatus.DISCONNECTED)
    val connection: StateFlow<ConnectionStatus> = _connection.asStateFlow()

    private val _wifiStatus = MutableStateFlow<String?>(null)
    val wifiStatus: StateFlow<String?> = _wifiStatus.asStateFlow()

    /** Latest server-initiated camera stream control signal (request/start/stop/error). */
    private val _cameraSignal = MutableStateFlow<JSONObject?>(null)
    val cameraSignal: StateFlow<JSONObject?> = _cameraSignal.asStateFlow()

    @Volatile var onDirectPeerSync: ((JSONObject) -> Unit)? = null

    private var socket: WebSocket? = null
    private var connectJob: Job? = null
    @Volatile private var wifi: WifiConfig? = null
    @Volatile private var useWifiNext = false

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

    /** Send a binary camera frame (RAM-only) to the paired daemon. */
    fun sendBytes(frame: ByteArray): Boolean = socket?.send(frame.toByteString()) ?: false

    /** Apply (or clear) a paired Wi-Fi link. USB stays the first choice when the cable is attached. */
    fun setWifiConfig(config: WifiConfig?) {
        wifi = config
        useWifiNext = config != null
        reconnect()
    }

    fun reconnect() {
        socket?.cancel()
        socket = null
        _connection.value = ConnectionStatus.DISCONNECTED
    }

    fun pairWithLink(link: String, onResult: (PairingResult) -> Unit) {
        scope.launch {
            val parsed = parseLink(link)
            if (parsed == null) {
                val error = "Invalid pairing link"
                _wifiStatus.value = error
                onResult(PairingResult(false, error = error))
                return@launch
            }
            _wifiStatus.value = "Pairing with ${parsed.host}:${parsed.port}..."
            val result = performPairing(parsed)
            if (result.ok && result.config != null) {
                setWifiConfig(result.config)
                _wifiStatus.value = "Paired with ${result.config.host}:${result.config.port}"
            } else {
                _wifiStatus.value = result.error ?: "Pairing failed"
            }
            onResult(result)
        }
    }

    private fun parseLink(link: String): PairLink? {
        return try {
            val uri = Uri.parse(link.trim())
            if (!uri.scheme.equals("thething", ignoreCase = true)) return null
            val fp = (uri.getQueryParameter("fp") ?: "")
                .uppercase()
                .replace(Regex("[^0-9A-F]"), "")
            val port = (uri.getQueryParameter("port") ?: "27193").toIntOrNull() ?: return null
            val code = uri.getQueryParameter("c") ?: return null
            val hosts = (uri.getQueryParameter("h") ?: "")
                .split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (fp.length != 64 || hosts.isEmpty() || code.isEmpty()) return null
            val host = hosts.firstOrNull { !it.startsWith("127.") && it != "localhost" && it != "::1" } ?: hosts.first()
            PairLink(host, port, fp, code)
        } catch (_: Exception) {
            null
        }
    }

    private fun pinnedClient(fingerprint: String): OkHttpClient {
        val expected = fingerprint.uppercase().replace(Regex("[^0-9A-F]"), "")
        if (expected.length != 64) throw CertificateException("Bad fingerprint")
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val cert = chain?.firstOrNull() ?: throw CertificateException("No certificate")
                val digest = MessageDigest.getInstance("SHA-256")
                    .digest(cert.encoded)
                    .joinToString("") { "%02X".format(it) }
                if (!MessageDigest.isEqual(digest.toByteArray(), expected.toByteArray())) {
                    throw CertificateException("Certificate fingerprint mismatch")
                }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
        return OkHttpClient.Builder()
            .pingInterval(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .sslSocketFactory(ctx.socketFactory, trustManager)
            .hostnameVerifier { _, _ -> true }
            .build()
    }

    private suspend fun performPairing(link: PairLink): PairingResult {
        val client = try {
            pinnedClient(link.fingerprint)
        } catch (e: Exception) {
            return PairingResult(false, error = "TLS setup failed: ${e.message ?: "unknown"}")
        }
        val deferred = CompletableDeferred<PairingResult>()
        val request = Request.Builder().url("wss://${link.host}:${link.port}").build()
        var webSocket: WebSocket? = null
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                ws.send(JSONObject().put("cmd", "pair").put("code", link.code).toString())
            }

            override fun onMessage(ws: WebSocket, text: String) {
                try {
                    val msg = JSONObject(text)
                    when (msg.optString("type")) {
                        "paired" -> {
                            val token = msg.optString("token")
                            if (token.isNotEmpty()) {
                                deferred.complete(
                                    PairingResult(
                                        ok = true,
                                        config = WifiConfig(link.host, link.port, link.fingerprint, token),
                                    )
                                )
                            } else {
                                deferred.complete(PairingResult(false, error = "Pairing reply had no token"))
                            }
                            ws.close(1000, "paired")
                        }
                        "error" -> {
                            val err = msg.optString("error", "pair_failed")
                            val label = when (err) {
                                "pair_failed" -> "Pairing failed: code is wrong or expired"
                                "unauthorized" -> "Pairing rejected"
                                else -> "Pairing failed: $err"
                            }
                            deferred.complete(PairingResult(false, error = label))
                            ws.close(1000, "error")
                        }
                    }
                } catch (e: Exception) {
                    deferred.complete(PairingResult(false, error = "Bad pairing reply"))
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                val msg = t.message ?: "Connection failed"
                val label = if (msg.contains("fingerprint", ignoreCase = true)) {
                    "Certificate fingerprint does not match the link"
                } else {
                    "Could not reach ${link.host}:${link.port} ($msg)"
                }
                deferred.complete(PairingResult(false, error = label))
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (!deferred.isCompleted) {
                    deferred.complete(PairingResult(false, error = "Pairing connection closed"))
                }
            }
        })
        val result = withTimeoutOrNull(15_000L) { deferred.await() }
            ?: PairingResult(false, error = "Pairing timed out")
        webSocket?.cancel()
        client.dispatcher.executorService.shutdown()
        return result
    }

    private fun connectOnce() {
        val cfg = wifi
        val viaWifi = cfg != null && useWifiNext
        _connection.value = ConnectionStatus.CONNECTING
        val url = if (viaWifi && cfg != null) "wss://${cfg.host}:${cfg.port}" else usbUrl
        val client = if (viaWifi && cfg != null) {
            try {
                pinnedClient(cfg.fingerprint)
            } catch (e: Exception) {
                _wifiStatus.value = "TLS setup failed: ${e.message ?: "unknown"}"
                useWifiNext = false
                _connection.value = ConnectionStatus.DISCONNECTED
                return
            }
        } else {
            baseClient
        }
        val request = Request.Builder().url(url).build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (viaWifi && cfg != null) {
                    webSocket.send(JSONObject().put("cmd", "auth").put("token", cfg.token).toString())
                }
                _connection.value = ConnectionStatus.CONNECTED
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                // Binary frames are only sent phone -> daemon; ignore any inbound binary.
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    if (text.contains("direct_peer_sync")) {
                        val syncObj = runCatching { JSONObject(text) }.getOrNull()
                        if (syncObj?.optString("type") == "direct_peer_sync") {
                            runCatching { onDirectPeerSync?.invoke(syncObj) }
                            return
                        }
                    }
                    if (
                        text.contains("camera_stream_") ||
                        text.contains("stream_error") ||
                        text.contains("face_manage_cmd") ||
                        text.contains("face_directory_pull")
                    ) {
                        val signal = JSONObject(text)
                        if (
                            signal.optString("type") in setOf(
                                "camera_stream_request",
                                "camera_stream_start",
                                "camera_stream_stop",
                                "stream_error",
                                "face_manage_cmd",
                                "face_directory_pull",
                            )
                        ) {
                            _cameraSignal.value = signal
                        }
                    }
                    if (text.contains("\"type\":\"state\"")) {
                        val parsed = json.decodeFromString<ThingState>(text)
                        _state.value = parsed
                    } else if (text.contains("\"type\":\"paired\"") || text.contains("\"type\":\"error\"")) {
                        val msg = JSONObject(text)
                        val error = msg.optString("type") + ":" + msg.optString("error")
                        if (msg.optString("type") == "error") {
                            _wifiStatus.value = when (msg.optString("error")) {
                                "unauthorized" -> "Wi-Fi pairing was revoked; pair again"
                                "pair_failed" -> "Pairing code is wrong or expired"
                                else -> "Wi-Fi link error: ${msg.optString("error")}"
                            }
                        }
                    }
                } catch (_: Exception) {
                    // Ignore malformed packets
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (viaWifi) {
                    useWifiNext = false
                    if (cfg != null && wifi != null) {
                        _wifiStatus.value = "Wi-Fi unreachable; trying USB"
                    }
                } else if (wifi != null) {
                    useWifiNext = true
                }
                _connection.value = ConnectionStatus.DISCONNECTED
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (viaWifi) {
                    useWifiNext = false
                } else if (wifi != null) {
                    useWifiNext = true
                }
                _connection.value = ConnectionStatus.DISCONNECTED
            }
        })
    }
}
