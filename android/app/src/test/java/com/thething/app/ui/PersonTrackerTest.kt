package com.thething.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonTrackerTest {
    private val faceBox = Box(45f, 30f, 105f, 100f)
    private val bodyBox = Box(10f, 15f, 180f, 320f)

    @Test
    fun sameFaceAcrossFramesStaysOneTrack() {
        val tracker = PersonTracker(lostAfterMs = 10_000L)
        val first = tracker.observeFace(1_000L, faceBox)
        val second = tracker.observeFace(2_200L, Box(48f, 31f, 108f, 101f))
        val third = tracker.observeFace(3_400L, Box(50f, 32f, 110f, 102f))
        assertEquals(first.id, second.id)
        assertEquals(first.id, third.id)
    }

    @Test
    fun bodyDetectionDoesNotClobberFaceBoxContinuity() {
        val tracker = PersonTracker(lostAfterMs = 10_000L)
        val first = tracker.observeFace(1_000L, faceBox)
        first.owner = true
        val personTracks = tracker.observePersons(
            1_200L,
            listOf(PersonDetection("mlkit-7", bodyBox)),
            faceTrackIds = listOf(first.id),
        )
        assertEquals(1, personTracks.size)
        assertEquals(first.id, personTracks[0].id)
        assertEquals("mlkit-7", personTracks[0].objectTrackingId)
        assertNotNull(personTracks[0].faceBox)
        assertNotNull(personTracks[0].bodyBox)

        // Next frame: small face box must still match the same owner track instead of splitting!
        val nextFace = tracker.observeFace(2_400L, Box(49f, 33f, 109f, 103f))
        assertEquals(first.id, nextFace.id)
        assertTrue(nextFace.owner)
    }

    @Test
    fun deskHeadShiftWithinProximityStaysSameTrack() {
        val tracker = PersonTracker(lostAfterMs = 10_000L)
        val first = tracker.observeFace(1_000L, Box(100f, 100f, 160f, 160f))
        // 55px shift has low IoU (< 0.05) but is < 1 head width away.
        val shifted = tracker.observeFace(2_200L, Box(155f, 102f, 215f, 162f))
        assertEquals(first.id, shifted.id)
    }

    @Test
    fun twoFacesInSameFrameUseDistinctTracks() {
        val tracker = PersonTracker(lostAfterMs = 10_000L)
        val f1 = tracker.observeFace(1_000L, Box(100f, 100f, 160f, 160f))
        val f2 = tracker.observeFace(1_000L, Box(140f, 100f, 200f, 160f), excludeIds = setOf(f1.id))
        assertNotEquals(f1.id, f2.id)
    }

    @Test
    fun trackExpiresAndNewPersonCreatesNewTrack() {
        val tracker = PersonTracker(lostAfterMs = 10_000L)
        val first = tracker.observeFace(1_000L, faceBox)
        assertTrue(tracker.expire(5_000L).isEmpty())
        val lost = tracker.expire(12_000L)
        assertEquals(1, lost.size)
        assertEquals(first.id, lost[0].id)
        val second = tracker.observeFace(12_500L, faceBox)
        assertNotEquals(first.id, second.id)
    }

    @Test
    fun separatePeopleCreateSeparateTracks() {
        val tracker = PersonTracker(lostAfterMs = 10_000L)
        val first = tracker.observeFace(1_000L, faceBox)
        val personTracks = tracker.observePersons(
            1_200L,
            listOf(
                PersonDetection("mlkit-1", bodyBox),
                PersonDetection("mlkit-2", Box(320f, 20f, 470f, 310f)),
            ),
            faceTrackIds = listOf(first.id),
        )
        assertEquals(2, personTracks.size)
        assertEquals(2, personTracks.map { it.id }.toSet().size)
    }
}
