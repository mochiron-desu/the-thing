package com.thething.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceLandmark
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.tensorflow.lite.Interpreter
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal object FaceCategory {
    const val OWNER = "owner"
    const val TRUSTED = "trusted"
    const val KNOWN = "known"
    const val WATCH = "watch"

    val ALL = listOf(OWNER, TRUSTED, KNOWN, WATCH)

    fun normalize(raw: String?): String? {
        return when (raw?.trim()?.lowercase()) {
            "owner", "me", "mine", "self" -> OWNER
            "trusted", "trust", "safe", "family", "partner", "mute" -> TRUSTED
            "known", "friend", "visitor", "guest", "person", "other" -> KNOWN
            "watch", "watchlist", "alert", "flag", "flagged" -> WATCH
            else -> null
        }
    }

    fun badge(category: String): String = when (category) {
        OWNER -> "👑"
        TRUSTED -> "💚"
        WATCH -> "🚨"
        else -> "👤"
    }

    fun label(category: String): String = when (category) {
        OWNER -> "Owner"
        TRUSTED -> "Trusted"
        WATCH -> "Watch"
        else -> "Known"
    }

    fun sortRank(category: String): Int = when (category) {
        OWNER -> 0
        WATCH -> 1
        TRUSTED -> 2
        else -> 3
    }
}

internal enum class FaceSortMode(val code: String, val label: String) {
    CATEGORY("cat", "Category"),
    RECENT("rec", "Recent"),
    FREQUENT("freq", "Most seen"),
    NAME("name", "Name");

    companion object {
        fun parse(raw: String?): FaceSortMode = when (raw?.trim()?.lowercase()) {
            "rec", "recent", "last", "time" -> RECENT
            "freq", "frequent", "hits", "most", "seen", "count" -> FREQUENT
            "name", "az", "alpha" -> NAME
            else -> CATEGORY
        }
    }
}

internal data class FacePoint(val x: Float, val y: Float)

internal data class OrderedFaceLandmarks(
    val leftEye: FacePoint,
    val rightEye: FacePoint,
    val noseTip: FacePoint? = null,
    val leftMouth: FacePoint? = null,
    val rightMouth: FacePoint? = null,
    val mouthCenter: FacePoint? = null,
) {
    val eyeDistance: Float get() = hypot(rightEye.x - leftEye.x, rightEye.y - leftEye.y)
}

internal data class AlignedFaceCrop(
    val bitmap: Bitmap,
    val aligned: Boolean,
    val quality: Float,
    val eyeDistance: Float,
    val headYaw: Float,
) {
    val canSaveAsTemplate: Boolean
        get() = aligned && eyeDistance >= MIN_TEMPLATE_EYE_DIST_PX && abs(headYaw) <= MAX_TEMPLATE_YAW_DEG

    companion object {
        const val MIN_TEMPLATE_EYE_DIST_PX = 14f
        const val MAX_TEMPLATE_YAW_DEG = 48f
    }
}

/**
 * Pure 2D landmark ordering and Umeyama similarity alignment matching the
 * 96x112 -> 128x128 template expected by Intel face-reidentification-retail-0095.
 */
internal object FaceAlignment {
    // ArcFace 112x112 reference coordinates (image-left eye, image-right eye,
    // nose tip, image-left mouth corner, image-right mouth corner).
    private val ARC_LEFT_EYE = FacePoint(38.2946f, 51.6963f)
    private val ARC_RIGHT_EYE = FacePoint(73.5318f, 51.5014f)
    private val ARC_NOSE = FacePoint(56.0252f, 71.7366f)
    private val ARC_LEFT_MOUTH = FacePoint(41.5493f, 92.3655f)
    private val ARC_RIGHT_MOUTH = FacePoint(70.7299f, 92.2041f)
    private val ARC_MOUTH_CENTER = FacePoint(
        (ARC_LEFT_MOUTH.x + ARC_RIGHT_MOUTH.x) * 0.5f,
        (ARC_LEFT_MOUTH.y + ARC_RIGHT_MOUTH.y) * 0.5f,
    )

    /**
     * Orders left/right eyes and mouth corners in image space (+X right, +Y down)
     * regardless of SDK subject-vs-observer convention, camera mirroring, or head roll.
     */
    fun orderLandmarks(
        eyeA: FacePoint,
        eyeB: FacePoint,
        nose: FacePoint? = null,
        mouthA: FacePoint? = null,
        mouthB: FacePoint? = null,
        mouthBottom: FacePoint? = null,
    ): OrderedFaceLandmarks {
        val mouthMid = when {
            mouthA != null && mouthB != null -> FacePoint((mouthA.x + mouthB.x) * 0.5f, (mouthA.y + mouthB.y) * 0.5f)
            mouthBottom != null -> mouthBottom
            mouthA != null -> mouthA
            mouthB != null -> mouthB
            else -> null
        }
        val lowerAnchor = mouthMid ?: nose
        val eyeMidX = (eyeA.x + eyeB.x) * 0.5f
        val eyeMidY = (eyeA.y + eyeB.y) * 0.5f
        val swapEyes = if (lowerAnchor != null) {
            val cross = (eyeB.x - eyeA.x) * (lowerAnchor.y - eyeMidY) -
                (eyeB.y - eyeA.y) * (lowerAnchor.x - eyeMidX)
            cross < 0f
        } else {
            eyeA.x > eyeB.x
        }
        val leftEye = if (swapEyes) eyeB else eyeA
        val rightEye = if (swapEyes) eyeA else eyeB

        var leftMouth: FacePoint? = null
        var rightMouth: FacePoint? = null
        if (mouthA != null && mouthB != null) {
            val eyeDx = rightEye.x - leftEye.x
            val eyeDy = rightEye.y - leftEye.y
            val dot = (mouthB.x - mouthA.x) * eyeDx + (mouthB.y - mouthA.y) * eyeDy
            if (dot >= 0f) {
                leftMouth = mouthA
                rightMouth = mouthB
            } else {
                leftMouth = mouthB
                rightMouth = mouthA
            }
        }
        return OrderedFaceLandmarks(
            leftEye = leftEye,
            rightEye = rightEye,
            noseTip = nose,
            leftMouth = leftMouth,
            rightMouth = rightMouth,
            mouthCenter = mouthMid,
        )
    }

    /**
     * Returns the 2x3 affine matrix [m00, m01, m02, m10, m11, m12] mapping source
     * pixels to an outputSize x outputSize aligned crop for intel0095.
     */
    fun computeEmbeddingTransform(
        landmarks: OrderedFaceLandmarks,
        outputSize: Int = FaceIdentityRecognizer.INPUT_SIZE,
    ): FloatArray {
        val src = ArrayList<FacePoint>(5)
        val dst = ArrayList<FacePoint>(5)
        src += landmarks.leftEye
        src += landmarks.rightEye
        dst += ARC_LEFT_EYE
        dst += ARC_RIGHT_EYE

        if (landmarks.noseTip != null && landmarks.leftMouth != null && landmarks.rightMouth != null) {
            src += landmarks.noseTip
            src += landmarks.leftMouth
            src += landmarks.rightMouth
            dst += ARC_NOSE
            dst += ARC_LEFT_MOUTH
            dst += ARC_RIGHT_MOUTH
        } else if (landmarks.noseTip != null && landmarks.mouthCenter != null) {
            src += landmarks.noseTip
            src += landmarks.mouthCenter
            dst += ARC_NOSE
            dst += ARC_MOUTH_CENTER
        } else if (landmarks.mouthCenter != null) {
            src += landmarks.mouthCenter
            dst += ARC_MOUTH_CENTER
        }

        val s = similarityTransformFit(src, dst)
        val r = outputSize.toFloat()
        val kx = r / 96f
        val ky = r / 112f
        val kt = -8f * r / 96f
        return floatArrayOf(
            kx * s[0],
            kx * s[1],
            kx * s[2] + kt,
            ky * s[3],
            ky * s[4],
            ky * s[5],
        )
    }

