package com.thething.app.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal data class FaceOverlayBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val label: String,
    val category: String?,
    val isBodyOnly: Boolean = false,
    val index: Int = 0,
    val frameId: String? = null,
    val trackId: String? = null,
    val profileId: String? = null,
    val name: String? = null,
    val similarity: Float = -1f,
    val canSaveTemplate: Boolean = false,
) {
    val displayLabel: String
        get() = if (index > 0) "#$index $label" else label
}

@Serializable
internal data class StreamFaceBoxDto(
    val i: Int,
    val b: List<Float>,
    val fid: String? = null,
    val tid: String? = null,
    val pid: String? = null,
    val n: String? = null,
    val c: String? = null,
    val s: Float = -1f,
    val body: Boolean = false,
    val cs: Boolean = false,
)

internal data class OverlaySnapshot(
    val frameWidth: Int,
    val frameHeight: Int,
    val updatedAtElapsedMs: Long,
    val boxes: List<FaceOverlayBox>,
)

/**
 * Shared face bounding-box and numbered name-pill geometry + renderer used across:
 * 1. Telegram Away Guard alert photos and /photo snapshots,
 * 2. Live camera stream frames (CameraStreamFrames + per-frame JSON metadata),
 * 3. Phone live camera preview (Manage face recognition dialog).
 */
internal object FaceOverlays {
    const val COLOR_OWNER = 0xFF22C55E.toInt()
    const val COLOR_TRUSTED = 0xFF4ADE80.toInt()
    const val COLOR_KNOWN = 0xFF38BDF8.toInt()
    const val COLOR_WATCH = 0xFFEF4444.toInt()
    const val COLOR_UNKNOWN_FACE = 0xFFF59E0B.toInt()
    const val COLOR_PERSON_BODY = 0xFFFB923C.toInt()
    const val COLOR_PILL_BG = 0xDE0B1220.toInt()
    const val COLOR_HALO = 0x99000000.toInt()

    private val streamJson = Json { encodeDefaults = false }

    fun colorArgb(category: String?, isBodyOnly: Boolean = false): Int = when (category) {
        FaceCategory.OWNER -> COLOR_OWNER
        FaceCategory.TRUSTED -> COLOR_TRUSTED
        FaceCategory.KNOWN -> COLOR_KNOWN
        FaceCategory.WATCH -> COLOR_WATCH
        else -> if (isBodyOnly) COLOR_PERSON_BODY else COLOR_UNKNOWN_FACE
    }

    fun formatLabel(
        name: String?,
        category: String?,
        similarity: Float = -1f,
        isBodyOnly: Boolean = false,
    ): String {
        val cleanName = name?.trim()?.takeIf { it.isNotEmpty() }
        val pctSuffix = if (similarity > 0f && (cleanName != null || category != null)) {
            " ${(similarity * 100f).roundToInt().coerceIn(1, 100)}%"
        } else ""
        return when {
            category == FaceCategory.OWNER -> "${cleanName ?: "Owner"}$pctSuffix"
            cleanName != null && category != null -> "$cleanName · ${FaceCategory.label(category)}$pctSuffix"
            cleanName != null -> "$cleanName$pctSuffix"
            category == FaceCategory.TRUSTED -> "Trusted"
            isBodyOnly -> "Person"
            else -> "Unknown"
        }
    }

    /**
     * Orders detected boxes left-to-right (by horizontal center, then top) and
     * assigns 1-based `#1`, `#2`, ... numbers so multi-face photos and live views
     * always use predictable left-to-right numbering.
     */
    fun orderLeftToRight(boxes: Collection<FaceOverlayBox>): List<FaceOverlayBox> {
        if (boxes.isEmpty()) return emptyList()
        return boxes
            .sortedWith(
                compareBy<FaceOverlayBox> { (it.left + it.right) * 0.5f }
                    .thenBy { it.top },
            )
            .mapIndexed { idx, box -> box.copy(index = idx + 1) }
    }

