package com.thething.app.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class DirectPeerServerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @After
    fun tearDown() {
        DirectPeerServer.stop()
        CameraStreamFrames.sessionId = null
    }

    private fun buildAuthJson(
        secret: String,
        deviceId: String = "lap-deck",
        tsSec: Long = System.currentTimeMillis() / 1000L,
        nonce: String = "nonce-${System.nanoTime()}",
    ): JsonObject {
        val digest = DirectPeerCrypto.sha256Hex(nonce.toByteArray(Charsets.UTF_8))
        val sig = DirectPeerCrypto.hmacSha256Hex(secret, "$deviceId\n$tsSec\n$digest")
        return buildJsonObject {
            put("cmd", "auth_device")
            put("device_id", deviceId)
            put("ts", tsSec)
            put("nonce", nonce)
            put("sig", sig)
        }
    }

    private fun pinnedOkHttp(expectedFp: String): OkHttpClient {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val cert = chain?.firstOrNull() ?: throw CertificateException("no cert")
                val actual = MessageDigest.getInstance("SHA-256")
                    .digest(cert.encoded)
                    .joinToString("") { "%02X".format(it) }
                if (actual != expectedFp) throw CertificateException("fp mismatch")
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ssl = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(tm), SecureRandom())
        }
        return OkHttpClient.Builder()
            .sslSocketFactory(ssl.socketFactory, tm)
            .hostnameVerifier { _, _ -> true }
            .build()
    }

    @Test
    fun verifyDeviceAuthAcceptsValidHmacAndRejectsReplayAndStaleTimestamp() {
        val devices = mapOf("lap-deck" to "test-secret-key-123")
        val seen = LinkedHashMap<String, Long>()
        val now = 1_700_000_000L

        val valid = buildAuthJson("test-secret-key-123", tsSec = now, nonce = "n-1")
        val (ok1, reason1) = DirectPeerCrypto.verifyDeviceAuth(valid, devices, seen, nowSec = now)
        assertTrue(reason1, ok1)

        // Exact replay must be rejected
        val (okReplay, reasonReplay) = DirectPeerCrypto.verifyDeviceAuth(valid, devices, seen, nowSec = now + 1)
        assertFalse(okReplay)
        assertEquals("replayed_signature", reasonReplay)

        // Stale timestamp (> 300s) rejected
        val stale = buildAuthJson("test-secret-key-123", tsSec = now - 400L, nonce = "n-2")
        val (okStale, reasonStale) = DirectPeerCrypto.verifyDeviceAuth(stale, devices, seen, nowSec = now)
        assertFalse(okStale)
        assertEquals("stale_timestamp", reasonStale)

        // Wrong secret rejected
        val wrong = buildAuthJson("wrong-secret", tsSec = now, nonce = "n-3")
        val (okWrong, reasonWrong) = DirectPeerCrypto.verifyDeviceAuth(wrong, devices, seen, nowSec = now)
        assertFalse(okWrong)
        assertEquals("invalid_signature", reasonWrong)
    }

    @Test
    fun directPeerServerStreamsBinaryFramesAndHandlesFaceActionsOverPinnedTls() {
        val dir = tempFolder.newFolder("tls")
        val certFile = File(dir, "cert.pem")
        val keyFile = File(dir, "key.pem")
        val proc = ProcessBuilder(
            "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
            "-days", "1", "-subj", "/CN=the-thing-test",
            "-keyout", keyFile.absolutePath,
            "-out", certFile.absolutePath,
        ).redirectErrorStream(true).start()
        assertTrue("openssl exited ${proc.waitFor()}", proc.exitValue() == 0)

        val (sslContext, fpHex) = DirectPeerCrypto.buildSslContextFromPem(
            certFile.readText(),
            keyFile.readText(),
        )
        val secret = "deck-direct-secret-0123456789"
        val bridge = object : DirectPeerServer.FaceBridge {
            @Volatile var savedName = "Anuj"
            override fun directoryJson(): String =
                """{"updated_at_ts":1700000100,"profiles":[{"id":"p-1","name":"$savedName","category":"known","variant_count":2,"seen_count":4,"created_at_ts":1700000000,"last_seen_ts":1700000090}],"recent":[]}"""

            override fun applyAction(req: JsonObject): Pair<Boolean, String> {
                if (req.str("action") == "rename") {
                    savedName = req.str("name").ifBlank { savedName }
                    return Pair(true, "Renamed to $savedName")
                }
                return Pair(false, "unsupported")
            }
        }

        DirectPeerServer.consentMode = "always"
        val port = DirectPeerServer.startForTest(
            port = 0,
            devices = mapOf("lap-deck" to secret),
            sslContext = sslContext,
            fingerprintHex = fpHex,
            bridge = bridge,
        )
        assertTrue("expected bound ephemeral port > 0", port > 0)

        val client = pinnedOkHttp(fpHex)
        val textMessages = LinkedBlockingQueue<JsonObject>()
        val binaryFrames = LinkedBlockingQueue<ByteArray>()
        val opened = CountDownLatch(1)

        val ws = client.newWebSocket(
            Request.Builder().url("wss://127.0.0.1:$port/stream").build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(buildAuthJson(secret).toString())
                    opened.countDown()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    textMessages.offer(Json.parseToJsonElement(text).jsonObject)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    binaryFrames.offer(bytes.toByteArray())
                }
            },
        )
        assertTrue(opened.await(5, TimeUnit.SECONDS))

        val msg1 = textMessages.poll(5, TimeUnit.SECONDS)
        assertNotNull("expected stream_started", msg1)
        assertEquals("stream_started", msg1!!.str("type"))
        assertTrue(msg1["direct"]!!.jsonPrimitive.boolean)

        val msg2 = textMessages.poll(5, TimeUnit.SECONDS)
        assertNotNull("expected face_directory", msg2)
        assertEquals("face_directory", msg2!!.str("type"))
        assertEquals(
            "Anuj",
            msg2["directory"]!!.jsonObject["profiles"]!!.jsonArray[0].jsonObject.str("name"),
        )

        // Push a binary camera frame directly from the phone pipeline
        val sampleFrame = CameraStreamFrames.buildFrame(
            jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22, 0xFF.toByte(), 0xD9.toByte()),
            width = 640,
            height = 480,
            fps = 9,
            facesJson = """[{"i":1,"b":[0.1,0.2,0.4,0.6],"n":"Anuj","c":"known"}]""",
        )
        assertTrue(DirectPeerServer.pushFrame(sampleFrame))
        val receivedBytes = binaryFrames.poll(5, TimeUnit.SECONDS)
        assertNotNull("expected binary camera frame", receivedBytes)
        assertArrayEquals(sampleFrame, receivedBytes)

        // Execute a live face management action directly over the phone WebSocket
        ws.send(
            buildJsonObject {
                put("cmd", "face_action")
                put("req_id", "fa-test-1")
                put("action", "rename")
                put("profile_id", "p-1")
                put("name", "Siya")
            }.toString(),
        )
        var sawAck = false
        repeat(3) {
            val next = textMessages.poll(5, TimeUnit.SECONDS) ?: return@repeat
            if (next.str("type") == "face_action_ack") {
                assertTrue(next["ok"]!!.jsonPrimitive.boolean)
                assertEquals("fa-test-1", next.str("req_id"))
                assertEquals(
                    "Siya",
                    next["directory"]!!.jsonObject["profiles"]!!.jsonArray[0].jsonObject.str("name"),
                )
                sawAck = true
            }
        }
        assertTrue("expected face_action_ack from phone server", sawAck)

        ws.send("""{"cmd":"stop"}""")
        client.dispatcher.executorService.shutdown()
    }
}