    /**
     * Exact closed-form 2D Umeyama least-squares similarity transform (no reflection),
     * returning [a, -b, tx, b, a, ty].
     */
    fun similarityTransformFit(src: List<FacePoint>, dst: List<FacePoint>): FloatArray {
        require(src.size == dst.size && src.size >= 2) { "similarityTransformFit requires >= 2 point pairs" }
        val n = src.size.toFloat()
        var meanSrcX = 0f
        var meanSrcY = 0f
        var meanDstX = 0f
        var meanDstY = 0f
        for (i in src.indices) {
            meanSrcX += src[i].x
            meanSrcY += src[i].y
            meanDstX += dst[i].x
            meanDstY += dst[i].y
        }
        meanSrcX /= n
        meanSrcY /= n
        meanDstX /= n
        meanDstY /= n

        var varSrc = 0.0
        var c1 = 0.0
        var c2 = 0.0
        for (i in src.indices) {
            val sx = (src[i].x - meanSrcX).toDouble()
            val sy = (src[i].y - meanSrcY).toDouble()
            val dx = (dst[i].x - meanDstX).toDouble()
            val dy = (dst[i].y - meanDstY).toDouble()
            varSrc += sx * sx + sy * sy
            c1 += sx * dx + sy * dy
            c2 += sx * dy - sy * dx
        }
        require(varSrc > 1e-6) { "degenerate landmark points" }
        val a = (c1 / varSrc).toFloat()
        val b = (c2 / varSrc).toFloat()
        val tx = meanDstX - (a * meanSrcX - b * meanSrcY)
        val ty = meanDstY - (b * meanSrcX + a * meanSrcY)
        return floatArrayOf(a, -b, tx, b, a, ty)
    }

    /**
     * Gently lifts severely underexposed aligned crops (lock-screen darkness) using
     * linear RGB exposure compensation while leaving normal-lit crops untouched.
     */
    fun liftDimRgbPixelsInPlace(pixels: IntArray) {
        var lumaSum = 0.0
        var count = 0
        for (pixel in pixels) {
            val r = pixel shr 16 and 0xff
            val g = pixel shr 8 and 0xff
            val b = pixel and 0xff
            if (r == 0 && g == 0 && b == 0) continue
            lumaSum += 0.299 * r + 0.587 * g + 0.114 * b
            count++
        }
        if (count < pixels.size / 4) return
        val meanLuma = (lumaSum / count).toFloat()
        if (meanLuma !in 4f..68f) return
        val gain = (82f / meanLuma).coerceIn(1.0f, 2.35f)
        if (gain <= 1.02f) return
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = p shr 16 and 0xff
            val g = p shr 8 and 0xff
            val b = p and 0xff
            if (r == 0 && g == 0 && b == 0) continue
            val nr = min(255, (r * gain).roundToInt())
            val ng = min(255, (g * gain).roundToInt())
            val nb = min(255, (b * gain).roundToInt())
            pixels[i] = (p and -0x1000000) or (nr shl 16) or (ng shl 8) or nb
        }
    }
}

internal fun Bitmap.alignFace(
    face: Face,
    outputSize: Int = FaceIdentityRecognizer.INPUT_SIZE,
): AlignedFaceCrop? {
    val eyeA = face.getLandmark(FaceLandmark.LEFT_EYE)?.position?.let { FacePoint(it.x, it.y) }
    val eyeB = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position?.let { FacePoint(it.x, it.y) }
    val yaw = face.headEulerAngleY
    if (eyeA != null && eyeB != null) {
        val nose = face.getLandmark(FaceLandmark.NOSE_BASE)?.position?.let { FacePoint(it.x, it.y) }
        val mouthL = face.getLandmark(FaceLandmark.MOUTH_LEFT)?.position?.let { FacePoint(it.x, it.y) }
        val mouthR = face.getLandmark(FaceLandmark.MOUTH_RIGHT)?.position?.let { FacePoint(it.x, it.y) }
        val mouthB = face.getLandmark(FaceLandmark.MOUTH_BOTTOM)?.position?.let { FacePoint(it.x, it.y) }
        val ordered = FaceAlignment.orderLandmarks(eyeA, eyeB, nose, mouthL, mouthR, mouthB)
        val eyeDist = ordered.eyeDistance
        if (eyeDist >= 12f) {
            val affine = runCatching { FaceAlignment.computeEmbeddingTransform(ordered, outputSize) }.getOrNull()
            if (affine != null) {
                val aligned = Bitmap.createBitmap(outputSize, outputSize, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(aligned)
                canvas.drawColor(Color.BLACK)
                val matrix = Matrix().apply {
                    setValues(floatArrayOf(affine[0], affine[1], affine[2], affine[3], affine[4], affine[5], 0f, 0f, 1f))
                }
                val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                canvas.drawBitmap(this, matrix, paint)
                val landmarkBonus = if (ordered.noseTip != null && ordered.mouthCenter != null) 1.15f else 0.9f
                val yawPenalty = 1f - (abs(yaw) / 90f).coerceIn(0f, 0.7f)
                val quality = eyeDist * yawPenalty * landmarkBonus
                return AlignedFaceCrop(
                    bitmap = aligned,
                    aligned = true,
                    quality = quality,
                    eyeDistance = eyeDist,
                    headYaw = yaw,
                )
            }
        }
    }
    val fallback = faceCropSquare(face.boundingBox, outputSize) ?: return null
    return AlignedFaceCrop(
        bitmap = fallback,
        aligned = false,
        quality = 0f,
        eyeDistance = 0f,
        headYaw = yaw,
    )
}

internal fun Bitmap.faceCropSquare(bounds: Rect, outputSize: Int = FaceIdentityRecognizer.INPUT_SIZE): Bitmap? {
    val cx = bounds.exactCenterX()
    val cy = bounds.exactCenterY()
    val side = (max(bounds.width(), bounds.height()) * 1.24f).toInt()
    if (side < 32) return null
    val half = side / 2
    val left = (cx.toInt() - half).coerceIn(0, width - 1)
    val top = (cy.toInt() - half).coerceIn(0, height - 1)
    val right = (cx.toInt() + half).coerceIn(left + 1, width)
    val bottom = (cy.toInt() + half).coerceIn(top + 1, height)
    if (right - left < 32 || bottom - top < 32) return null
    val cropped = Bitmap.createBitmap(this, left, top, right - left, bottom - top)
    return if (cropped.width == outputSize && cropped.height == outputSize) {
        cropped
    } else {
        Bitmap.createScaledBitmap(cropped, outputSize, outputSize, true).also {
            if (it !== cropped) cropped.recycle()
        }
    }
}

internal fun Bitmap.toFaceThumbnailJpeg(size: Int = 96, quality: Int = 78): ByteArray? {
    val scaled = if (width == size && height == size) this else Bitmap.createScaledBitmap(this, size, size, true)
    return try {
        val out = ByteArrayOutputStream()
        if (scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)) out.toByteArray() else null
    } finally {
        if (scaled !== this) scaled.recycle()
    }
}

@Serializable
internal data class StoredFaceProfile(
    val id: String,
    val name: String,
    val category: String,
    val variantsB64: List<String> = emptyList(),
    val thumbJpegB64: String? = null,
    val createdAtSec: Long = 0L,
    val lastSeenAtSec: Long = 0L,
    val seenCount: Int = 0,
)

@Serializable
internal data class StoredFaceRegistry(
    val version: Int = 2,
    val profiles: List<StoredFaceProfile> = emptyList(),
)

internal data class FaceProfileSummary(
    val id: String,
    val name: String,
    val category: String,
    val variantCount: Int,
    val hasThumbnail: Boolean,
    val createdAtSec: Long,
    val lastSeenAtSec: Long,
    val seenCount: Int,
) {
    val isOwner: Boolean get() = category == FaceCategory.OWNER || id == FaceProfileStore.OWNER_ID
}

internal data class FaceMatch(
    val profileId: String,
    val name: String,
    val category: String,
    val similarity: Float,
) {
    val isOwner: Boolean get() = category == FaceCategory.OWNER || profileId == FaceProfileStore.OWNER_ID
    val isTrustedOrOwner: Boolean get() = isOwner || category == FaceCategory.TRUSTED
    val isWatch: Boolean get() = category == FaceCategory.WATCH
}