    fun fromTrack(track: PersonTrack): FaceOverlayBox? {
        val fBox = track.faceBox
        val bBox = track.bodyBox
        val rect = fBox ?: bBox ?: return null
        val isBodyOnly = fBox == null
        val category = when {
            track.owner -> FaceCategory.OWNER
            !track.matchedCategory.isNullOrBlank() -> track.matchedCategory
            track.trusted -> FaceCategory.TRUSTED
            else -> null
        }
        val sim = if (category != null) track.bestSimilarity else -1f
        val resolvedName = when {
            !track.matchedName.isNullOrBlank() -> track.matchedName
            track.owner -> "Owner"
            else -> null
        }
        val label = formatLabel(
            name = resolvedName,
            category = category,
            similarity = sim,
            isBodyOnly = isBodyOnly,
        )
        val fid = track.frameId ?: PendingFaceVariants.frameForTrack(track.id)
        val canSave = !isBodyOnly && PendingFaceVariants.canSaveTemplate(fid, track.id)
        return FaceOverlayBox(
            left = rect.left,
            top = rect.top,
            right = rect.right,
            bottom = rect.bottom,
            label = label,
            category = category,
            isBodyOnly = isBodyOnly,
            frameId = fid,
            trackId = track.id,
            profileId = track.matchedProfileId ?: if (track.owner) FaceProfileStore.OWNER_ID else null,
            name = resolvedName,
            similarity = track.bestSimilarity,
            canSaveTemplate = canSave,
        )
    }

    fun toStreamFacesJson(
        boxes: List<FaceOverlayBox>,
        frameWidth: Int,
        frameHeight: Int,
    ): String {
        if (boxes.isEmpty() || frameWidth <= 0 || frameHeight <= 0) return "[]"
        val fw = frameWidth.toFloat()
        val fh = frameHeight.toFloat()
        fun norm(v: Float, denom: Float): Float =
            (((v / denom).coerceIn(0f, 1f) * 1000f).roundToInt() / 1000f)

        val dtos = boxes.mapIndexed { i, box ->
            StreamFaceBoxDto(
                i = if (box.index > 0) box.index else i + 1,
                b = listOf(norm(box.left, fw), norm(box.top, fh), norm(box.right, fw), norm(box.bottom, fh)),
                fid = box.frameId,
                tid = box.trackId,
                pid = box.profileId,
                n = box.name,
                c = box.category,
                s = if (box.similarity > 0f) ((box.similarity * 1000f).roundToInt() / 1000f) else -1f,
                body = box.isBodyOnly,
                cs = box.canSaveTemplate,
            )
        }
        return streamJson.encodeToString(dtos)
    }

    /**
     * Maps a box from upright analyzer frame coordinates (srcWidth x srcHeight)
     * into a FILL_CENTER PreviewView (viewWidth x viewHeight), mirroring X for
     * the front camera preview so boxes track the mirrored live preview.
     */
    fun mapToFillCenterPreview(
        box: FaceOverlayBox,
        srcWidth: Int,
        srcHeight: Int,
        viewWidth: Float,
        viewHeight: Float,
        mirrorX: Boolean = true,
    ): Box {
        if (srcWidth <= 0 || srcHeight <= 0 || viewWidth <= 0f || viewHeight <= 0f) {
            return Box(0f, 0f, 1f, 1f)
        }
        val srcW = srcWidth.toFloat()
        val srcH = srcHeight.toFloat()
        val scale = max(viewWidth / srcW, viewHeight / srcH)
        val offsetX = (viewWidth - srcW * scale) * 0.5f
        val offsetY = (viewHeight - srcH * scale) * 0.5f
        val x0 = if (mirrorX) srcW - box.right else box.left
        val x1 = if (mirrorX) srcW - box.left else box.right
        return Box(
            left = offsetX + min(x0, x1) * scale,
            top = offsetY + box.top * scale,
            right = offsetX + max(x0, x1) * scale,
            bottom = offsetY + box.bottom * scale,
        )
    }

    /**
     * Computes top-left (x, y) for the name pill so it sits above the face box
     * when space permits, flips below or tucks inside near top/bottom edges,
     * and never clips horizontally.
     */
    fun computePillOrigin(
        boxLeft: Float,
        boxTop: Float,
        boxBottom: Float,
        pillWidth: Float,
        pillHeight: Float,
        canvasWidth: Float,
        canvasHeight: Float,
        margin: Float = 4f,
    ): FacePoint {
        val maxX = max(margin, canvasWidth - pillWidth - margin)
        val x = boxLeft.coerceIn(margin, maxX)
        val aboveY = boxTop - pillHeight - 5f
        val belowY = boxBottom + 5f
        val y = when {
            aboveY >= margin -> aboveY
            belowY + pillHeight <= canvasHeight - margin -> belowY
            else -> (boxTop + 4f).coerceIn(margin, max(margin, canvasHeight - pillHeight - margin))
        }
        return FacePoint(x, y)
    }
}

/**
 * Returns a Bitmap with numbered face bounding boxes and high-contrast name pills drawn on it.
 * When [boxes] is empty, returns `this` without allocating a copy.
 */
