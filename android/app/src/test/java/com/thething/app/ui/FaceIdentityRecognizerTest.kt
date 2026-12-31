package com.thething.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.math.cos
import kotlin.math.sin

class FaceIdentityRecognizerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun basisVector(hotIndex: Int, secondIndex: Int = -1, secondWeight: Float = 0f): FloatArray {
        val raw = FloatArray(FaceIdentityRecognizer.EMBEDDING_SIZE)
        raw[hotIndex] = 1f
        if (secondIndex >= 0) raw[secondIndex] = secondWeight
        return FaceProfileStore.normalizeVector(raw)
    }

    @Test
    fun orderLandmarksHandlesSwappedSubjectLeftRightAndHeadRoll() {
        // ML Kit reports subject's left eye (x=140, image-right) and subject's right eye (x=100, image-left).
        val ordered = FaceAlignment.orderLandmarks(
            eyeA = FacePoint(140f, 95f),
            eyeB = FacePoint(100f, 90f),
            nose = FacePoint(118f, 115f),
            mouthA = FacePoint(135f, 136f),
            mouthB = FacePoint(103f, 132f),
        )
        assertEquals(100f, ordered.leftEye.x, 1e-4f)
        assertEquals(140f, ordered.rightEye.x, 1e-4f)
        assertEquals(103f, ordered.leftMouth!!.x, 1e-4f)
        assertEquals(135f, ordered.rightMouth!!.x, 1e-4f)

        // Rotate face by +70 degrees (even past 45 deg, cross product keeps eyes upright!).
        val angle = Math.toRadians(70.0)
        fun rot(x: Float, y: Float): FacePoint {
            val dx = x - 100f
            val dy = y - 100f
            return FacePoint(
                (100.0 + dx * cos(angle) - dy * sin(angle)).toFloat(),
                (100.0 + dx * sin(angle) + dy * cos(angle)).toFloat(),
            )
        }
        val rLeftEye = rot(80f, 85f)
        val rRightEye = rot(120f, 85f)
        val rNose = rot(100f, 105f)
        val rMouth = rot(100f, 125f)
        val rotatedOrdered = FaceAlignment.orderLandmarks(
            eyeA = rRightEye, // intentionally reversed input order
            eyeB = rLeftEye,
            nose = rNose,
            mouthBottom = rMouth,
        )
        assertEquals(rLeftEye.x, rotatedOrdered.leftEye.x, 1e-3f)
        assertEquals(rLeftEye.y, rotatedOrdered.leftEye.y, 1e-3f)
        assertEquals(rRightEye.x, rotatedOrdered.rightEye.x, 1e-3f)
    }

    @Test
    fun computeEmbeddingTransformMapsEyesToIntel128Template() {
        val ordered = OrderedFaceLandmarks(
            leftEye = FacePoint(100f, 120f),
            rightEye = FacePoint(160f, 120f),
            noseTip = FacePoint(130f, 154f),
            mouthCenter = FacePoint(130f, 189f),
        )
        val m = FaceAlignment.computeEmbeddingTransform(ordered, outputSize = 128)
        val leftX = m[0] * 100f + m[1] * 120f + m[2]
        val leftY = m[3] * 100f + m[4] * 120f + m[5]
        val rightX = m[0] * 160f + m[1] * 120f + m[2]
        val rightY = m[3] * 160f + m[4] * 120f + m[5]

        // Expected Intel 128x128 eye x positions: (38.2946 - 8) * 128 / 96 = 40.39, (73.5318 - 8) * 128 / 96 = 87.38
        assertEquals(40.39f, leftX, 1.5f)
        assertEquals(87.38f, rightX, 1.5f)
        assertEquals(leftY, rightY, 0.8f)
    }

    @Test
    fun dimPixelExposureLiftBoostsDarkCropWithoutTouchingBrightCrop() {
        val dark = IntArray(16) { (0xFF shl 24) or (30 shl 16) or (30 shl 8) or 30 }
        FaceAlignment.liftDimRgbPixelsInPlace(dark)
        val boostedR = dark[0] shr 16 and 0xff
        assertTrue("expected dark pixel lift, got $boostedR", boostedR in 65..90)

        val bright = IntArray(16) { (0xFF shl 24) or (120 shl 16) or (110 shl 8) or 100 }
        FaceAlignment.liftDimRgbPixelsInPlace(bright)
        assertEquals(120, bright[0] shr 16 and 0xff)
    }

    @Test
    fun multiPersonStoreSupportsEnrollDeduplicateSortClassifyMergeAndLegacyMigration() {
        val dir = tempFolder.newFolder("faces")
        val legacyFile = File(dir, FaceProfileStore.LEGACY_V1_FILE).apply { writeBytes(ByteArray(1024)) }
        val storeFile = File(dir, FaceProfileStore.STORE_FILE)
        val store = FaceProfileStore(storeFile, legacyFile)

        assertFalse(store.isOwnerEnrolled())
        assertFalse("legacy unaligned v1 file should be archived", legacyFile.exists())
        assertTrue(File(dir, "${FaceProfileStore.LEGACY_V1_FILE}.v1.bak").isFile)

        // Enroll owner + 2 other profiles
        val ownerVec = basisVector(0)
        val siyaVec = basisVector(1)
        val rahulVec = basisVector(2)
        store.enrollSamples(listOf(ownerVec), category = FaceCategory.OWNER, name = "Mochi", nowSec = 100L)
        val (siya, idx1) = store.addOrAssignVariant(siyaVec, category = FaceCategory.TRUSTED, name = "Siya", nowSec = 200L)
        assertEquals(0, idx1)
        // Duplicate variant must be deduplicated
        val (_, dupIdx) = store.addOrAssignVariant(siyaVec, targetProfileId = siya.id, nowSec = 205L)
        assertEquals(-1, dupIdx)
        assertEquals(1, store.getProfile(siya.id)!!.variantCount)

        val (rahul, _) = store.addOrAssignVariant(rahulVec, category = FaceCategory.KNOWN, name = "Rahul", nowSec = 300L)
        store.recordSighting(siya.id, nowSec = 500L)
        store.recordSighting(siya.id, nowSec = 530L)

        // Identify across profiles
        val matchOwner = store.identify(basisVector(0, 10, 0.1f)).match
        assertNotNull(matchOwner)
        assertTrue(matchOwner!!.isOwner)

        val matchSiya = store.identify(basisVector(1, 11, 0.15f)).match
        assertNotNull(matchSiya)
        assertEquals("Siya", matchSiya!!.name)
        assertEquals(FaceCategory.TRUSTED, matchSiya.category)

        assertNull(store.identify(basisVector(99)).match)

        // Sorting & filtering
        val byRecent = store.listProfiles(FaceSortMode.RECENT)
        assertEquals("Siya", byRecent.first().name)
        val trustedOnly = store.listProfiles(FaceSortMode.NAME, FaceCategory.TRUSTED)
        assertEquals(1, trustedOnly.size)
        assertEquals("Siya", trustedOnly[0].name)

        // Reclassify & rename & merge
        val watchRahul = store.reclassify(rahul.id, "watch")
        assertEquals(FaceCategory.WATCH, watchRahul!!.category)
        val renamed = store.rename(rahul.id, "Delivery Guy")
        assertEquals("Delivery Guy", renamed!!.name)

        val mergedOwner = store.merge(rahul.id, "owner")
        assertNotNull(mergedOwner)
        assertEquals(2, mergedOwner!!.variantCount)
        assertNull(store.getProfile(rahul.id))
    }

    @Test
    fun recentFaceSightingsTracksTimingsDurationAndProfileUpdates() {
        RecentFaceSightings.clear()
        val vec = basisVector(7)
        PendingFaceVariants.put(
            frameId = "f-recent-1",
            embedding = vec,
            trackId = "t-recent-1",
            quality = 24f,
            canSaveTemplate = true,
        )
        RecentFaceSightings.observe(
            trackId = "t-recent-1",
            frameId = "f-recent-1",
            profileId = null,
            name = null,
            category = null,
            similarity = 0.28f,
            nowSec = 1000L,
        )
        RecentFaceSightings.observe(
            trackId = "t-recent-1",
            frameId = "f-recent-1",
            profileId = null,
            name = null,
            category = null,
            similarity = 0.31f,
            nowSec = 1018L,
        )
        val initial = RecentFaceSightings.snapshot()
        assertEquals(1, initial.size)
        assertEquals(18L, initial[0].duration_sec)
        assertTrue(initial[0].can_classify)

        val summary = FaceProfileSummary(
            id = "p-siya",
            name = "Siya",
            category = FaceCategory.TRUSTED,
            variantCount = 1,
            hasThumbnail = false,
            createdAtSec = 1019L,
            lastSeenAtSec = 1019L,
            seenCount = 1,
        )
        RecentFaceSightings.onTrackClassified("t-recent-1", "f-recent-1", summary)
        val classified = RecentFaceSightings.snapshot()
        assertEquals("Siya", classified[0].name)
        assertEquals(FaceCategory.TRUSTED, classified[0].category)
        RecentFaceSightings.clear()
    }
}
