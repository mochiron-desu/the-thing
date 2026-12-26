package com.thething.app.ui

import java.util.UUID

internal data class Box(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
)

internal data class PersonDetection(
    val trackingId: String?,
    val box: Box,
)

internal data class PersonTrack(
    val id: String,
    val firstSeenMs: Long,
    var lastSeenMs: Long,
    var box: Box,
    var frameId: String? = null,
    var owner: Boolean = false,
    var dismissed: Boolean = false,
    var alerted: Boolean = false,
    var ownerNotified: Boolean = false,
    var objectTrackingId: String? = null,
)

/**
 * Keeps one track per person across camera frames so a person standing in
 * front of the camera creates one alert instead of a new alert on every frame.
 * Pure Kotlin so the matching rules can be unit tested without Android.
 */
internal class PersonTracker(
    private val lostAfterMs: Long = 10_000L,
    private val iouThreshold: Float = 0.15f,
) {
    private val tracks = LinkedHashMap<String, PersonTrack>()
    private var nextId = 1

    fun observeFace(nowMs: Long, box: Box): PersonTrack {
        val best = tracks.values
            .filter { nowMs - it.lastSeenMs <= lostAfterMs }
            .maxByOrNull { iou(it.box, box) }
            ?.takeIf { iou(it.box, box) >= iouThreshold }
        if (best != null) {
            best.box = box
            best.lastSeenMs = nowMs
            return best
        }
        return create(nowMs, box)
    }

    /**
     * Matches person detections to existing tracks by ML Kit tracking id or
     * box overlap. Leftover detections fall back to the active face track when
     * one exists so face and person detectors do not duplicate one person.
     */
    fun observePersons(nowMs: Long, detections: List<PersonDetection>, faceTrackId: String? = null): List<PersonTrack> {
        val active = tracks.values.filter { nowMs - it.lastSeenMs <= lostAfterMs }
        val assigned = LinkedHashMap<String, PersonTrack>()
        val unmatched = mutableListOf<PersonDetection>()
        for (detection in detections) {
            val byId = detection.trackingId?.let { tid -> active.firstOrNull { it.objectTrackingId == tid } }
            val byBox = byId ?: active
                .filter { assigned[it.id] == null }
                .maxByOrNull { iou(it.box, detection.box) }
                ?.takeIf { iou(it.box, detection.box) >= iouThreshold }
            val track = byId ?: byBox
            if (track == null) {
                unmatched += detection
            } else {
                val updated = touch(track, nowMs, detection)
                assigned[updated.id] = updated
            }
        }
        if (faceTrackId != null && assigned[faceTrackId] == null && unmatched.isNotEmpty()) {
            val faceTrack = tracks[faceTrackId] ?: active.firstOrNull { it.id == faceTrackId }
            if (faceTrack != null) {
                val best = unmatched.maxByOrNull { iou(faceTrack.box, it.box) }!!
                val updated = touch(faceTrack, nowMs, best)
                assigned[updated.id] = updated
                unmatched.remove(best)
            }
        }
        for (detection in unmatched) {
            val created = touch(create(nowMs, detection.box), nowMs, detection)
            assigned[created.id] = created
        }
        return assigned.values.toList()
    }

    fun get(trackId: String): PersonTrack? = tracks[trackId]

    fun markOwner(trackId: String) {
        tracks[trackId]?.owner = true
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

    private fun touch(track: PersonTrack, nowMs: Long, detection: PersonDetection): PersonTrack {
        track.box = detection.box
        track.lastSeenMs = nowMs
        detection.trackingId?.let { track.objectTrackingId = it }
        return track
    }

    private fun create(nowMs: Long, box: Box): PersonTrack {
        val track = PersonTrack(
            id = "person-" + UUID.randomUUID().toString().take(8) + "-" + nextId++,
            firstSeenMs = nowMs,
            lastSeenMs = nowMs,
            box = box,
        )
        tracks[track.id] = track
        while (tracks.size > MAX_TRACKS) {
            val oldest = tracks.keys.firstOrNull() ?: break
            tracks.remove(oldest)
        }
        return track
    }

    private fun iou(a: Box, b: Box): Float {
        val left = maxOf(a.left, b.left)
        val top = maxOf(a.top, b.top)
        val right = minOf(a.right, b.right)
        val bottom = minOf(a.bottom, b.bottom)
        val intersection = maxOf(0f, right - left) * maxOf(0f, bottom - top)
        if (intersection <= 0f) return 0f
        val areaA = maxOf(1f, a.right - a.left) * maxOf(1f, a.bottom - a.top)
        val areaB = maxOf(1f, b.right - b.left) * maxOf(1f, b.bottom - b.top)
        return intersection / (areaA + areaB - intersection)
    }

    companion object {
        private const val MAX_TRACKS = 32
    }
}
