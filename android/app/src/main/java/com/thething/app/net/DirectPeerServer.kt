package com.thething.app.net

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import com.thething.app.ui.FaceIdentityRecognizer
import com.thething.app.ui.RecentFaceSightings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.security.auth.x500.X500Principal
import kotlin.math.abs

/**
 * Pure cryptographic and authentication helpers for direct phone-to-LapDeck TLS + HMAC links.
 */
internal object DirectPeerCrypto {
    private const val MAX_SIGNATURE_AGE_SEC = 300L
    private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    fun hmacSha256Hex(secret: String, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(message.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun webSocketAcceptKey(clientKey: String): String {
        val sha1 = MessageDigest.getInstance("SHA-1")
            .digest((clientKey.trim() + WS_GUID).toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(sha1)
    }

    fun verifyDeviceAuth(
        msg: JsonObject,
        devices: Map<String, String>,
        seenSignatures: MutableMap<String, Long>,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): Pair<Boolean, String> {
        if (msg.str("cmd") != "auth_device") {
            return Pair(false, "auth_required")
        }
        val deviceId = msg.str("device_id").trim()
        val tsRaw = msg.str("ts").trim()
        val nonce = msg.str("nonce")
        val sig = msg.str("sig").trim().lowercase()
        if (deviceId.isEmpty() || sig.length != 64) {
            return Pair(false, "missing_credentials")
        }
        val secret = devices[deviceId]?.takeIf { it.isNotBlank() }
            ?: return Pair(false, "unknown_device")
        val ts = tsRaw.toLongOrNull() ?: return Pair(false, "invalid_timestamp")
        if (abs(nowSec - ts) > MAX_SIGNATURE_AGE_SEC) {
            return Pair(false, "stale_timestamp")
        }
        val digest = sha256Hex(nonce.toByteArray(Charsets.UTF_8))
        val expected = hmacSha256Hex(secret, "$deviceId\n$ts\n$digest")
        if (!MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), sig.toByteArray(Charsets.UTF_8))) {
            return Pair(false, "invalid_signature")
        }
        synchronized(seenSignatures) {
            val cutoff = nowSec - (MAX_SIGNATURE_AGE_SEC + 15L)
            val iter = seenSignatures.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().value < cutoff) iter.remove()
            }
            if (seenSignatures.containsKey(sig)) {
                return Pair(false, "replayed_signature")
            }
            seenSignatures[sig] = nowSec
        }
        return Pair(true, "ok")
    }

    fun buildSslContextFromPem(certPem: String, keyPem: String): Pair<SSLContext, String> {
        val certFactory = CertificateFactory.getInstance("X.509")
        val cert = certFactory.generateCertificate(
            ByteArrayInputStream(certPem.toByteArray(Charsets.UTF_8)),
        ) as X509Certificate
        val fpHex = sha256Hex(cert.encoded).uppercase()

        val base64Key = keyPem
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("-----") }
            .joinToString("")
        val keyDer = Base64.getDecoder().decode(base64Key)
        val keySpec = PKCS8EncodedKeySpec(keyDer)
        val privateKey: PrivateKey = runCatching {
            KeyFactory.getInstance("RSA").generatePrivate(keySpec)
        }.getOrElse {
            KeyFactory.getInstance("EC").generatePrivate(keySpec)
        }

        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("peer", privateKey, CharArray(0), arrayOf(cert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, CharArray(0))
        }
        val ssl = SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, null, SecureRandom())
        }
        return Pair(ssl, fpHex)
    }
}

internal fun JsonObject.str(key: String): String =
    (this[key] as? JsonPrimitive)?.content ?: ""

/**
 * Keystore AES-GCM encrypted store for direct peer TLS + device HMAC secrets on the phone,
 * allowing Pixel 7a to serve LapDeck directly even when the laptop is completely powered off.
 */
internal object DirectPeerStore {
    data class Config(
        val port: Int,
        val devices: Map<String, String>,
        val certPem: String,
        val keyPem: String,
    )

    private const val FILE_NAME = "direct_peer_secret.bin"
    private const val AES_KEY_ALIAS = "the_thing_direct_peer_aes_v1"
    private const val FALLBACK_TLS_ALIAS = "the_thing_direct_tls_ec_v1"
    private const val GCM_TAG_BITS = 128

