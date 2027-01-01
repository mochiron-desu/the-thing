package com.thething.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FaceOverlayTest {
    @Test
    fun formatLabelHandlesOwnerKnownUnknownAndBodyOnly() {
        assertEquals("Owner 78%", FaceOverlays.formatLabel("Owner", FaceCategory.OWNER, 0.784f))
        assertEquals("Anuj · Known 76%", FaceOverlays.formatLabel("Anuj", FaceCategory.KNOWN, 0.761f))
        assertEquals("Siya · Trusted 74%", FaceOverlays.formatLabel("Siya", FaceCategory.TRUSTED, 0.742f))
        assertEquals("Unknown", FaceOverlays.formatLabel(null, null, 0.29f, isBodyOnly = false))
        assertEquals("Person", FaceOverlays.formatLabel(null, null, -1f, isBodyOnly = true))
    }

    @Test
    fun fromTrackPrefersFaceBoxOverBodyBox() {
        val track = PersonTrack(
            id = "t-1",
            firstSeenMs = 100L,
            lastSeenMs = 200L,
            faceBox = Box(40f, 30f, 100f, 90f),
            bodyBox = Box(10f, 20f, 180f, 300f),
            matchedProfileId = "p-3e2961",
            matchedName = "Anuj",
            matchedCategory = FaceCategory.KNOWN,
            bestSimilarity = 0.76f,
        )
        val overlay = FaceOverlays.fromTrack(track)
        assertNotNull(overlay)
        assertEquals(40f, overlay!!.left, 1e-3f)
        assertEquals(100f, overlay.right, 1e-3f)
        assertEquals("Anuj · Known 76%", overlay.label)
        assertEquals(FaceOverlays.COLOR_KNOWN, FaceOverlays.colorArgb(overlay.category, overlay.isBodyOnly))
    }

    @Test
    fun mapToFillCenterPreviewMirrorsFrontCameraAndCentersCrop() {
        val box = FaceOverlayBox(
            left = 100f,
            top = 310f,
            right = 200f,
            bottom = 410f,
            label = "Owner 80%",
            category = FaceCategory.OWNER,
        )
        // Source 960x720 mapped into 960x600 FILL_CENTER view: scale = 1.0, offsetY = -60
        val mapped = FaceOverlays.mapToFillCenterPreview(
            box = box,
            srcWidth = 960,
            srcHeight = 720,
            viewWidth = 960f,
            viewHeight = 600f,
            mirrorX = true,
        )
        // Mirrored X: [960 - 200, 960 - 100] = [760, 860]
        assertEquals(760f, mapped.left, 1e-3f)
        assertEquals(860f, mapped.right, 1e-3f)
        assertEquals(250f, mapped.top, 1e-3f)
        assertEquals(350f, mapped.bottom, 1e-3f)
    }

    @Test
    fun computePillOriginAvoidsTopAndRightEdgeClipping() {
        // Near top-right corner: pill must flip below the box and clamp horizontally inside canvas.
        val origin = FaceOverlays.computePillOrigin(
            boxLeft = 620f,
            boxTop = 6f,
            boxBottom = 90f,
            pillWidth = 140f,
            pillHeight = 28f,
            canvasWidth = 720f,
            canvasHeight = 480f,
            margin = 4f,
        )
        assertTrue("pill x should clamp inside right margin: ${origin.x}", origin.x <= 720f - 140f - 4f + 1e-3f)
        assertEquals(95f, origin.y, 1e-3f)
    }

    @Test
    fun orderLeftToRightAssignsSequentialNumbersAndSerializesStreamBoxes() {
        val rightBox = FaceOverlayBox(
            left = 500f,
            top = 120f,
            right = 660f,
            bottom = 280f,
            label = "Unknown",
            category = null,
            frameId = "f-right",
            trackId = "t-right",
            canSaveTemplate = true,
        )
        val leftBox = FaceOverlayBox(
            left = 80f,
            top = 100f,
            right = 240f,
            bottom = 260f,
            label = "Anuj · Known 79%",
            category = FaceCategory.KNOWN,
            frameId = "f-left",
            trackId = "t-left",
            profileId = "p-3e2961",
            name = "Anuj",
            similarity = 0.79f,
            canSaveTemplate = false,
        )
        val ordered = FaceOverlays.orderLeftToRight(listOf(rightBox, leftBox))
        assertEquals(2, ordered.size)
        assertEquals(1, ordered[0].index)
        assertEquals("#1 Anuj · Known 79%", ordered[0].displayLabel)
        assertEquals(2, ordered[1].index)
        assertEquals("#2 Unknown", ordered[1].displayLabel)

        val json = FaceOverlays.toStreamFacesJson(ordered, 960, 720)
        assertTrue(json.contains("\"i\":1"))
        assertTrue(json.contains("\"i\":2"))
        assertTrue(json.contains("\"fid\":\"f-right\""))
        assertTrue(json.contains("\"cs\":true"))
        assertTrue(json.contains("\"pid\":\"p-3e2961\""))
    }
}
