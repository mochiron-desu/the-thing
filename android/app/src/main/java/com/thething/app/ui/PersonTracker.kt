package com.thething.app.ui

import java.util.UUID
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

internal data class Box(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = max(1f, right - left)
    val height: Float get() = max(1f, bottom - top)
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f
}

internal data class PersonDetection(
    val trackingId: String?,
    val box: Box,
)

internal data class PersonTrack(
    val id: String,
    val firstSeenMs: Long,
    var lastSeenMs: Long,
    var faceBox: Box? = null,
    var bodyBox: Box? = null,
    var frameId: String? = null,
    var owner: Boolean = false,
    var trusted: Boolean = false,
    var matchedProfileId: String? = null,
    var matchedName: String? = null,
    var matchedCategory: String? = null,
    var bestSimilarity: Float = -1f,
    var candidateProfileId: String? = null,
    var matchStreak: Int = 0,
    var unknownFaceHits: Int = 0,
    var lastEmbedding: FloatArray? = null,
    var dismissed: Boolean = false,
    var alerted: Boolean = false,
    var ownerNotified: Boolean = false,
    var objectTrackingId: String? = null,
) {
    val box: Box get() = faceBox ?: bodyBox ?: Box(0f, 0f, 1f, 1f)
}

/**
 * Keeps one track per person across camera frames with separate face and body
 * bounding boxes so full-body person detections never clobber small face boxes.
 * Pure Kotlin so matching rules can be unit tested on the JVM without Android.
 */