    @Synchronized
    fun save(context: Context, config: Config): Boolean {
        return try {
            val devicesObj = JSONObject()
            for ((k, v) in config.devices) {
                if (k.isNotBlank() && v.isNotBlank()) devicesObj.put(k, v)
            }
            val json = JSONObject()
                .put("port", config.port)
                .put("devices", devicesObj)
                .put("cert_pem", config.certPem)
                .put("key_pem", config.keyPem)
                .toString()
            writeEncrypted(context, json)
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    fun load(context: Context): Config? {
        val raw = readEncrypted(context) ?: return null
        return try {
            val json = JSONObject(raw)
            val port = json.optInt("port", DirectPeerServer.DEFAULT_PORT).coerceIn(1024, 65535)
            val devObj = json.optJSONObject("devices") ?: JSONObject()
            val devices = LinkedHashMap<String, String>()
            for (k in devObj.keys()) {
                val v = devObj.optString(k).trim()
                if (v.isNotEmpty()) devices[k] = v
            }
            val certPem = json.optString("cert_pem").trim()
            val keyPem = json.optString("key_pem").trim()
            Config(port = port, devices = devices, certPem = certPem, keyPem = keyPem)
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun buildOrFallbackSsl(context: Context): Triple<Int, Map<String, String>, Pair<SSLContext, String>> {
        val stored = load(context)
        if (stored != null && stored.certPem.isNotEmpty() && stored.keyPem.isNotEmpty() && stored.devices.isNotEmpty()) {
            val sslPair = runCatching {
                DirectPeerCrypto.buildSslContextFromPem(stored.certPem, stored.keyPem)
            }.getOrNull()
            if (sslPair != null) {
                return Triple(stored.port, stored.devices, sslPair)
            }
        }
        val fallbackDevices = if (stored != null && stored.devices.isNotEmpty()) {
            stored.devices
        } else {
            val generated = ByteArray(32).also { SecureRandom().nextBytes(it) }
                .joinToString("") { "%02x".format(it) }
            val map = mapOf("lap-deck" to generated)
            save(
                context,
                Config(
                    port = stored?.port ?: DirectPeerServer.DEFAULT_PORT,
                    devices = map,
                    certPem = "",
                    keyPem = "",
                ),
            )
            map
        }
        val sslPair = buildAndroidKeyStoreSsl()
        return Triple(stored?.port ?: DirectPeerServer.DEFAULT_PORT, fallbackDevices, sslPair)
    }

    private fun buildAndroidKeyStoreSsl(): Pair<SSLContext, String> {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!keyStore.containsAlias(FALLBACK_TLS_ALIAS)) {
            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            kpg.initialize(
                KeyGenParameterSpec.Builder(
                    FALLBACK_TLS_ALIAS,
                    KeyProperties.PURPOSE_SIGN,
                )
                    .setAlgorithmParameterSpec(java.security.spec.ECGenParameterSpec("secp256r1"))
                    .setCertificateSubject(X500Principal("CN=the-thing-pixel"))
                    .setDigests(
                        KeyProperties.DIGEST_NONE,
                        KeyProperties.DIGEST_SHA256,
                        KeyProperties.DIGEST_SHA384,
                        KeyProperties.DIGEST_SHA512,
                    )
                    .build(),
            )
            kpg.generateKeyPair()
        }
        val cert = keyStore.getCertificate(FALLBACK_TLS_ALIAS) as X509Certificate
        val fpHex = DirectPeerCrypto.sha256Hex(cert.encoded).uppercase()
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, null)
        }
        val ssl = SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, null, SecureRandom())
        }
        return Pair(ssl, fpHex)
    }

    private fun writeEncrypted(context: Context, plaintext: String): Boolean {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, aesSecretKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val dir = context.applicationContext.noBackupFilesDir
        val dest = File(dir, FILE_NAME)
        val tmp = File(dir, "$FILE_NAME.tmp")
        tmp.outputStream().use { out ->
            out.write(iv.size)
            out.write(iv)
            out.write(ciphertext)
        }
        if (dest.exists()) dest.delete()
        return tmp.renameTo(dest)
    }

    private fun readEncrypted(context: Context): String? {
        val file = File(context.applicationContext.noBackupFilesDir, FILE_NAME)
        if (!file.isFile) return null
        return try {
            val bytes = file.readBytes()
            val ivLen = bytes[0].toInt() and 0xFF
            if (ivLen <= 0 || bytes.size <= 1 + ivLen) return null
            val iv = bytes.copyOfRange(1, 1 + ivLen)
            val ciphertext = bytes.copyOfRange(1 + ivLen, bytes.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, aesSecretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun aesSecretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(AES_KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                AES_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return gen.generateKey()
    }
}

/**
 * Embedded pinned-TLS WebSocket server running directly on the watcher phone (Pixel 7a).
 *
 * Serves:
 * - `wss://<phone-ip>:27193/stream`: live RAM-only camera frames + numbered face boxes + live categorization
 * - `wss://<phone-ip>:27193/faces`: recent face sightings & timings + saved face management
 * - `https://<phone-ip>:27193/health`: lightweight reachability check
 *
 * Operates completely independently of the laptop and connector daemon.
 */
object DirectPeerServer {
    const val DEFAULT_PORT = 27193
    private const val LOG_TAG = "DirectPeerServer"
    private const val MAX_STREAM_DURATION_SEC = 180
    private const val CONSENT_TIMEOUT_SEC = 20L
    private const val FRAME_QUEUE_CAPACITY = 2
    private const val MAX_INBOUND_FRAME_BYTES = 64 * 1024
    private const val MAX_OUTBOUND_FRAME_BYTES = 512 * 1024

    interface FaceBridge {
        fun directoryJson(): String
        fun applyAction(req: JsonObject): Pair<Boolean, String>
    }

    private class WsConnection(val socket: SSLSocket, val path: String) : AutoCloseable {
        private val input = BufferedInputStream(socket.inputStream, 8 * 1024)
        private val output = BufferedOutputStream(socket.outputStream, 32 * 1024)
        private val writeLock = Any()
        private val closed = AtomicBoolean(false)

        val isClosed: Boolean get() = closed.get() || socket.isClosed

        fun sendText(text: String): Boolean {
            val payload = text.toByteArray(Charsets.UTF_8)
            return writeFrame(0x81, payload)
        }

        fun sendBinary(bytes: ByteArray): Boolean = writeFrame(0x82, bytes)

        fun sendPing(): Boolean = writeFrame(0x89, ByteArray(0))

        fun sendPong(payload: ByteArray): Boolean = writeFrame(0x8A, payload)

        fun sendClose(code: Int = 1000, reason: String = "") {
            if (!closed.compareAndSet(false, true)) return
            val reasonBytes = reason.take(90).toByteArray(Charsets.UTF_8)
            val payload = ByteArray(2 + reasonBytes.size)
            payload[0] = ((code ushr 8) and 0xFF).toByte()
            payload[1] = (code and 0xFF).toByte()
            System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.size)
            writeFrame(0x88, payload, allowWhenClosing = true)
            runCatching { socket.close() }
        }

        private fun writeFrame(opcodeByte: Int, payload: ByteArray, allowWhenClosing: Boolean = false): Boolean {
            if (!allowWhenClosing && isClosed) return false
            return try {
                synchronized(writeLock) {
                    output.write(opcodeByte)
                    val len = payload.size
                    when {
                        len <= 125 -> output.write(len)
                        len <= 65535 -> {
                            output.write(126)
                            output.write((len ushr 8) and 0xFF)
                            output.write(len and 0xFF)
                        }
                        else -> {
                            output.write(127)
                            val longLen = len.toLong()
                            for (shift in 56 downTo 0 step 8) {
                                output.write(((longLen ushr shift) and 0xFFL).toInt())
                            }
                        }
                    }
                    if (payload.isNotEmpty()) {
                        output.write(payload)
                    }
                    output.flush()
                }
                true
            } catch (_: Exception) {
                close()
                false
            }
        }

        fun readNextTextMessage(): String? {
            var messageOpcode = 0
            val accumulator = ByteArrayOutputStream()
            while (!isClosed) {
                val b0 = input.read()
                if (b0 < 0) return null
                val b1 = input.read()
                if (b1 < 0) return null

                val fin = (b0 and 0x80) != 0
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var len = (b1 and 0x7F).toLong()
                if (len == 126L) {
                    val hi = readExactByte(input)
                    val lo = readExactByte(input)
                    len = ((hi shl 8) or lo).toLong()
                } else if (len == 127L) {
                    var v = 0L
                    repeat(8) {
                        v = (v shl 8) or readExactByte(input).toLong()
                    }
                    len = v
                }
                if (len < 0L || len > MAX_INBOUND_FRAME_BYTES) {
                    sendClose(1009, "frame_too_large")
                    return null
                }
                val mask = if (masked) {
                    ByteArray(4).also { readFully(input, it) }
                } else null
                val frameBytes = ByteArray(len.toInt()).also { readFully(input, it) }
                if (mask != null) {
                    for (i in frameBytes.indices) {
                        frameBytes[i] = (frameBytes[i].toInt() xor mask[i and 3].toInt()).toByte()
                    }
                }

                when (opcode) {
                    0x8 -> { // Close
                        sendClose(1000, "bye")
                        return null
                    }
                    0x9 -> { // Ping
                        sendPong(frameBytes)
                        continue
                    }
                    0xA -> continue // Pong
                    0x1, 0x2 -> {
                        messageOpcode = opcode
                        accumulator.reset()
                        accumulator.write(frameBytes)
                    }
                    0x0 -> {
                        if (accumulator.size() + frameBytes.size > MAX_INBOUND_FRAME_BYTES) {
                            sendClose(1009, "message_too_large")
                            return null
                        }
                        accumulator.write(frameBytes)
                    }
                    else -> return null
                }

                if (fin) {
                    if (messageOpcode == 0x1) {
                        return String(accumulator.toByteArray(), Charsets.UTF_8)
                    }
                    accumulator.reset()
                }
            }
            return null
        }

        override fun close() {
            closed.set(true)
            runCatching { socket.close() }
        }
    }

    private class ActiveDirectStream(
        val sessionId: String,
        val conn: WsConnection,
        val queue: ArrayBlockingQueue<ByteArray> = ArrayBlockingQueue(FRAME_QUEUE_CAPACITY),
        val closed: AtomicBoolean = AtomicBoolean(false),
    )

    private val _signals = MutableStateFlow<JSONObject?>(null)
    val signals: StateFlow<JSONObject?> = _signals.asStateFlow()

    @Volatile var consentMode: String = "always"
    @Volatile var awayArmed: Boolean = false
    @Volatile var externalStreamBusy: Boolean = false

    @Volatile private var appContext: Context? = null
    @Volatile private var faceBridge: FaceBridge? = null
    @Volatile private var serverSocket: SSLServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var runningFingerprint: String = ""
    @Volatile private var boundPortValue: Int = 0
    @Volatile private var devicesMap: Map<String, String> = emptyMap()
    @Volatile private var activeStream: ActiveDirectStream? = null

    private val seenSignatures = LinkedHashMap<String, Long>()
    private val faceSubscribers = CopyOnWriteArraySet<WsConnection>()
    private val consentWaiters = ConcurrentHashMap<String, CompletableFuture<Boolean>>()
    private val workerPool = Executors.newCachedThreadPool { r ->
        Thread(r, "direct-peer-worker").apply { isDaemon = true }
    }
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "direct-peer-sched").apply { isDaemon = true }
    }
    @Volatile private var pendingBroadcastFuture: ScheduledFuture<*>? = null
    @Volatile private var wifiLock: WifiManager.WifiLock? = null
    @Volatile private var wakeLock: PowerManager.WakeLock? = null

    private val sightingListener: () -> Unit = {
        scheduleDirectoryBroadcast()
    }

    val isRunning: Boolean get() = serverSocket?.isClosed == false
    val boundPort: Int get() = boundPortValue
    val certificateFingerprint: String get() = runningFingerprint
    val isStreaming: Boolean get() = activeStream?.closed?.get() == false
    val activeSessionId: String? get() = activeStream?.takeIf { !it.closed.get() }?.sessionId

    @Synchronized
    fun start(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (faceBridge == null) {
            faceBridge = createAndroidFaceBridge(ctx)
        }
        RecentFaceSightings.addListener(sightingListener)
        val (port, devices, sslPair) = try {
            DirectPeerStore.buildOrFallbackSsl(ctx)
        } catch (e: Exception) {
            safeLogWarn("Failed to initialize direct peer TLS: ${e.message}")
            return
        }
        val (sslContext, fpHex) = sslPair
        devicesMap = devices
        if (isRunning && runningFingerprint == fpHex && boundPortValue == port) {
            return
        }
        startWithSsl(port = port, devices = devices, sslContext = sslContext, fingerprintHex = fpHex)
    }

    /** Entry point for JVM unit tests with injected TLS context and FaceBridge. */
    @Synchronized
    internal fun startForTest(
        port: Int = 0,
        devices: Map<String, String>,
        sslContext: SSLContext,
        fingerprintHex: String,
        bridge: FaceBridge,
    ): Int {
        faceBridge = bridge
        startWithSsl(port = port, devices = devices, sslContext = sslContext, fingerprintHex = fingerprintHex)
        return boundPortValue
    }

    @Synchronized
    private fun startWithSsl(
        port: Int,
        devices: Map<String, String>,
        sslContext: SSLContext,
        fingerprintHex: String,
    ) {
        stopSocketOnly()
        devicesMap = devices
        try {
            val sock = (sslContext.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
                reuseAddress = true
                bind(InetSocketAddress("0.0.0.0", port), 16)
            }
            serverSocket = sock
            boundPortValue = sock.localPort
            runningFingerprint = fingerprintHex
            val thread = Thread({ acceptLoop(sock) }, "direct-peer-accept").apply {
                isDaemon = true
                start()
            }
            acceptThread = thread
            safeLogInfo("Direct peer WSS listening on 0.0.0.0:$boundPortValue (fp=${fingerprintHex.take(16)})")
        } catch (e: Exception) {
            safeLogWarn("Could not bind direct peer WSS on port $port: ${e.message}")
        }
    }

    fun applySyncPayload(context: Context, msg: JSONObject) {
        val ctx = context.applicationContext
        val port = msg.optInt("port", DEFAULT_PORT).coerceIn(1024, 65535)
        val certPem = msg.optString("cert_pem").trim()
        val keyPem = msg.optString("key_pem").trim()
        val devObj = msg.optJSONObject("devices") ?: JSONObject()
        val devices = LinkedHashMap<String, String>()
        for (k in devObj.keys()) {
            val v = devObj.optString(k).trim()
            if (v.isNotEmpty()) devices[k] = v
        }
        if (devices.isEmpty() || certPem.isEmpty() || keyPem.isEmpty()) return
        val newFp = runCatching {
            DirectPeerCrypto.buildSslContextFromPem(certPem, keyPem).second
        }.getOrNull() ?: return

        val existing = DirectPeerStore.load(ctx)
        val unchanged = existing != null &&
            existing.port == port &&
            existing.devices == devices &&
            existing.certPem == certPem &&
            isRunning &&
            runningFingerprint == newFp
        if (unchanged) return

        if (DirectPeerStore.save(ctx, DirectPeerStore.Config(port, devices, certPem, keyPem))) {
            safeLogInfo("Synced direct peer TLS & device verifier from paired daemon (fp=${newFp.take(16)})")
            start(ctx)
        }
    }

    @Synchronized
    fun stop() {
        RecentFaceSightings.removeListener(sightingListener)
        stopActiveStream("server_stopping")
        for (sub in faceSubscribers) {
            runCatching { sub.close() }
        }
        faceSubscribers.clear()
        stopSocketOnly()
    }

    @Synchronized
    private fun stopSocketOnly() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        boundPortValue = 0
        acceptThread?.interrupt()
        acceptThread = null
    }

    fun submitConsent(sessionId: String, allow: Boolean) {
        consentWaiters.remove(sessionId)?.complete(allow)
    }

    fun pushFrame(frameBytes: ByteArray): Boolean {
        val session = activeStream ?: return false
        if (session.closed.get()) return false
        if (frameBytes.size < 10 || frameBytes.size > MAX_OUTBOUND_FRAME_BYTES) return false
        while (!session.queue.offer(frameBytes)) {
            session.queue.poll() ?: break
        }
        return true
    }

    fun stopActiveStream(reason: String = "stopped_local") {
        val session = activeStream ?: return
        closeDirectStream(session, reason)
    }

    private fun scheduleDirectoryBroadcast() {
        pendingBroadcastFuture?.cancel(false)
        pendingBroadcastFuture = scheduler.schedule(
            { broadcastFaceDirectory() },
            750L,
            TimeUnit.MILLISECONDS,
        )
    }

    fun broadcastFaceDirectory() {
        val payload = buildDirectoryEnvelope() ?: return
        activeStream?.takeIf { !it.closed.get() }?.conn?.sendText(payload)
        val dead = ArrayList<WsConnection>()
        for (sub in faceSubscribers) {
            if (sub.isClosed || !sub.sendText(payload)) {
                dead += sub
            }
        }
        if (dead.isNotEmpty()) {
            faceSubscribers.removeAll(dead.toSet())
        }
    }

    private fun buildDirectoryEnvelope(): String? {
        val bridge = faceBridge ?: return null
        return runCatching {
            val dirElem = Json.parseToJsonElement(bridge.directoryJson())
            buildJsonObject {
                put("type", "face_directory")
                put("watcher_online", true)
                put("direct", true)
                put("directory", dirElem)
            }.toString()
        }.getOrNull()
    }

    private fun acceptLoop(sock: SSLServerSocket) {
        while (!sock.isClosed && !Thread.currentThread().isInterrupted) {
            val client = try {
                sock.accept() as SSLSocket
            } catch (_: Exception) {
                if (sock.isClosed) break else continue
            }
            workerPool.execute { handleSocket(client) }
        }
    }

    private fun handleSocket(socket: SSLSocket) {
        try {
            socket.soTimeout = 10_000
            socket.tcpNoDelay = true
            socket.startHandshake()
            val conn = performUpgrade(socket) ?: return
            socket.soTimeout = 45_000
            conn.use { ws ->
                when (ws.path) {
                    "/faces" -> serveFacesClient(ws)
                    "/stream" -> serveStreamClient(ws)
                    else -> ws.sendClose(4404, "not_found")
                }
            }
        } catch (_: Exception) {
            runCatching { socket.close() }
        }
    }

    private fun performUpgrade(socket: SSLSocket): WsConnection? {
        val rawHeader = readHttpHeaderBytes(socket.inputStream) ?: run {
            runCatching { socket.close() }
            return null
        }
        val lines = String(rawHeader, Charsets.UTF_8).split("\r\n")
        val requestParts = lines.firstOrNull()?.split(" ") ?: run {
            runCatching { socket.close() }
            return null
        }
        if (requestParts.size < 2 || !requestParts[0].equals("GET", ignoreCase = true)) {
            runCatching { socket.close() }
            return null
        }
        val rawTarget = requestParts[1]
        val path = rawTarget.substringBefore('?').ifBlank { "/" }
        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
        }
        val upgrade = headers["upgrade"].orEmpty()
        val wsKey = headers["sec-websocket-key"].orEmpty()
        if (!upgrade.contains("websocket", ignoreCase = true) || wsKey.isEmpty()) {
            if (path == "/health") {
                val body = buildJsonObject {
                    put("ok", true)
                    put("direct", true)
                    put("fp", runningFingerprint)
                    put("stream_active", isStreaming)
                }.toString().toByteArray(Charsets.UTF_8)
                val resp = (
                    "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/json\r\n" +
                        "Content-Length: ${body.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray(Charsets.UTF_8)
                socket.outputStream.write(resp)
                socket.outputStream.write(body)
                socket.outputStream.flush()
            }
            runCatching { socket.close() }
            return null
        }

        val acceptKey = DirectPeerCrypto.webSocketAcceptKey(wsKey)
        val handshake = (
            "HTTP/1.1 101 Switching Protocols\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: $acceptKey\r\n\r\n"
            ).toByteArray(Charsets.UTF_8)
        socket.outputStream.write(handshake)
        socket.outputStream.flush()
        return WsConnection(socket, path)
    }

    private fun authenticateClient(ws: WsConnection, isStream: Boolean): Boolean {
        val prevTimeout = ws.socket.soTimeout
        ws.socket.soTimeout = 8_000
        val firstMsg = try {
            ws.readNextTextMessage()
        } catch (_: Exception) {
            null
        }
        if (firstMsg == null) {
            ws.sendClose(4403, "auth_required")
            return false
        }
        val json = runCatching { Json.parseToJsonElement(firstMsg).jsonObject }.getOrNull()
        if (json == null) {
            ws.sendClose(4403, "bad_json")
            return false
        }
        val (ok, reason) = DirectPeerCrypto.verifyDeviceAuth(json, devicesMap, seenSignatures)
        if (!ok) {
            val errType = if (isStream) "stream_error" else "error"
            ws.sendText(buildJsonObject { put("type", errType); put("error", reason) }.toString())
            ws.sendClose(4403, reason)
            return false
        }
        ws.socket.soTimeout = prevTimeout
        return true
    }

    private fun serveFacesClient(ws: WsConnection) {
        if (!authenticateClient(ws, isStream = false)) return
        faceSubscribers.add(ws)
        try {
            buildDirectoryEnvelope()?.let { ws.sendText(it) }
            while (!ws.isClosed) {
                val raw = try {
                    ws.readNextTextMessage() ?: break
                } catch (_: SocketTimeoutException) {
                    if (!ws.sendPing()) break
                    continue
                }
                val req = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: continue
                when (req.str("cmd").ifBlank { req.str("type") }) {
                    "ping" -> ws.sendText("""{"type":"pong"}""")
                    "get_faces" -> buildDirectoryEnvelope()?.let { ws.sendText(it) }
                    "face_action" -> {
                        val ack = executeFaceAction(req)
                        ws.sendText(ack)
                        broadcastFaceDirectory()
                    }
                }
            }
        } finally {
            faceSubscribers.remove(ws)
        }
    }

    private fun serveStreamClient(ws: WsConnection) {
        if (!authenticateClient(ws, isStream = true)) return

        if (externalStreamBusy || isStreaming) {
            ws.sendText("""{"type":"stream_error","error":"stream_busy"}""")
            ws.sendClose(4409, "stream_busy")
            return
        }

        val sessionId = "direct-" + UUID.randomUUID().toString().replace("-", "").take(10)
        val allowed = when {
            consentMode == "never" -> false
            awayArmed || consentMode == "always" -> true
            else -> requestInteractiveConsent(sessionId)
        }
        if (!allowed) {
            val code = if (consentMode == "never") "consent_denied" else "consent_required"
            ws.sendText(buildJsonObject { put("type", "stream_error"); put("error", code) }.toString())
            ws.sendClose(4403, code)
            return
        }

        val session = synchronized(this) {
            if (externalStreamBusy || isStreaming) null
            else ActiveDirectStream(sessionId = sessionId, conn = ws).also { activeStream = it }
        }
        if (session == null) {
            ws.sendText("""{"type":"stream_error","error":"stream_busy"}""")
            ws.sendClose(4409, "stream_busy")
            return
        }

        acquireStreamLocks()
        CameraStreamFrames.sessionId = sessionId
        emitSignal("direct_stream_start", sessionId)

        ws.sendText(
            buildJsonObject {
                put("type", "stream_started")
                put("session_id", sessionId)
                put("max_duration_sec", MAX_STREAM_DURATION_SEC)
                put("direct", true)
            }.toString(),
        )
        buildDirectoryEnvelope()?.let { ws.sendText(it) }

        val ttlFuture = scheduler.schedule(
            { closeDirectStream(session, "max_duration_reached") },
            MAX_STREAM_DURATION_SEC.toLong(),
            TimeUnit.SECONDS,
        )
        val senderThread = Thread(
            {
                try {
                    while (!session.closed.get() && !ws.isClosed) {
                        val frame = session.queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                        if (!ws.sendBinary(frame)) {
                            closeDirectStream(session, "viewer_disconnected")
                            break
                        }
                    }
                } catch (_: InterruptedException) {
                }
            },
            "direct-stream-sender",
        ).apply {
            isDaemon = true
            start()
        }

        try {
            while (!session.closed.get() && !ws.isClosed) {
                val raw = try {
                    ws.readNextTextMessage() ?: break
                } catch (_: SocketTimeoutException) {
                    if (!ws.sendPing()) break
                    continue
                }
                val req = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: continue
                when (req.str("cmd").ifBlank { req.str("type") }) {
                    "stop" -> {
                        closeDirectStream(session, "stopped_remote")
                        return
                    }
                    "ping" -> ws.sendText("""{"type":"pong"}""")
                    "get_faces" -> buildDirectoryEnvelope()?.let { ws.sendText(it) }
                    "face_action" -> {
                        val ack = executeFaceAction(req)
                        ws.sendText(ack)
                        broadcastFaceDirectory()
                    }
                }
            }
        } finally {
            ttlFuture.cancel(false)
            closeDirectStream(session, "viewer_disconnected")
            senderThread.interrupt()
        }
    }

    private fun closeDirectStream(session: ActiveDirectStream, reason: String) {
        if (!session.closed.compareAndSet(false, true)) return
        synchronized(this) {
            if (activeStream === session) {
                activeStream = null
            }
        }
        if (CameraStreamFrames.sessionId == session.sessionId) {
            CameraStreamFrames.sessionId = null
        }
        releaseStreamLocks()
        runCatching {
            session.conn.sendText(
                buildJsonObject {
                    put("type", "stream_stopped")
                    put("reason", reason)
                    put("session_id", session.sessionId)
                }.toString(),
            )
        }
        session.conn.sendClose(1000, reason)
        emitSignal("direct_stream_stop", session.sessionId, reason = reason)
    }

    private fun requestInteractiveConsent(sessionId: String): Boolean {
        val future = CompletableFuture<Boolean>()
        consentWaiters[sessionId] = future
        emitSignal("direct_stream_request", sessionId, timeoutSec = CONSENT_TIMEOUT_SEC.toInt())
        return try {
            future.get(CONSENT_TIMEOUT_SEC, TimeUnit.SECONDS)
        } catch (_: Exception) {
            false
        } finally {
            consentWaiters.remove(sessionId)
        }
    }

    private fun emitSignal(type: String, sessionId: String, reason: String? = null, timeoutSec: Int? = null) {
        runCatching {
            val obj = JSONObject()
                .put("type", type)
                .put("session_id", sessionId)
                .put("ts", System.currentTimeMillis())
            if (reason != null) obj.put("reason", reason)
            if (timeoutSec != null) obj.put("timeout_sec", timeoutSec)
            _signals.value = obj
        }
    }

    private fun executeFaceAction(req: JsonObject): String {
        val reqId = req.str("req_id").ifBlank { "fa-${System.currentTimeMillis()}" }
        val bridge = faceBridge
        if (bridge == null) {
            return buildJsonObject {
                put("type", "face_action_ack")
                put("req_id", reqId)
                put("ok", false)
                put("detail", "Face recognizer unavailable")
            }.toString()
        }
        val (ok, detail) = runCatching { bridge.applyAction(req) }
            .getOrElse { Pair(false, it.message ?: "face action failed") }
        val dirElem = runCatching { Json.parseToJsonElement(bridge.directoryJson()) }.getOrNull()
        return buildJsonObject {
            put("type", "face_action_ack")
            put("req_id", reqId)
            put("ok", ok)
            put("detail", detail)
            if (dirElem != null) put("directory", dirElem)
        }.toString()
    }

    private fun createAndroidFaceBridge(context: Context): FaceBridge {
        val appCtx = context.applicationContext
        return object : FaceBridge {
            override fun directoryJson(): String =
                FaceIdentityRecognizer.buildDirectoryJson(FaceIdentityRecognizer.sharedStore(appCtx))

            override fun applyAction(req: JsonObject): Pair<Boolean, String> {
                val reqId = req.str("req_id").ifBlank { "direct" }
                return FaceIdentityRecognizer.applyManagementAction(
                    context = appCtx,
                    action = req.str("action"),
                    frameId = req.str("frame_id").takeIf { it.isNotBlank() },
                    trackId = req.str("track_id").takeIf { it.isNotBlank() },
                    profileId = req.str("profile_id").takeIf { it.isNotBlank() },
                    targetProfileId = req.str("target_profile_id").takeIf { it.isNotBlank() },
                    category = req.str("category").takeIf { it.isNotBlank() },
                    name = req.str("name").takeIf { it.isNotBlank() },
                    feedbackId = reqId,
                )
            }
        }
    }

    private fun acquireStreamLocks() {
        val ctx = appContext ?: return
        runCatching {
            val wm = ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm != null && wifiLock == null) {
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "thething:direct_stream").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } else {
                wifiLock?.takeIf { !it.isHeld }?.acquire()
            }
        }
        runCatching {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null && wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "thething:direct_stream").apply {
                    setReferenceCounted(false)
                    acquire((MAX_STREAM_DURATION_SEC + 10) * 1000L)
                }
            } else {
                wakeLock?.takeIf { !it.isHeld }?.acquire((MAX_STREAM_DURATION_SEC + 10) * 1000L)
            }
        }
    }

    private fun releaseStreamLocks() {
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
    }

    private fun readHttpHeaderBytes(input: InputStream): ByteArray? {
        val buf = ByteArrayOutputStream()
        var matchState = 0
        while (buf.size() < 8192) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            matchState = when {
                matchState == 0 && b == '\r'.code -> 1
                matchState == 1 && b == '\n'.code -> 2
                matchState == 2 && b == '\r'.code -> 3
                matchState == 3 && b == '\n'.code -> return buf.toByteArray()
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return null
    }

    private fun readExactByte(input: InputStream): Int {
        val b = input.read()
        if (b < 0) throw EOFException()
        return b
    }

    private fun readFully(input: InputStream, dst: ByteArray) {
        var off = 0
        while (off < dst.size) {
            val n = input.read(dst, off, dst.size - off)
            if (n < 0) throw EOFException()
            off += n
        }
    }

    private fun safeLogInfo(msg: String) {
        runCatching { Log.i(LOG_TAG, msg) }
    }

    private fun safeLogWarn(msg: String) {
        runCatching { Log.w(LOG_TAG, msg) }
    }
}