internal data class IdentificationResult(
    val match: FaceMatch?,
    val bestSimilarity: Float,
    val bestProfileName: String?,
    val bestProfileCategory: String?,
)

/**
 * Thread-safe on-device multi-person face registry backed by a single JSON file in
 * noBackupFilesDir, with in-memory caching so per-frame matching performs zero disk I/O.
 */
internal class FaceProfileStore(
    private val file: File,
    private val legacyV1File: File? = File(file.parentFile, LEGACY_V1_FILE),
) {
    private data class RuntimeProfile(
        val id: String,
        var name: String,
        var category: String,
        val variants: MutableList<FloatArray>,
        var thumbJpegB64: String?,
        val createdAtSec: Long,
        var lastSeenAtSec: Long,
        var seenCount: Int,
    ) {
        fun toSummary() = FaceProfileSummary(
            id = id,
            name = name,
            category = category,
            variantCount = variants.size,
            hasThumbnail = !thumbJpegB64.isNullOrBlank(),
            createdAtSec = createdAtSec,
            lastSeenAtSec = lastSeenAtSec,
            seenCount = seenCount,
        )

        fun toStored() = StoredFaceProfile(
            id = id,
            name = name,
            category = category,
            variantsB64 = variants.map(::encodeEmbedding),
            thumbJpegB64 = thumbJpegB64,
            createdAtSec = createdAtSec,
            lastSeenAtSec = lastSeenAtSec,
            seenCount = seenCount,
        )
    }

    private val json = Json { ignoreUnknownKeys = true }
    private var cachedMtime: Long = -1L
    private var cachedLen: Long = -1L
    private var cachedProfiles: MutableList<RuntimeProfile> = mutableListOf()
    private val lastSightingPersistSec = HashMap<String, Long>()

    @Synchronized
    fun ownerVariantCount(): Int = loadProfiles().firstOrNull { it.id == OWNER_ID }?.variants?.size ?: 0

    @Synchronized
    fun totalProfileCount(): Int = loadProfiles().count { it.variants.isNotEmpty() }

    @Synchronized
    fun nonOwnerCount(): Int = loadProfiles().count { it.id != OWNER_ID && it.variants.isNotEmpty() }

    @Synchronized
    fun hasAnyProfiles(): Boolean = loadProfiles().any { it.variants.isNotEmpty() }

    @Synchronized
    fun isOwnerEnrolled(): Boolean = ownerVariantCount() > 0

    @Synchronized
    fun listProfiles(
        sort: FaceSortMode = FaceSortMode.CATEGORY,
        categoryFilter: String? = null,
    ): List<FaceProfileSummary> {
        val normFilter = FaceCategory.normalize(categoryFilter)
        val filtered = loadProfiles()
            .filter { it.variants.isNotEmpty() }
            .filter { normFilter == null || it.category == normFilter }
            .map { it.toSummary() }
        return when (sort) {
            FaceSortMode.CATEGORY -> filtered.sortedWith(
                compareBy<FaceProfileSummary> { FaceCategory.sortRank(it.category) }
                    .thenByDescending { it.lastSeenAtSec }
                    .thenBy { it.name.lowercase() },
            )
            FaceSortMode.RECENT -> filtered.sortedWith(
                compareByDescending<FaceProfileSummary> { it.lastSeenAtSec }
                    .thenByDescending { it.seenCount }
                    .thenBy { FaceCategory.sortRank(it.category) },
            )
            FaceSortMode.FREQUENT -> filtered.sortedWith(
                compareByDescending<FaceProfileSummary> { it.seenCount }
                    .thenByDescending { it.lastSeenAtSec }
                    .thenBy { FaceCategory.sortRank(it.category) },
            )
            FaceSortMode.NAME -> filtered.sortedWith(
                compareBy<FaceProfileSummary> { it.name.lowercase() }
                    .thenBy { FaceCategory.sortRank(it.category) },
            )
        }
    }

    @Synchronized
    fun getProfile(idOrName: String?): FaceProfileSummary? =
        findRuntimeProfile(loadProfiles(), idOrName)?.toSummary()

    @Synchronized
    fun getThumbnailBytes(idOrName: String?): ByteArray? {
        val b64 = findRuntimeProfile(loadProfiles(), idOrName)?.thumbJpegB64 ?: return null
        return runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
    }

    @Synchronized
    fun getThumbnailBase64(idOrName: String?): String? =
        findRuntimeProfile(loadProfiles(), idOrName)?.thumbJpegB64

    @Synchronized
    fun enrollSamples(
        samples: List<FloatArray>,
        category: String = FaceCategory.OWNER,
        name: String? = null,
        append: Boolean = true,
        thumbJpeg: ByteArray? = null,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): FaceProfileSummary {
        require(samples.isNotEmpty()) { "no face samples provided" }
        val averaged = averageEmbeddings(samples)
        val normCategory = FaceCategory.normalize(category) ?: FaceCategory.OWNER
        val profiles = loadProfiles()
        val thumbB64 = thumbJpeg?.takeIf { it.isNotEmpty() }?.let { Base64.getEncoder().encodeToString(it) }

        val target = if (normCategory == FaceCategory.OWNER) {
            val existing = profiles.firstOrNull { it.id == OWNER_ID }
            if (existing != null) {
                if (!append) existing.variants.clear()
                if (!name.isNullOrBlank()) existing.name = sanitizeName(name)
                existing.category = FaceCategory.OWNER
                if (thumbB64 != null) existing.thumbJpegB64 = thumbB64
                existing
            } else {
                RuntimeProfile(
                    id = OWNER_ID,
                    name = sanitizeName(name).ifBlank { "Owner" },
                    category = FaceCategory.OWNER,
                    variants = mutableListOf(),
                    thumbJpegB64 = thumbB64,
                    createdAtSec = nowSec,
                    lastSeenAtSec = nowSec,
                    seenCount = 0,
                ).also { profiles.add(0, it) }
            }
        } else {
            val cleanName = sanitizeName(name)
            val existing = if (cleanName.isNotBlank()) {
                profiles.firstOrNull { it.id != OWNER_ID && it.name.equals(cleanName, ignoreCase = true) }
            } else null
            if (existing != null) {
                if (!append) existing.variants.clear()
                existing.category = normCategory
                if (thumbB64 != null) existing.thumbJpegB64 = thumbB64
                existing
            } else {
                val autoName = cleanName.ifBlank { nextAutoName(profiles, normCategory) }
                RuntimeProfile(
                    id = newProfileId(profiles),
                    name = autoName,
                    category = normCategory,
                    variants = mutableListOf(),
                    thumbJpegB64 = thumbB64,
                    createdAtSec = nowSec,
                    lastSeenAtSec = nowSec,
                    seenCount = 0,
                ).also { profiles += it }
            }
        }
        appendDeduplicatedVariant(target.variants, averaged)
        persist(profiles)
        return target.toSummary()
    }

    /**
     * Appends a single face embedding to an existing profile (by targetProfileId or matching name)
     * or creates a new profile in the given category. Returns (summary, addedVariantIndexOrMinus1).
     */
    @Synchronized
    fun addOrAssignVariant(
        embedding: FloatArray,
        category: String = FaceCategory.OWNER,
        name: String? = null,
        targetProfileId: String? = null,
        thumbJpeg: ByteArray? = null,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): Pair<FaceProfileSummary, Int> {
        require(embedding.size == FaceIdentityRecognizer.EMBEDDING_SIZE) { "invalid embedding size" }
        val normalized = normalizeVector(embedding)
        val profiles = loadProfiles()
        val thumbB64 = thumbJpeg?.takeIf { it.isNotEmpty() }?.let { Base64.getEncoder().encodeToString(it) }
        val explicitTarget = targetProfileId?.takeIf { it.isNotBlank() }?.let { findRuntimeProfile(profiles, it) }
        val normCategory = FaceCategory.normalize(category) ?: explicitTarget?.category ?: FaceCategory.KNOWN
        val cleanName = sanitizeName(name)

        val profile = when {
            explicitTarget != null -> {
                if (cleanName.isNotBlank() && explicitTarget.id != OWNER_ID) explicitTarget.name = cleanName
                if (category.isNotBlank() && explicitTarget.id != OWNER_ID && normCategory != FaceCategory.OWNER) {
                    explicitTarget.category = normCategory
                }
                if (thumbB64 != null) explicitTarget.thumbJpegB64 = thumbB64
                explicitTarget
            }
            normCategory == FaceCategory.OWNER -> {
                profiles.firstOrNull { it.id == OWNER_ID }?.also {
                    if (thumbB64 != null) it.thumbJpegB64 = thumbB64
                } ?: RuntimeProfile(
                    id = OWNER_ID,
                    name = cleanName.ifBlank { "Owner" },
                    category = FaceCategory.OWNER,
                    variants = mutableListOf(),
                    thumbJpegB64 = thumbB64,
                    createdAtSec = nowSec,
                    lastSeenAtSec = nowSec,
                    seenCount = 1,
                ).also { profiles.add(0, it) }
            }
            cleanName.isNotBlank() -> {
                profiles.firstOrNull { it.id != OWNER_ID && it.name.equals(cleanName, ignoreCase = true) }?.also {
                    it.category = normCategory
                    if (thumbB64 != null) it.thumbJpegB64 = thumbB64
                } ?: RuntimeProfile(
                    id = newProfileId(profiles),
                    name = cleanName,
                    category = normCategory,
                    variants = mutableListOf(),
                    thumbJpegB64 = thumbB64,
                    createdAtSec = nowSec,
                    lastSeenAtSec = nowSec,
                    seenCount = 1,
                ).also { profiles += it }
            }
            else -> {
                RuntimeProfile(
                    id = newProfileId(profiles),
                    name = nextAutoName(profiles, normCategory),
                    category = normCategory,
                    variants = mutableListOf(),
                    thumbJpegB64 = thumbB64,
                    createdAtSec = nowSec,
                    lastSeenAtSec = nowSec,
                    seenCount = 1,
                ).also { profiles += it }
            }
        }
        profile.lastSeenAtSec = max(profile.lastSeenAtSec, nowSec)
        val addedIdx = appendDeduplicatedVariant(profile.variants, normalized)
        persist(profiles)
        return Pair(profile.toSummary(), addedIdx)
    }

    @Synchronized
    fun removeVariant(profileId: String, index: Int): Boolean {
        val profiles = loadProfiles()
        val profile = findRuntimeProfile(profiles, profileId) ?: return false
        if (index !in profile.variants.indices) return false
        profile.variants.removeAt(index)
        if (profile.variants.isEmpty() && profile.id != OWNER_ID) {
            profiles.remove(profile)
        } else if (profile.variants.isEmpty()) {
            profiles.remove(profile)
        }
        persist(profiles)
        return true
    }

    @Synchronized
    fun trimToLatestVariant(idOrName: String): FaceProfileSummary? {
        val profiles = loadProfiles()
        val profile = findRuntimeProfile(profiles, idOrName) ?: return null
        if (profile.variants.size > 1) {
            val latest = profile.variants.last()
            profile.variants.clear()
            profile.variants += latest
            persist(profiles)
        }
        return profile.toSummary()
    }

    @Synchronized
    fun rename(idOrName: String, newName: String): FaceProfileSummary? {
        val clean = sanitizeName(newName)
        if (clean.isBlank()) return null
        val profiles = loadProfiles()
        val profile = findRuntimeProfile(profiles, idOrName) ?: return null
        profile.name = clean
        persist(profiles)
        return profile.toSummary()
    }

    @Synchronized
    fun reclassify(idOrName: String, newCategoryRaw: String): FaceProfileSummary? {
        val newCategory = FaceCategory.normalize(newCategoryRaw) ?: return null
        val profiles = loadProfiles()
        val profile = findRuntimeProfile(profiles, idOrName) ?: return null
        if (newCategory == FaceCategory.OWNER && profile.id != OWNER_ID) {
            return mergeInternal(profiles, profile, ensureOwnerProfile(profiles))
        }
        if (profile.id == OWNER_ID && newCategory != FaceCategory.OWNER) {
            return null
        }
        profile.category = newCategory
        persist(profiles)
        return profile.toSummary()
    }

    @Synchronized
    fun merge(fromIdOrName: String, intoIdOrName: String): FaceProfileSummary? {
        val profiles = loadProfiles()
        val from = findRuntimeProfile(profiles, fromIdOrName) ?: return null
        val into = if (FaceCategory.normalize(intoIdOrName) == FaceCategory.OWNER) {
            ensureOwnerProfile(profiles)
        } else {
            findRuntimeProfile(profiles, intoIdOrName) ?: return null
        }
        if (from.id == into.id) return into.toSummary()
        return mergeInternal(profiles, from, into)
    }

    private fun mergeInternal(
        profiles: MutableList<RuntimeProfile>,
        from: RuntimeProfile,
        into: RuntimeProfile,
    ): FaceProfileSummary {
        for (variant in from.variants) {
            appendDeduplicatedVariant(into.variants, variant)
        }
        if (into.thumbJpegB64 == null && from.thumbJpegB64 != null) {
            into.thumbJpegB64 = from.thumbJpegB64
        }
        into.seenCount += from.seenCount
        into.lastSeenAtSec = max(into.lastSeenAtSec, from.lastSeenAtSec)
        profiles.remove(from)
        persist(profiles)
        return into.toSummary()
    }

    private fun ensureOwnerProfile(profiles: MutableList<RuntimeProfile>): RuntimeProfile {
        return profiles.firstOrNull { it.id == OWNER_ID } ?: RuntimeProfile(
            id = OWNER_ID,
            name = "Owner",
            category = FaceCategory.OWNER,
            variants = mutableListOf(),
            thumbJpegB64 = null,
            createdAtSec = System.currentTimeMillis() / 1000L,
            lastSeenAtSec = System.currentTimeMillis() / 1000L,
            seenCount = 0,
        ).also { profiles.add(0, it) }
    }

    @Synchronized
    fun deleteProfile(idOrName: String): FaceProfileSummary? {
        val profiles = loadProfiles()
        val profile = findRuntimeProfile(profiles, idOrName) ?: return null
        val summary = profile.toSummary()
        profiles.remove(profile)
        persist(profiles)
        return summary
    }

    @Synchronized
    fun clearOwner(): Boolean {
        val profiles = loadProfiles()
        val removed = profiles.removeAll { it.id == OWNER_ID }
        if (removed) persist(profiles)
        return removed
    }

    @Synchronized
    fun clearAll() {
        cachedProfiles.clear()
        if (file.exists()) file.delete()
        cachedMtime = -1L
        cachedLen = -1L
    }

    @Synchronized
    fun recordSighting(profileId: String, nowSec: Long = System.currentTimeMillis() / 1000L) {
        val profiles = loadProfiles()
        val profile = profiles.firstOrNull { it.id == profileId } ?: return
        val prevPersist = lastSightingPersistSec[profileId] ?: 0L
        if (nowSec - profile.lastSeenAtSec >= 15L) {
            profile.seenCount += 1
        } else if (profile.seenCount == 0) {
            profile.seenCount = 1
        }
        profile.lastSeenAtSec = nowSec
        if (nowSec - prevPersist >= SIGHTING_PERSIST_INTERVAL_SEC) {
            lastSightingPersistSec[profileId] = nowSec
            persist(profiles)
        }
    }

    @Synchronized
    fun identify(
        embedding: FloatArray,
        smoothedEmbedding: FloatArray? = null,
        matchThreshold: Float = FaceIdentityRecognizer.MATCH_THRESHOLD,
    ): IdentificationResult {
        if (embedding.size != FaceIdentityRecognizer.EMBEDDING_SIZE) {
            return IdentificationResult(null, -1f, null, null)
        }
        val profiles = loadProfiles()
        if (profiles.isEmpty()) return IdentificationResult(null, -1f, null, null)

        var bestProfile: RuntimeProfile? = null
        var bestSim = Float.NEGATIVE_INFINITY
        for (profile in profiles) {
            for (variant in profile.variants) {
                val rawSim = dotProduct(embedding, variant)
                val smoothSim = if (smoothedEmbedding != null && smoothedEmbedding.size == variant.size) {
                    dotProduct(smoothedEmbedding, variant)
                } else {
                    Float.NEGATIVE_INFINITY
                }
                val sim = max(rawSim, smoothSim)
                if (sim > bestSim) {
                    bestSim = sim
                    bestProfile = profile
                }
            }
        }
        if (bestProfile == null) return IdentificationResult(null, -1f, null, null)
        val matched = if (bestSim >= matchThreshold) {
            FaceMatch(
                profileId = bestProfile.id,
                name = bestProfile.name,
                category = bestProfile.category,
                similarity = bestSim,
            )
        } else null
        return IdentificationResult(
            match = matched,
            bestSimilarity = bestSim,
            bestProfileName = bestProfile.name,
            bestProfileCategory = bestProfile.category,
        )
    }

    @Synchronized
    fun ownerSimilarity(embedding: FloatArray): Float? {
        if (embedding.size != FaceIdentityRecognizer.EMBEDDING_SIZE) return null
        val owner = loadProfiles().firstOrNull { it.id == OWNER_ID } ?: return null
        if (owner.variants.isEmpty()) return null
        var best = Float.NEGATIVE_INFINITY
        for (variant in owner.variants) {
            val s = dotProduct(embedding, variant)
            if (s > best) best = s
        }
        return best
    }

    private fun findRuntimeProfile(profiles: List<RuntimeProfile>, queryRaw: String?): RuntimeProfile? {
        val q = queryRaw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (FaceCategory.normalize(q) == FaceCategory.OWNER) {
            return profiles.firstOrNull { it.id == OWNER_ID }
        }
        profiles.firstOrNull { it.id.equals(q, ignoreCase = true) }?.let { return it }
        profiles.firstOrNull { it.name.equals(q, ignoreCase = true) }?.let { return it }
        val prefixMatches = profiles.filter {
            it.id.startsWith(q, ignoreCase = true) || it.name.startsWith(q, ignoreCase = true)
        }
        if (prefixMatches.size == 1) return prefixMatches[0]
        val containsMatches = profiles.filter { it.name.contains(q, ignoreCase = true) }
        return if (containsMatches.size == 1) containsMatches[0] else null
    }

    private fun appendDeduplicatedVariant(variants: MutableList<FloatArray>, candidate: FloatArray): Int {
        for (existing in variants) {
            if (dotProduct(existing, candidate) >= DUPLICATE_VARIANT_SIMILARITY) {
                return -1
            }
        }
        if (variants.size >= MAX_VARIANTS_PER_PROFILE) {
            // Preserve variant[0] (initial clean anchor) and evict oldest incremental variant[1].
            variants.removeAt(if (variants.size > 1) 1 else 0)
        }
        variants += candidate
        return variants.lastIndex
    }

    private fun newProfileId(profiles: List<RuntimeProfile>): String {
        val existingIds = profiles.map { it.id }.toHashSet()
        while (true) {
            val candidate = "p-" + UUID.randomUUID().toString().replace("-", "").take(6)
            if (candidate !in existingIds) return candidate
        }
    }

    private fun nextAutoName(profiles: List<RuntimeProfile>, category: String): String {
        val prefix = FaceCategory.label(category)
        val used = profiles.map { it.name.lowercase() }.toHashSet()
        var n = 1
        while ("$prefix #$n".lowercase() in used) n++
        return "$prefix #$n"
    }

    private fun sanitizeName(raw: String?): String =
        raw.orEmpty().replace(Regex("[\\r\\n\\t|]+"), " ").trim().take(32)

    private fun loadProfiles(): MutableList<RuntimeProfile> {
        retireLegacyV1IfNeeded()
        if (!file.isFile) {
            cachedProfiles = mutableListOf()
            cachedMtime = -1L
            cachedLen = -1L
            return cachedProfiles
        }
        val mtime = file.lastModified()
        val len = file.length()
        if (mtime == cachedMtime && len == cachedLen) {
            return cachedProfiles
        }
        val parsed = runCatching {
            json.decodeFromString<StoredFaceRegistry>(file.readText(Charsets.UTF_8))
        }.getOrNull()
        val loaded = mutableListOf<RuntimeProfile>()
        parsed?.profiles?.forEach { stored ->
            val decoded = stored.variantsB64.mapNotNull(::decodeEmbedding)
            if (decoded.isNotEmpty()) {
                val cat = if (stored.id == OWNER_ID) {
                    FaceCategory.OWNER
                } else {
                    FaceCategory.normalize(stored.category) ?: FaceCategory.KNOWN
                }
                loaded += RuntimeProfile(
                    id = stored.id,
                    name = stored.name.ifBlank { FaceCategory.label(cat) },
                    category = cat,
                    variants = decoded.toMutableList(),
                    thumbJpegB64 = stored.thumbJpegB64,
                    createdAtSec = stored.createdAtSec,
                    lastSeenAtSec = stored.lastSeenAtSec,
                    seenCount = stored.seenCount,
                )
            }
        }
        cachedProfiles = loaded
        cachedMtime = mtime
        cachedLen = len
        return cachedProfiles
    }

    private fun retireLegacyV1IfNeeded() {
        val legacy = legacyV1File ?: return
        if (!file.exists() && legacy.isFile) {
            val backup = File(legacy.parentFile, "$LEGACY_V1_FILE.v1.bak")
            runCatching {
                if (backup.exists()) backup.delete()
                legacy.renameTo(backup)
            }
        }
    }

    private fun persist(profiles: List<RuntimeProfile>) {
        file.parentFile?.mkdirs()
        val payload = json.encodeToString(StoredFaceRegistry(version = 2, profiles = profiles.map { it.toStored() }))
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(payload, Charsets.UTF_8)
        if (file.exists() && !tmp.renameTo(file)) {
            file.writeText(payload, Charsets.UTF_8)
            tmp.delete()
        } else if (!file.exists()) {
            tmp.renameTo(file)
        }
        cachedProfiles = profiles.toMutableList()
        cachedMtime = file.lastModified()
        cachedLen = file.length()
    }

    companion object {
        const val OWNER_ID = "owner"
        const val STORE_FILE = "face_profiles_v2.json"
        const val LEGACY_V1_FILE = "desk_face_template.bin"
        const val MAX_VARIANTS_PER_PROFILE = 12
        const val DUPLICATE_VARIANT_SIMILARITY = 0.94f
        private const val SIGHTING_PERSIST_INTERVAL_SEC = 45L

        fun averageEmbeddings(samples: List<FloatArray>): FloatArray {
            require(samples.isNotEmpty())
            val size = samples[0].size
            val sum = FloatArray(size)
            for (sample in samples) {
                require(sample.size == size)
                for (i in 0 until size) sum[i] += sample[i]
            }
            return normalizeVector(sum)
        }

        fun normalizeVector(values: FloatArray): FloatArray {
            var sumSq = 0.0
            for (v in values) sumSq += v.toDouble() * v.toDouble()
            val norm = sqrt(sumSq).toFloat().coerceAtLeast(1e-12f)
            return FloatArray(values.size) { values[it] / norm }
        }

        fun dotProduct(a: FloatArray, b: FloatArray): Float {
            var dot = 0f
            for (i in a.indices) dot += a[i] * b[i]
            return dot
        }

        internal fun encodeEmbedding(values: FloatArray): String {
            val buf = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (v in values) buf.putFloat(v)
            return Base64.getEncoder().encodeToString(buf.array())
        }

        internal fun decodeEmbedding(b64: String): FloatArray? {
            return runCatching {
                val raw = Base64.getDecoder().decode(b64)
                if (raw.size != FaceIdentityRecognizer.EMBEDDING_SIZE * 4) return null
                val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                FloatArray(FaceIdentityRecognizer.EMBEDDING_SIZE) { buf.float }
            }.getOrNull()
        }
    }
}

