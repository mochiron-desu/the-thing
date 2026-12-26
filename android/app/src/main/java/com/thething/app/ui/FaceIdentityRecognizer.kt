package com.thething.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.sqrt

/** Holds recent unknown-face embeddings for explicit owner-approved variant feedback only. */
internal object PendingFaceVariants {
    private data class PendingFace(val embedding: FloatArray, val trackId: String?, val updatedAtMs: Long)

    private val frames = LinkedHashMap<String, PendingFace>()
    private val feedbackToVariant = HashMap<String, Int>()
    private val dismissedTracks = LinkedHashSet<String>()
    private val approvedTracks = LinkedHashSet<String>()

    @Synchronized
    fun put(frameId: String, embedding: FloatArray, trackId: String? = null) {
        trimExpired()
        frames[frameId] = PendingFace(embedding, trackId, System.currentTimeMillis())
        while (frames.size > MAX_PENDING_FRAMES) {
            val oldest = frames.keys.firstOrNull() ?: break
            frames.remove(oldest)
        }
        // A fresh face sample must be able to override a previous false-alert decision.
        if (trackId != null) dismissedTracks.remove(trackId)
    }

    @Synchronized
    fun get(frameId: String): FloatArray? {
        trimExpired()
        return frames[frameId]?.embedding
    }

    @Synchronized
    fun trackForFrame(frameId: String?): String? {
        if (frameId.isNullOrBlank()) return null
        return frames[frameId]?.trackId
    }

    /** Most recent stored frame id for a person track, if any. */
    @Synchronized
    fun frameForTrack(trackId: String?): String? {
        if (trackId.isNullOrBlank()) return null
        return frames.entries.lastOrNull { it.value.trackId == trackId }?.key
    }

    @Synchronized
    fun markDismissed(frameId: String?, trackId: String?): String? {
        val track = trackId?.takeIf { it.isNotBlank() } ?: trackForFrame(frameId)
        if (track != null) {
            addBounded(dismissedTracks, track)
            approvedTracks.remove(track)
        }
        return track
    }

    @Synchronized
    fun markApproved(frameId: String?, trackId: String?): String? {
        val track = trackId?.takeIf { it.isNotBlank() } ?: trackForFrame(frameId)
        if (track != null) {
            addBounded(approvedTracks, track)
            dismissedTracks.remove(track)
        }
        return track
    }

    @Synchronized
    fun isDismissed(trackId: String): Boolean = trackId in dismissedTracks

    @Synchronized
    fun isApproved(trackId: String): Boolean = trackId in approvedTracks

    private fun trimExpired() {
        val cutoff = System.currentTimeMillis() - PENDING_TTL_MS
        val expired = frames.filterValues { it.updatedAtMs < cutoff }.keys
        for (key in expired) frames.remove(key)
    }

    private fun addBounded(set: LinkedHashSet<String>, value: String) {
        set.add(value)
        while (set.size > 200) {
            val oldest = set.firstOrNull() ?: break
            set.remove(oldest)
        }
    }

    private const val MAX_PENDING_FRAMES = 60
    private const val PENDING_TTL_MS = 30 * 60 * 1000L

    @Synchronized
    fun linkFeedback(feedbackId: String, variantIndex: Int) {
        feedbackToVariant[feedbackId] = variantIndex
        while (feedbackToVariant.size > 20) {
            val oldest = feedbackToVariant.keys.firstOrNull() ?: break
            feedbackToVariant.remove(oldest)
        }
    }

    @Synchronized
    fun variantFor(feedbackId: String): Int? = feedbackToVariant[feedbackId]

    @Synchronized
    fun unlinkFeedback(feedbackId: String) {
        feedbackToVariant.remove(feedbackId)
    }
}

/** On-device face embedding and single-person verification. No camera images are persisted. */
internal class FaceIdentityRecognizer(context: Context) : AutoCloseable {
    private val appContext = context.applicationContext
    private val templateFile = File(appContext.noBackupFilesDir, TEMPLATE_FILE)
    private var interpreter: Interpreter? = null

