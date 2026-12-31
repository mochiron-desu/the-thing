package com.thething.app.net

import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

/**
 * RAM-only frame tap shared with the existing CameraX ImageAnalysis pipeline.
 * Frames are only built while a stream session is active, and are never written
 * to disk, logs, the security outbox, or evidence storage.
 *
 * Wire format (big endian):
 *   [1B version=1][1B flags=0][2B header_len][4B seq][JSON header][JPEG bytes]
 */
object CameraStreamFrames {
    private val seq = AtomicLong(0)

    @Volatile
    var sessionId: String? = null

    @Volatile
    var sender: ((ByteArray) -> Unit)? = null

    fun emit(
        jpeg: ByteArray,
        width: Int,
        height: Int,
        fps: Int = 9,
        facesJson: String = "[]",
    ) {
        if (sessionId == null) return
        val send = sender ?: return
        runCatching { send(buildFrame(jpeg, width, height, fps, facesJson)) }
    }

    fun buildFrame(
        jpeg: ByteArray,
        width: Int,
        height: Int,
        fps: Int,
        facesJson: String = "[]",
    ): ByteArray {
        val ts = System.currentTimeMillis() / 1000.0
        val safeFaces = facesJson.ifBlank { "[]" }
        val header = "{\"w\":$width,\"h\":$height,\"ts\":$ts,\"fps\":$fps,\"faces\":$safeFaces}".toByteArray(Charsets.UTF_8)
        val out = ByteBuffer.allocate(8 + header.size + jpeg.size)
        out.put(1) // version
        out.put(0) // flags
        out.putShort(header.size.toShort())
        out.putInt(seq.incrementAndGet().toInt())
        out.put(header)
        out.put(jpeg)
        return out.array()
    }
}