internal class PersonTracker(
    private val lostAfterMs: Long = 10_000L,
    private val iouThreshold: Float = 0.15f,
) {
    private val tracks = LinkedHashMap<String, PersonTrack>()
    private var nextId = 1

    fun observeFace(
        nowMs: Long,
        box: Box,
        excludeIds: Set<String> = emptySet(),
    ): PersonTrack {
        val active = tracks.values.filter { nowMs - it.lastSeenMs <= lostAfterMs && it.id !in excludeIds }

        val byFaceIoU = active
            .filter { it.faceBox != null }
            .maxByOrNull { iou(it.faceBox!!, box) }
            ?.takeIf { iou(it.faceBox!!, box) >= iouThreshold }

        val byFaceProximity = byFaceIoU ?: active
            .filter { it.faceBox != null && nearSameFace(it.faceBox!!, box) }
            .minByOrNull { centerDistance(it.faceBox!!, box) }

        val byBodyContainment = byFaceProximity ?: active
            .filter { it.faceBox == null && it.bodyBox != null && faceInsideBody(box, it.bodyBox!!) }
            .minByOrNull { centerDistance(box, it.bodyBox!!) }

        val matched = byBodyContainment
        if (matched != null) {
            matched.faceBox = box
            matched.lastSeenMs = nowMs
            return matched
        }
        return create(nowMs, faceBox = box, bodyBox = null)
    }

    /**
     * Matches person detections to existing tracks by ML Kit tracking id,
     * body-box IoU, or containment of an active face box inside the upper body.
     */
    fun observePersons(
        nowMs: Long,
        detections: List<PersonDetection>,
        faceTrackId: String? = null,
        faceTrackIds: Collection<String> = emptyList(),
    ): List<PersonTrack> {
        val candidateFaceIds = LinkedHashSet<String>().apply {
            if (!faceTrackId.isNullOrBlank()) add(faceTrackId)
            addAll(faceTrackIds)
        }
        val active = tracks.values.filter { nowMs - it.lastSeenMs <= lostAfterMs }
        val assigned = LinkedHashMap<String, PersonTrack>()
        val unmatched = mutableListOf<PersonDetection>()

        for (detection in detections) {
            val byId = detection.trackingId?.let { tid ->
                active.firstOrNull { assigned[it.id] == null && it.objectTrackingId == tid }
            }
            val byBodyIoU = byId ?: active
                .filter { assigned[it.id] == null && it.bodyBox != null }
                .maxByOrNull { iou(it.bodyBox!!, detection.box) }
                ?.takeIf { iou(it.bodyBox!!, detection.box) >= iouThreshold }
            val byFaceInside = byBodyIoU ?: active
                .filter {
                    assigned[it.id] == null &&
                        it.faceBox != null &&
                        faceInsideBody(it.faceBox!!, detection.box)
                }
                .maxByOrNull { overlapFractionOfFace(it.faceBox!!, detection.box) }
            val track = byFaceInside
            if (track == null) {
                unmatched += detection
            } else {
                val updated = touchBody(track, nowMs, detection)
                assigned[updated.id] = updated
            }
        }

        for (fid in candidateFaceIds) {
            if (assigned[fid] != null || unmatched.isEmpty()) continue
            val faceTrack = tracks[fid] ?: continue
            val fBox = faceTrack.faceBox ?: continue
            val best = unmatched
                .filter { overlapFractionOfFace(fBox, it.box) > 0f || iou(fBox, it.box) > 0f }
                .maxByOrNull { overlapFractionOfFace(fBox, it.box) }
                ?: if (candidateFaceIds.size == 1 && detections.size == 1) unmatched.firstOrNull() else null
            if (best != null) {
                val updated = touchBody(faceTrack, nowMs, best)
                assigned[updated.id] = updated
                unmatched.remove(best)
            }
        }

        for (detection in unmatched) {
            val created = touchBody(create(nowMs, faceBox = null, bodyBox = detection.box), nowMs, detection)
            assigned[created.id] = created
        }
        return assigned.values.toList()
    }

    fun get(trackId: String): PersonTrack? = tracks[trackId]

    fun activeTracks(nowMs: Long): List<PersonTrack> =
        tracks.values.filter { nowMs - it.lastSeenMs <= lostAfterMs }

    fun markOwner(trackId: String) {
        tracks[trackId]?.apply {
            owner = true
            trusted = true
            matchedCategory = FaceCategory.OWNER
        }
    }

    fun markDismissed(trackId: String) {
        tracks[trackId]?.dismissed = true
    }

    fun expire(nowMs: Long): List<PersonTrack> {
        val lost = tracks.values.filter { nowMs - it.lastSeenMs > lostAfterMs }
        for (track in lost) tracks.remove(track.id)
        return lost
    }

    fun reset() {
        tracks.clear()
    }

    private fun touchBody(track: PersonTrack, nowMs: Long, detection: PersonDetection): PersonTrack {
        track.bodyBox = detection.box
        track.lastSeenMs = nowMs
        detection.trackingId?.let { track.objectTrackingId = it }
        return track
    }

    private fun create(nowMs: Long, faceBox: Box?, bodyBox: Box?): PersonTrack {
        val track = PersonTrack(
            id = "t-" + UUID.randomUUID().toString().take(6) + "-" + nextId++,
            firstSeenMs = nowMs,
            lastSeenMs = nowMs,
            faceBox = faceBox,
            bodyBox = bodyBox,
        )
        tracks[track.id] = track
        while (tracks.size > MAX_TRACKS) {
            val oldest = tracks.keys.firstOrNull() ?: break
            tracks.remove(oldest)
        }
        return track
    }

    private fun nearSameFace(a: Box, b: Box): Boolean {
        val sizeA = (a.width + a.height) * 0.5f
        val sizeB = (b.width + b.height) * 0.5f
        val ratio = max(sizeA, sizeB) / max(1f, min(sizeA, sizeB))
        if (ratio > 1.85f) return false
        val avgSize = (sizeA + sizeB) * 0.5f
        return centerDistance(a, b) <= avgSize * 1.35f
    }

    private fun faceInsideBody(face: Box, body: Box): Boolean {
        if (face.width > body.width * 1.25f || face.height > body.height * 1.25f) return false
        val marginX = body.width * 0.15f
        val marginTop = body.height * 0.20f
        val maxFaceY = body.top + body.height * 0.78f
        return face.centerX in (body.left - marginX)..(body.right + marginX) &&
            face.centerY in (body.top - marginTop)..maxFaceY &&
            overlapFractionOfFace(face, body) >= 0.35f
    }

    private fun overlapFractionOfFace(face: Box, body: Box): Float {
        val left = max(face.left, body.left)
        val top = max(face.top, body.top)
        val right = min(face.right, body.right)
        val bottom = min(face.bottom, body.bottom)
        val inter = max(0f, right - left) * max(0f, bottom - top)
        if (inter <= 0f) return 0f
        return inter / (face.width * face.height)
    }

    private fun centerDistance(a: Box, b: Box): Float =
        hypot(a.centerX - b.centerX, a.centerY - b.centerY)

    private fun iou(a: Box, b: Box): Float {
        val left = max(a.left, b.left)
        val top = max(a.top, b.top)
        val right = min(a.right, b.right)
        val bottom = min(a.bottom, b.bottom)
        val intersection = max(0f, right - left) * max(0f, bottom - top)
        if (intersection <= 0f) return 0f
        val areaA = a.width * a.height
        val areaB = b.width * b.height
        return intersection / (areaA + areaB - intersection)
    }

    companion object {
        private const val MAX_TRACKS = 32
    }
}