    fun variantCount(): Int {
        if (!templateFile.isFile) return 0
        val length = templateFile.length()
        if (length <= 0L || length % VARIANT_BYTES != 0L) return 0
        return (length / VARIANT_BYTES).toInt()
    }

    fun isEnrolled(): Boolean = variantCount() > 0

    fun embed(face: Bitmap): FloatArray {
        val model = interpreter ?: loadInterpreter().also { interpreter = it }
        val scaled = Bitmap.createScaledBitmap(face, INPUT_SIZE, INPUT_SIZE, true)
        try {
            val input = ByteBuffer.allocateDirect(INPUT_SIZE * INPUT_SIZE * 3 * 4)
                .order(ByteOrder.nativeOrder())
            val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
            scaled.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
            for (pixel in pixels) {
                input.putFloat(((pixel shr 16 and 0xff) / 127.5f) - 1f)
                input.putFloat(((pixel shr 8 and 0xff) / 127.5f) - 1f)
                input.putFloat(((pixel and 0xff) / 127.5f) - 1f)
            }
            input.rewind()
            val output = Array(1) { FloatArray(EMBEDDING_SIZE) }
            model.run(input, output)
            return normalize(output[0])
        } finally {
            if (scaled !== face) scaled.recycle()
        }
    }

    fun enroll(samples: List<FloatArray>, append: Boolean = false) {
        require(samples.isNotEmpty())
        val average = FloatArray(EMBEDDING_SIZE)
        samples.forEach { sample ->
            require(sample.size == EMBEDDING_SIZE)
            for (i in average.indices) average[i] += sample[i] / samples.size
        }
        val normalized = normalize(average)
        val bytes = ByteBuffer.allocate(VARIANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (value in normalized) bytes.putFloat(value)
        if (append && isEnrolled()) {
            templateFile.appendBytes(bytes.array())
        } else {
            templateFile.writeBytes(bytes.array())
        }
    }

    fun clearEnrollment() {
        templateFile.delete()
    }

    /** Append a single new owner variant while preserving all existing variants. */
    fun appendVariant(embedding: FloatArray): Int {
        require(embedding.size == EMBEDDING_SIZE) { "invalid embedding" }
        val normalized = normalize(embedding)
        val bytes = ByteBuffer.allocate(VARIANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (value in normalized) bytes.putFloat(value)
        val existing = variantCount()
        if (existing > 0) templateFile.appendBytes(bytes.array()) else templateFile.writeBytes(bytes.array())
        return existing
    }

    /** Remove one variant by index; other variants (including the original) are preserved. */
    fun removeVariant(index: Int): Boolean {
        val count = variantCount()
        if (count <= 0 || index !in 0 until count) return false
        if (count == 1) {
            templateFile.delete()
            return true
        }
        val all = templateFile.readBytes()
        val output = ByteArrayOutputStream()
        for (i in 0 until count) {
            if (i == index) continue
            output.write(all, i * VARIANT_BYTES, VARIANT_BYTES)
        }
        templateFile.writeBytes(output.toByteArray())
        return true
    }

    /**
     * Owner-approved recognition feedback. Requires an explicit "approve" action
     * from an authenticated Telegram owner; never called automatically.
     */
    fun applyFeedback(
        feedbackId: String,
        frameId: String?,
        action: String,
        trackId: String? = null,
    ): Pair<Boolean, String> {
        return when (action) {
            "approve" -> {
                if (frameId.isNullOrBlank()) return Pair(false, "missing frame id")
                val embedding = PendingFaceVariants.get(frameId)
                    ?: return Pair(false, "frame embedding is no longer in memory; ask for a fresh snapshot")
                return try {
                    val index = appendVariant(embedding)
                    PendingFaceVariants.linkFeedback(feedbackId, index)
                    PendingFaceVariants.markApproved(frameId, trackId)
                    Pair(true, "added variant index $index; original template preserved; marked this person as you")
                } catch (error: Exception) {
                    Pair(false, error.message ?: "could not update face template")
                }
            }
            "remove" -> {
                val index = PendingFaceVariants.variantFor(feedbackId)
                    ?: return Pair(false, "no added variant recorded for this feedback id")
                return try {
                    val ok = removeVariant(index)
                    if (ok) PendingFaceVariants.unlinkFeedback(feedbackId)
                    Pair(ok, if (ok) "removed added variant" else "variant index out of range")
                } catch (error: Exception) {
                    Pair(false, error.message ?: "could not remove face variant")
                }
            }
            "dismiss", "false_alert", "not_me" -> {
                val track = PendingFaceVariants.markDismissed(frameId, trackId)
                if (frameId.isNullOrBlank() && track == null) {
                    Pair(false, "missing frame id or track id")
                } else {
                    Pair(true, "marked as false alert; no new alert for this person")
                }
            }
            else -> Pair(false, "unsupported feedback action: $action")
        }
    }

    fun similarity(embedding: FloatArray): Float? {
        val count = variantCount()
        if (count == 0 || embedding.size != EMBEDDING_SIZE) return null
        val bytes = ByteBuffer.wrap(templateFile.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        var best = Float.NEGATIVE_INFINITY
        for (v in 0 until count) {
            var dot = 0f
            for (value in embedding) dot += value * bytes.float
            if (dot > best) best = dot
        }
        return best
    }

    override fun close() {
        interpreter?.close()
        interpreter = null
    }

    private fun loadInterpreter(): Interpreter {
        val modelFile = File(appContext.noBackupFilesDir, MODEL_FILE)
        if (!modelFile.isFile || sha256(modelFile) != MODEL_SHA256) extractBundledModel(modelFile)
        return Interpreter(modelFile, Interpreter.Options().setNumThreads(2))
    }

    private fun extractBundledModel(destination: File) {
        val temporary = File(destination.parentFile, "$MODEL_FILE.tmp")
        appContext.assets.open(MODEL_FILE).use { input ->
            temporary.outputStream().use { output -> input.copyTo(output) }
        }
        check(sha256(temporary) == MODEL_SHA256) { "Bundled face recognition model checksum did not match" }
        check(temporary.renameTo(destination)) { "Could not install bundled face recognition model" }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun normalize(values: FloatArray): FloatArray {
        val norm = sqrt(values.sumOf { (it * it).toDouble() }).toFloat().coerceAtLeast(1e-12f)
        return FloatArray(values.size) { values[it] / norm }
    }

    companion object {
        const val EMBEDDING_SIZE = 256
        private const val VARIANT_BYTES = EMBEDDING_SIZE * 4
        private const val INPUT_SIZE = 128
        private const val TEMPLATE_FILE = "desk_face_template.bin"
        private const val MODEL_FILE = "intel0095_float32.tflite"
        private const val MODEL_SHA256 = "0dd1addf3b165e61b1f1a1a957eeeaf1b9ce0c33472d48faa52b92a4fc9a83a0"
    }
}

internal fun Bitmap.faceCrop(bounds: Rect): Bitmap? {
    val left = bounds.left.coerceIn(0, width - 1)
    val top = bounds.top.coerceIn(0, height - 1)
    val right = bounds.right.coerceIn(left + 1, width)
    val bottom = bounds.bottom.coerceIn(top + 1, height)
    val padX = ((right - left) * 0.12f).toInt()
    val padY = ((bottom - top) * 0.12f).toInt()
    val crop = Rect(
        (left - padX).coerceAtLeast(0),
        (top - padY).coerceAtLeast(0),
        (right + padX).coerceAtMost(width),
        (bottom + padY).coerceAtMost(height),
    )
    if (crop.width() < 32 || crop.height() < 32) return null
    return Bitmap.createBitmap(this, crop.left, crop.top, crop.width(), crop.height())
}