/** Holds recent aligned face embeddings + thumbnails for owner/Telegram classification feedback. */
internal object PendingFaceVariants {
    internal data class PendingSample(
        val frameId: String,
        val embedding: FloatArray,
        val quality: Float,
        val canSaveTemplate: Boolean,
        val thumbJpeg: ByteArray?,
        val trackId: String?,
        val matchedProfileId: String?,
        val updatedAtMs: Long,
    )

    private val frames = LinkedHashMap<String, PendingSample>()
    private val bestByTrack = LinkedHashMap<String, PendingSample>()
    private val feedbackToVariant = LinkedHashMap<String, Pair<String, Int>>()
    private val dismissedTracks = LinkedHashSet<String>()
    private val approvedTracks = LinkedHashSet<String>()
    @Volatile var lastSavedProfileId: String? = null

    @Synchronized
    fun put(
        frameId: String,
        embedding: FloatArray,
        trackId: String? = null,
        quality: Float = 1f,
        canSaveTemplate: Boolean = true,
        thumbJpeg: ByteArray? = null,
        matchedProfileId: String? = null,
    ) {
        trimExpired()
        val now = System.currentTimeMillis()
        val sample = PendingSample(
            frameId = frameId,
            embedding = embedding,
            quality = quality,
            canSaveTemplate = canSaveTemplate,
            thumbJpeg = thumbJpeg,
            trackId = trackId,
            matchedProfileId = matchedProfileId,
            updatedAtMs = now,
        )
        frames[frameId] = sample
        while (frames.size > MAX_PENDING_FRAMES) {
            val oldest = frames.keys.firstOrNull() ?: break
            frames.remove(oldest)
        }
        if (!trackId.isNullOrBlank()) {
            val prev = bestByTrack[trackId]
            if (prev == null || (canSaveTemplate && (!prev.canSaveTemplate || quality >= prev.quality * 0.92f))) {
                bestByTrack[trackId] = sample
                while (bestByTrack.size > MAX_PENDING_FRAMES) {
                    val oldest = bestByTrack.keys.firstOrNull() ?: break
                    bestByTrack.remove(oldest)
                }
            }
            dismissedTracks.remove(trackId)
        }
    }

