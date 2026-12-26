package com.thething.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonTrackerTest {
    private val box = Box(10f, 10f, 110f, 160f)

    @Test
    fun sameFaceAcrossFramesStaysOneTrack() {
        val tracker = PersonTracker(lostAfterMs = 10_000L)
        val first = tracker.observeFace(1_000L, box)
        val second = tracker.observeFace(2_200L, Box(12f, 11f, 112f, 162f))
        val third = tracker.observeFace(3_400L, Box(14f, 12f, 114f, 164f))
        assertEquals(first.id, second.id)
        assertEquals(first.id, third.id)
    }

    @Test
    fun personDetectionAttachesToActiveFaceTrack() {
        val tracker = PersonTracker(lostAfterMs = 10_000L)
        val faceTrack = tracker.observeFace(1_000L, box)
        val personTracks = tracker.observePersons(
            1_200L,
            listOf(PersonDetection("mlkit-7", Box(5f, 5f, 150f, 240f))),
            faceTrackId = faceTrack.id,
        )
        assertEquals(1, personTracks.size)
        assertEquals(faceTrack.id, personTracks[0].id)
        assertEquals("mlkit-7", personTracks[0].objectTrackingId)
    }

    @Test
    fun trackExpiresAndNewPersonCreatesNewTrack() {
        val tracker = PersonTracker(lostAfterMs = 10_000L)
        val first = tracker.observeFace(1_000L, box)
        assertTrue(tracker.expire(5_000L).isEmpty())
        val lost = tracker.expire(12_000L)
        assertEquals(1, lost.size)
        assertEquals(first.id, lost[0].id)
        val second = tracker.observeFace(12_500L, box)
        assertNotEquals(first.id, second.id)
    }

    @Test
    fun separatePeopleCreateSeparateTracks() {
        val tracker = PersonTracker(lostAfterMs = 10_000L)
        val first = tracker.observeFace(1_000L, box)
        val personTracks = tracker.observePersons(
            1_200L,
            listOf(
                PersonDetection("mlkit-1", box),
                PersonDetection("mlkit-2", Box(300f, 10f, 400f, 160f)),
            ),
            faceTrackId = first.id,
        )
        assertEquals(2, personTracks.size)
        assertEquals(2, personTracks.map { it.id }.toSet().size)
    }
}