internal fun Bitmap.withFaceOverlays(
    boxes: List<FaceOverlayBox>,
    srcWidth: Int = width,
    srcHeight: Int = height,
): Bitmap {
    if (boxes.isEmpty() || width <= 0 || height <= 0) return this
    val target = if (isMutable && config == Bitmap.Config.ARGB_8888) {
        this
    } else {
        copy(Bitmap.Config.ARGB_8888, true) ?: return this
    }
    val canvas = Canvas(target)
    val sx = if (srcWidth > 0) target.width.toFloat() / srcWidth.toFloat() else 1f
    val sy = if (srcHeight > 0) target.height.toFloat() / srcHeight.toFloat() else 1f
    val minDim = min(target.width, target.height).toFloat()
    val strokePx = max(2.5f, minDim * 0.0055f)
    val cornerRadius = max(6f, minDim * 0.014f)
    val textSizePx = (minDim * 0.032f).coerceIn(14f, 26f)
    val padH = textSizePx * 0.48f
    val padV = textSizePx * 0.28f

    val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx + 2.5f
        color = FaceOverlays.COLOR_HALO
    }
    val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
    }
    val pillFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = FaceOverlays.COLOR_PILL_BG
    }
    val pillStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = max(1.5f, strokePx * 0.55f)
    }
    val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = textSizePx
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    val fm = textPaint.fontMetrics
    val textHeight = fm.descent - fm.ascent

    for (item in boxes) {
        val accent = FaceOverlays.colorArgb(item.category, item.isBodyOnly)
        boxPaint.color = accent
        pillStrokePaint.color = accent

        val rect = RectF(
            (item.left * sx).coerceIn(1f, target.width - 2f),
            (item.top * sy).coerceIn(1f, target.height - 2f),
            (item.right * sx).coerceIn(2f, target.width - 1f),
            (item.bottom * sy).coerceIn(2f, target.height - 1f),
        )
        if (rect.width() < 4f || rect.height() < 4f) continue

        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, haloPaint)
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, boxPaint)

        val pillText = item.displayLabel
        val textWidth = textPaint.measureText(pillText)
        val pillW = textWidth + padH * 2f
        val pillH = textHeight + padV * 2f
        val origin = FaceOverlays.computePillOrigin(
            boxLeft = rect.left,
            boxTop = rect.top,
            boxBottom = rect.bottom,
            pillWidth = pillW,
            pillHeight = pillH,
            canvasWidth = target.width.toFloat(),
            canvasHeight = target.height.toFloat(),
        )
        val pillRect = RectF(origin.x, origin.y, origin.x + pillW, origin.y + pillH)
        val pillRadius = min(cornerRadius, pillH * 0.38f)
        canvas.drawRoundRect(pillRect, pillRadius, pillRadius, pillFillPaint)
        canvas.drawRoundRect(pillRect, pillRadius, pillRadius, pillStrokePaint)
        canvas.drawText(
            pillText,
            pillRect.left + padH,
            pillRect.top + padV - fm.ascent,
            textPaint,
        )
    }
    return target
}

/** Crops a zoomed square face preview (with generous context padding) for Telegram multi-face cards. */
internal fun Bitmap.cropZoomedFaceJpeg(
    box: FaceOverlayBox,
    outSize: Int = 180,
    quality: Int = 82,
): ByteArray? {
    if (width <= 8 || height <= 8) return null
    val cx = (box.left + box.right) * 0.5f
    val cy = (box.top + box.bottom) * 0.5f
    val span = max(box.right - box.left, box.bottom - box.top) * 1.55f
    val half = max(24f, span * 0.5f)
    val left = (cx - half).toInt().coerceIn(0, width - 2)
    val top = (cy - half).toInt().coerceIn(0, height - 2)
    val right = (cx + half).toInt().coerceIn(left + 1, width)
    val bottom = (cy + half).toInt().coerceIn(top + 1, height)
    if (right - left < 16 || bottom - top < 16) return null
    val sub = Bitmap.createBitmap(this, left, top, right - left, bottom - top)
    val scaled = if (sub.width == outSize && sub.height == outSize) {
        sub
    } else {
        Bitmap.createScaledBitmap(sub, outSize, outSize, true).also {
            if (it !== sub) sub.recycle()
        }
    }
    return try {
        val out = java.io.ByteArrayOutputStream()
        if (scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)) out.toByteArray() else null
    } finally {
        scaled.recycle()
    }
}