    @Synchronized
    fun resolveSample(frameId: String?, trackId: String?): PendingSample? {
        trimExpired()
        val direct = frameId?.takeIf { it.isNotBlank() }?.let { frames[it] }
        val resolvedTrack = trackId?.takeIf { it.isNotBlank() } ?: direct?.trackId
        val bestTrack = resolvedTrack?.let { bestByTrack[it] }
        return when {
            bestTrack != null && bestTrack.canSaveTemplate && (direct == null || !direct.canSaveTemplate || bestTrack.quality > direct.quality) -> bestTrack
            direct != null -> direct
            bestTrack != null -> bestTrack
            !resolvedTrack.isNullOrBlank() -> frames.values.lastOrNull { it.trackId == resolvedTrack }
            else -> null
        }
    }

    @Synchronized
    fun get(frameId: String): FloatArray? = resolveSample(frameId, null)?.embedding

    @Synchronized
    fun canSaveTemplate(frameId: String?, trackId: String?): Boolean =
        resolveSample(frameId, trackId)?.canSaveTemplate == true

    @Synchronized
    fun trackForFrame(frameId: String?): String? {
        if (frameId.isNullOrBlank()) return null
        return frames[frameId]?.trackId
    }

    @Synchronized
    fun frameForTrack(trackId: String?): String? {
        if (trackId.isNullOrBlank()) return null
        return bestByTrack[trackId]?.frameId ?: frames.entries.lastOrNull { it.value.trackId == trackId }?.key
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

    @Synchronized
    fun linkFeedback(feedbackId: String, profileId: String, variantIndex: Int) {
        if (variantIndex < 0) return
        feedbackToVariant[feedbackId] = Pair(profileId, variantIndex)
        while (feedbackToVariant.size > 30) {
            val oldest = feedbackToVariant.keys.firstOrNull() ?: break
            feedbackToVariant.remove(oldest)
        }
    }

    @Synchronized
    fun variantFor(feedbackId: String): Pair<String, Int>? = feedbackToVariant[feedbackId]

    @Synchronized
    fun unlinkFeedback(feedbackId: String) {
        feedbackToVariant.remove(feedbackId)
    }

    private fun trimExpired() {
        val cutoff = System.currentTimeMillis() - PENDING_TTL_MS
        frames.entries.removeIf { it.value.updatedAtMs < cutoff }
        bestByTrack.entries.removeIf { it.value.updatedAtMs < cutoff }
    }

    private fun addBounded(set: LinkedHashSet<String>, value: String) {
        set.add(value)
        while (set.size > 200) {
            val oldest = set.firstOrNull() ?: break
            set.remove(oldest)
        }
    }

    private const val MAX_PENDING_FRAMES = 80
    private const val PENDING_TTL_MS = 45 * 60 * 1000L
}

@Serializable
internal data class RecentSightingDto(
    val track_id: String,
    val frame_id: String? = null,
    val profile_id: String? = null,
    val name: String? = null,
    val category: String? = null,
    val similarity: Float = -1f,
    val first_seen_ts: Long,
    val last_seen_ts: Long,
    val duration_sec: Long = 0L,
    val can_classify: Boolean = false,
    val thumb_b64: String? = null,
)

@Serializable
internal data class FaceDirectoryProfileDto(
    val id: String,
    val name: String,
    val category: String,
    val variant_count: Int,
    val seen_count: Int,
    val created_at_ts: Long,
    val last_seen_ts: Long,
    val thumb_b64: String? = null,
)

@Serializable
internal data class FaceDirectoryDto(
    val updated_at_ts: Long,
    val profiles: List<FaceDirectoryProfileDto>,
    val recent: List<RecentSightingDto>,
)

/**
 * RAM-only ring buffer of recent face sightings (timings, duration, thumbnail, and
 * classification state) surfaced in LapDeck's Live section and the phone setup dialog.
 */
internal object RecentFaceSightings {
    private data class Entry(
        val trackId: String,
        var frameId: String?,
        var profileId: String?,
        var name: String?,
        var category: String?,
        var similarity: Float,
        val firstSeenSec: Long,
        var lastSeenSec: Long,
        var thumbQuality: Float,
        var thumbB64: String?,
    )

    private val entries = LinkedHashMap<String, Entry>()
    private var versionCounter = 0L
    private val listeners = java.util.concurrent.CopyOnWriteArraySet<() -> Unit>()
    @Volatile var onChanged: (() -> Unit)? = null

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyChanged() {
        onChanged?.invoke()
        for (l in listeners) {
            runCatching { l.invoke() }
        }
    }

    @Synchronized
    fun version(): Long = versionCounter

    @Synchronized
    fun observe(
        trackId: String,
        frameId: String? = null,
        profileId: String? = null,
        name: String? = null,
        category: String? = null,
        similarity: Float = -1f,
        thumbJpeg: ByteArray? = null,
        quality: Float = 0f,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): Boolean {
        if (trackId.isBlank()) return false
        val existing = entries[trackId]
        val thumbB64 = thumbJpeg?.takeIf { it.isNotEmpty() }?.let { Base64.getEncoder().encodeToString(it) }
        var significantChange = false
        if (existing != null) {
            if (!frameId.isNullOrBlank()) existing.frameId = frameId
            if (!profileId.isNullOrBlank() && existing.profileId != profileId) {
                existing.profileId = profileId
                significantChange = true
            }
            if (!name.isNullOrBlank() && existing.name != name) {
                existing.name = name
                significantChange = true
            }
            if (!category.isNullOrBlank() && existing.category != category) {
                existing.category = category
                significantChange = true
            }
            if (similarity > existing.similarity) existing.similarity = similarity
            if (thumbB64 != null && (existing.thumbB64 == null || quality >= existing.thumbQuality)) {
                if (existing.thumbB64 == null) significantChange = true
                existing.thumbB64 = thumbB64
                existing.thumbQuality = quality
            }
            if (nowSec - existing.lastSeenSec >= 4L) {
                significantChange = true
            }
            existing.lastSeenSec = max(existing.lastSeenSec, nowSec)
        } else {
            entries[trackId] = Entry(
                trackId = trackId,
                frameId = frameId,
                profileId = profileId,
                name = name,
                category = category,
                similarity = similarity,
                firstSeenSec = nowSec,
                lastSeenSec = nowSec,
                thumbQuality = quality,
                thumbB64 = thumbB64,
            )
            while (entries.size > MAX_RECENT_SIGHTINGS) {
                val oldestKey = entries.keys.firstOrNull() ?: break
                entries.remove(oldestKey)
            }
            significantChange = true
        }
        if (significantChange) {
            versionCounter++
            notifyChanged()
        }
        return significantChange
    }

    @Synchronized
    fun onTrackClassified(trackId: String?, frameId: String?, summary: FaceProfileSummary) {
        var changed = false
        for (entry in entries.values) {
            val matchTrack = !trackId.isNullOrBlank() && entry.trackId == trackId
            val matchFrame = !frameId.isNullOrBlank() && entry.frameId == frameId
            if (matchTrack || matchFrame) {
                entry.profileId = summary.id
                entry.name = summary.name
                entry.category = summary.category
                changed = true
            }
        }
        if (changed) {
            versionCounter++
            notifyChanged()
        }
    }

    @Synchronized
    fun onProfileUpdated(summary: FaceProfileSummary) {
        for (entry in entries.values) {
            if (entry.profileId == summary.id) {
                entry.name = summary.name
                entry.category = summary.category
            }
        }
        versionCounter++
        notifyChanged()
    }

    @Synchronized
    fun onProfileMerged(fromId: String, into: FaceProfileSummary) {
        for (entry in entries.values) {
            if (entry.profileId == fromId || entry.profileId == into.id) {
                entry.profileId = into.id
                entry.name = into.name
                entry.category = into.category
            }
        }
        versionCounter++
        notifyChanged()
    }

    @Synchronized
    fun onProfileDeleted(deletedId: String) {
        for (entry in entries.values) {
            if (entry.profileId == deletedId) {
                entry.profileId = null
                entry.name = null
                entry.category = null
            }
        }
        versionCounter++
        notifyChanged()
    }

    @Synchronized
    fun snapshot(): List<RecentSightingDto> {
        return entries.values
            .sortedByDescending { it.lastSeenSec }
            .map { e ->
                val sampleAvailable = PendingFaceVariants.resolveSample(e.frameId, e.trackId)?.canSaveTemplate == true
                RecentSightingDto(
                    track_id = e.trackId,
                    frame_id = e.frameId ?: PendingFaceVariants.frameForTrack(e.trackId),
                    profile_id = e.profileId,
                    name = e.name,
                    category = e.category,
                    similarity = if (e.similarity > 0f) ((e.similarity * 1000f).roundToInt() / 1000f) else -1f,
                    first_seen_ts = e.firstSeenSec,
                    last_seen_ts = e.lastSeenSec,
                    duration_sec = max(0L, e.lastSeenSec - e.firstSeenSec),
                    can_classify = sampleAvailable,
                    thumb_b64 = e.thumbB64,
                )
            }
    }

    @Synchronized
    fun clear() {
        entries.clear()
        versionCounter++
    }

    private const val MAX_RECENT_SIGHTINGS = 25
}

/** On-device aligned face embedding and multi-person identity recognizer. */
internal class FaceIdentityRecognizer(context: Context) : AutoCloseable {
    private val appContext = context.applicationContext
    val store: FaceProfileStore = sharedStore(appContext)
    private var interpreter: Interpreter? = null

    fun variantCount(): Int = store.ownerVariantCount()

    fun rememberedOtherCount(): Int = store.nonOwnerCount()

    fun isEnrolled(): Boolean = store.isOwnerEnrolled()

    fun hasAnyProfiles(): Boolean = store.hasAnyProfiles()

    fun embed(alignedOrCroppedFace: Bitmap): FloatArray {
        val model = interpreter ?: loadInterpreter().also { interpreter = it }
        val scaled = if (alignedOrCroppedFace.width == INPUT_SIZE && alignedOrCroppedFace.height == INPUT_SIZE) {
            alignedOrCroppedFace
        } else {
            Bitmap.createScaledBitmap(alignedOrCroppedFace, INPUT_SIZE, INPUT_SIZE, true)
        }
        try {
            val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
            scaled.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
            FaceAlignment.liftDimRgbPixelsInPlace(pixels)
            val input = ByteBuffer.allocateDirect(INPUT_SIZE * INPUT_SIZE * 3 * 4)
                .order(ByteOrder.nativeOrder())
            for (pixel in pixels) {
                input.putFloat(((pixel shr 16 and 0xff) / 127.5f) - 1f)
                input.putFloat(((pixel shr 8 and 0xff) / 127.5f) - 1f)
                input.putFloat(((pixel and 0xff) / 127.5f) - 1f)
            }
            input.rewind()
            val output = Array(1) { FloatArray(EMBEDDING_SIZE) }
            model.run(input, output)
            return FaceProfileStore.normalizeVector(output[0])
        } finally {
            if (scaled !== alignedOrCroppedFace) scaled.recycle()
        }
    }

    fun enroll(
        samples: List<FloatArray>,
        append: Boolean = false,
        category: String = FaceCategory.OWNER,
        name: String? = null,
        thumbJpeg: ByteArray? = null,
    ): FaceProfileSummary = store.enrollSamples(
        samples = samples,
        category = category,
        name = name,
        append = append,
        thumbJpeg = thumbJpeg,
    )

    fun clearEnrollment() {
        store.clearOwner()
    }

    fun identify(embedding: FloatArray, smoothedEmbedding: FloatArray? = null): IdentificationResult =
        store.identify(embedding, smoothedEmbedding, MATCH_THRESHOLD)

    fun similarity(embedding: FloatArray): Float? = store.ownerSimilarity(embedding)

    /**
     * Applies owner or multi-person recognition feedback from Telegram or the connector.
     */
    fun applyFeedback(
        feedbackId: String,
        frameId: String?,
        action: String,
        trackId: String? = null,
        name: String? = null,
        targetProfileId: String? = null,
    ): Pair<Boolean, String> {
        val normalizedAction = action.trim().lowercase()
        return when (normalizedAction) {
            "approve", "owner", "me" -> saveFeedbackSample(
                feedbackId = feedbackId,
                frameId = frameId,
                trackId = trackId,
                category = FaceCategory.OWNER,
                name = name,
                targetProfileId = FaceProfileStore.OWNER_ID,
            )
            "trusted", "known", "watch" -> saveFeedbackSample(
                feedbackId = feedbackId,
                frameId = frameId,
                trackId = trackId,
                category = normalizedAction,
                name = name,
                targetProfileId = targetProfileId,
            )
            "assign" -> {
                if (targetProfileId.isNullOrBlank() && name.isNullOrBlank()) {
                    Pair(false, "missing target person id or name")
                } else {
                    saveFeedbackSample(
                        feedbackId = feedbackId,
                        frameId = frameId,
                        trackId = trackId,
                        category = "",
                        name = name,
                        targetProfileId = targetProfileId,
                    )
                }
            }
            "remove" -> {
                val linked = PendingFaceVariants.variantFor(feedbackId)
                    ?: return Pair(false, "no added variant recorded for this feedback id")
                val ok = store.removeVariant(linked.first, linked.second)
                if (ok) PendingFaceVariants.unlinkFeedback(feedbackId)
                Pair(ok, if (ok) "removed added variant" else "variant index out of range")
            }
            "dismiss", "false_alert", "not_me" -> {
                val track = PendingFaceVariants.markDismissed(frameId, trackId)
                if (frameId.isNullOrBlank() && track == null) {
                    Pair(false, "missing frame id or track id")
                } else {
                    Pair(true, "marked as false alert; muted this track")
                }
            }
            else -> Pair(false, "unsupported feedback action: $action")
        }
    }

    private fun saveFeedbackSample(
        feedbackId: String,
        frameId: String?,
        trackId: String?,
        category: String,
        name: String?,
        targetProfileId: String?,
    ): Pair<Boolean, String> {
        val sample = PendingFaceVariants.resolveSample(frameId, trackId)
        val isOwnerOrTrusted = category == FaceCategory.OWNER ||
            category == FaceCategory.TRUSTED ||
            targetProfileId == FaceProfileStore.OWNER_ID
        if (sample == null) {
            if (isOwnerOrTrusted) {
                val track = PendingFaceVariants.markApproved(frameId, trackId)
                if (track != null) {
                    val who = if (category == FaceCategory.TRUSTED) "trusted person" else "you"
                    return Pair(true, "marked this track as $who; no face sample in memory to save")
                }
            }
            return Pair(false, "face sample is no longer in memory; wait for a fresh sighting or use phone setup")
        }
        if (!sample.canSaveTemplate) {
            if (isOwnerOrTrusted) PendingFaceVariants.markApproved(frameId, trackId)
            return Pair(
                false,
                "face angle/landmarks in that frame were too unclear to save a clean template" +
                    if (isOwnerOrTrusted) " (muted alert for this track)" else "",
            )
        }
        return try {
            val (summary, addedIdx) = store.addOrAssignVariant(
                embedding = sample.embedding,
                category = category,
                name = name,
                targetProfileId = targetProfileId,
                thumbJpeg = sample.thumbJpeg,
            )
            PendingFaceVariants.linkFeedback(feedbackId, summary.id, addedIdx)
            PendingFaceVariants.lastSavedProfileId = summary.id
            RecentFaceSightings.onTrackClassified(trackId ?: sample.trackId, frameId ?: sample.frameId, summary)
            when (summary.category) {
                FaceCategory.OWNER, FaceCategory.TRUSTED -> PendingFaceVariants.markApproved(frameId, trackId)
                FaceCategory.KNOWN -> PendingFaceVariants.markDismissed(frameId, trackId)
            }
            val badge = FaceCategory.badge(summary.category)
            val catLabel = FaceCategory.label(summary.category)
            val variantNote = if (addedIdx >= 0) {
                "variant #${addedIdx + 1}/${summary.variantCount} saved"
            } else {
                "already matched an existing variant (${summary.variantCount} saved)"
            }
            val renameHint = if (!summary.isOwner && name.isNullOrBlank() && targetProfileId.isNullOrBlank()) {
                " • reply with a name or /faces to manage"
            } else ""
            Pair(true, "$badge ${summary.name} [$catLabel] (${summary.id}): $variantNote$renameHint")
        } catch (error: Exception) {
            Pair(false, error.message ?: "could not save face profile")
        }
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

    companion object {
        const val EMBEDDING_SIZE = 256
        const val INPUT_SIZE = 128
        const val MATCH_THRESHOLD = 0.45f
        const val HIGH_CONFIDENCE_THRESHOLD = 0.55f
        private const val MODEL_FILE = "intel0095_float32.tflite"
        private const val MODEL_SHA256 = "0dd1addf3b165e61b1f1a1a957eeeaf1b9ce0c33472d48faa52b92a4fc9a83a0"

        @Volatile private var storeSingleton: FaceProfileStore? = null

        fun sharedStore(context: Context): FaceProfileStore {
            storeSingleton?.let { return it }
            return synchronized(this) {
                storeSingleton ?: FaceProfileStore(
                    File(context.applicationContext.noBackupFilesDir, FaceProfileStore.STORE_FILE),
                ).also { storeSingleton = it }
            }
        }

        private val directoryJson = Json { encodeDefaults = true }

        fun buildDirectoryJson(store: FaceProfileStore): String {
            val profiles = store.listProfiles(FaceSortMode.RECENT).map { p ->
                FaceDirectoryProfileDto(
                    id = p.id,
                    name = p.name,
                    category = p.category,
                    variant_count = p.variantCount,
                    seen_count = p.seenCount,
                    created_at_ts = p.createdAtSec,
                    last_seen_ts = p.lastSeenAtSec,
                    thumb_b64 = store.getThumbnailBase64(p.id),
                )
            }
            val dto = FaceDirectoryDto(
                updated_at_ts = System.currentTimeMillis() / 1000L,
                profiles = profiles,
                recent = RecentFaceSightings.snapshot(),
            )
            return directoryJson.encodeToString(dto)
        }

        /**
         * Unified face categorization, naming, and profile management entry point
         * shared by LapDeck Live Stream, LapDeck Live Tab, phone UI, and connector commands.
         */
        fun applyManagementAction(
            context: Context,
            action: String,
            frameId: String? = null,
            trackId: String? = null,
            profileId: String? = null,
            targetProfileId: String? = null,
            category: String? = null,
            name: String? = null,
            feedbackId: String = "mgr-" + UUID.randomUUID().toString().take(8),
        ): Pair<Boolean, String> {
            val store = sharedStore(context)
            return when (val norm = action.trim().lowercase()) {
                "approve", "owner", "me", "trusted", "known", "watch", "assign", "dismiss", "false_alert", "not_me", "remove" -> {
                    FaceIdentityRecognizer(context).use { rec ->
                        rec.applyFeedback(
                            feedbackId = feedbackId,
                            frameId = frameId,
                            action = norm,
                            trackId = trackId,
                            name = name,
                            targetProfileId = targetProfileId ?: profileId,
                        )
                    }
                }
                "rename" -> {
                    val pid = profileId ?: targetProfileId
                    val newName = name?.trim().orEmpty()
                    if (pid.isNullOrBlank() || newName.isBlank()) {
                        Pair(false, "missing profile id or new name")
                    } else {
                        val updated = store.rename(pid, newName)
                        if (updated == null) {
                            Pair(false, "profile '$pid' not found")
                        } else {
                            RecentFaceSightings.onProfileUpdated(updated)
                            Pair(true, "Renamed to ${updated.name} [${FaceCategory.label(updated.category)}]")
                        }
                    }
                }
                "reclassify", "classify" -> {
                    val pid = profileId ?: targetProfileId
                    val newCat = category ?: name
                    if (pid.isNullOrBlank() || newCat.isNullOrBlank()) {
                        Pair(false, "missing profile id or category")
                    } else {
                        val before = store.getProfile(pid)
                        val updated = store.reclassify(pid, newCat)
                        if (updated == null) {
                            Pair(false, "could not reclassify '$pid' as '$newCat'")
                        } else {
                            if (before != null && before.id != updated.id) {
                                RecentFaceSightings.onProfileMerged(before.id, updated)
                            } else {
                                RecentFaceSightings.onProfileUpdated(updated)
                            }
                            Pair(true, "${updated.name} is now ${FaceCategory.label(updated.category)}")
                        }
                    }
                }
                "merge" -> {
                    val fromId = profileId
                    val intoId = targetProfileId ?: category
                    if (fromId.isNullOrBlank() || intoId.isNullOrBlank()) {
                        Pair(false, "missing source or destination profile")
                    } else {
                        val merged = store.merge(fromId, intoId)
                        if (merged == null) {
                            Pair(false, "could not merge '$fromId' into '$intoId'")
                        } else {
                            RecentFaceSightings.onProfileMerged(fromId, merged)
                            Pair(true, "Merged into ${merged.name} (${merged.variantCount} variants)")
                        }
                    }
                }
                "trim" -> {
                    val pid = profileId ?: targetProfileId
                    if (pid.isNullOrBlank()) {
                        Pair(false, "missing profile id")
                    } else {
                        val trimmed = store.trimToLatestVariant(pid)
                        if (trimmed == null) {
                            Pair(false, "profile '$pid' not found")
                        } else {
                            RecentFaceSightings.onProfileUpdated(trimmed)
                            Pair(true, "Trimmed ${trimmed.name} to 1 latest variant")
                        }
                    }
                }
                "delete", "forget" -> {
                    val pid = profileId ?: targetProfileId
                    if (pid.isNullOrBlank()) {
                        Pair(false, "missing profile id")
                    } else {
                        val deleted = store.deleteProfile(pid)
                        if (deleted == null) {
                            Pair(false, "profile '$pid' not found")
                        } else {
                            RecentFaceSightings.onProfileDeleted(deleted.id)
                            Pair(true, "Deleted ${deleted.name}")
                        }
                    }
                }
                else -> Pair(false, "unsupported face management action: $action")
            }
        }
    }
}
