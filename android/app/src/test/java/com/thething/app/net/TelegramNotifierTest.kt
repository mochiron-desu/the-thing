package com.thething.app.net

import com.thething.app.ui.FaceCategory
import com.thething.app.ui.FaceSortMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramNotifierTest {
    @Test
    fun feedbackAckUsesEmojiPrefix() {
        assertEquals("✅ added", feedbackAck(true, "added"))
        assertEquals("⚠️ failed", feedbackAck(false, "failed"))
    }

    @Test
    fun allCallbackPayloadsStayWithinTelegram64ByteLimitAndRoundTrip() {
        val target = TelegramNotifier.AlertTarget(
            frameId = "frame-123456789012",
            trackId = "person-12345678-99999",
            matchedProfileId = "p-abcdef",
        )
        for (code in listOf("me", "tr", "kn", "wa", "pk", "as", "mt", "bk", "dm")) {
            val encoded = TelegramNotifier.encodeAlertCallback(code, target, "p-abcdef")
            assertTrue("callback > 64 bytes: $encoded", encoded.toByteArray(Charsets.UTF_8).size <= 64)
            val parsed = TelegramNotifier.parseCallback(encoded) as? BotCallback.AlertAction
            assertNotNull(parsed)
            assertEquals(code, parsed!!.code)
            assertEquals("p-abcdef", parsed.assignProfileId)
        }

        for (sort in FaceSortMode.entries) {
            for (filter in listOf("all", FaceCategory.TRUSTED, FaceCategory.KNOWN, FaceCategory.WATCH)) {
                val encoded = TelegramNotifier.encodeRosterCallback(sort, filter)
                assertTrue(encoded.toByteArray(Charsets.UTF_8).size <= 64)
                val parsed = TelegramNotifier.parseCallback(encoded) as? BotCallback.RosterView
                assertNotNull(parsed)
                assertEquals(sort, parsed!!.sort)
            }
        }

        for (code in listOf("vw", "tr", "kn", "wa", "me", "tm", "rn", "dl", "ls")) {
            val encoded = TelegramNotifier.encodeProfileCallback(code, "p-123456")
            assertTrue(encoded.toByteArray(Charsets.UTF_8).size <= 64)
            val parsed = TelegramNotifier.parseCallback(encoded) as? BotCallback.ProfileAction
            assertNotNull(parsed)
            assertEquals(code, parsed!!.code)
            assertEquals("p-123456", parsed.profileId)
        }

        // Backward compatibility with legacy tfb| callbacks
        val legacy = TelegramNotifier.parseFeedback("tfb|approve|f-1234|t-5678")
        assertNotNull(legacy)
        assertEquals("approve", legacy!!.first)
        assertEquals("f-1234", legacy.second.frameId)

        // Multi-face session callbacks (tfs2|<sid>|<idx>|<act>|<pid>) stay <= 64 bytes and round-trip
        for (code in listOf("hb", "sl", "me", "tr", "kn", "wa", "pk", "as", "mt", "rn", "cr", "dm", "da", "dn")) {
            val encoded = TelegramNotifier.encodeSessionCallback("s1a2b3c", 2, code, "p-3e2961")
            assertTrue("session callback > 64 bytes: $encoded", encoded.toByteArray(Charsets.UTF_8).size <= 64)
            val parsed = TelegramNotifier.parseCallback(encoded) as? BotCallback.SessionAction
            assertNotNull(parsed)
            assertEquals("s1a2b3c", parsed!!.sessionId)
            assertEquals(2, parsed.faceIndex)
            assertEquals(code, parsed.code)
            assertEquals("p-3e2961", parsed.profileId)
        }
    }

    @Test
    fun parseNumberedReplyExtractsFaceNumberAndBuildsMultiFaceHub() {
        val r1 = TelegramNotifier.parseNumberedReply("#2 trusted Siya")
        assertEquals(2, r1.faceIndex)
        assertEquals("trusted Siya", r1.body)

        val r2 = TelegramNotifier.parseNumberedReply("1: known Rahul")
        assertEquals(1, r2.faceIndex)
        assertEquals("known Rahul", r2.body)

        val r3 = TelegramNotifier.parseNumberedReply("trusted Roommate")
        assertEquals(null, r3.faceIndex)
        assertEquals("trusted Roommate", r3.body)

        val session = TelegramNotifier.PhotoFaceSession(
            sessionId = "sabc123",
            headerTitle = "The Thing • Unknown face detected • 2 people (#1..#2)",
            workstationLine = "Workstation: LOCKED (connected)",
            slots = listOf(
                TelegramNotifier.MutableFaceSlot(1, "f-1", "t-1", "p-1", "Anuj", FaceCategory.KNOWN, 0.78f, false, true, null),
                TelegramNotifier.MutableFaceSlot(2, "f-2", "t-2", null, null, null, -1f, false, true, ByteArray(12)),
            ),
        )
        val caption = TelegramNotifier.buildSessionCaption(session)
        assertTrue(caption.contains("Faces (left -> right):"))
        assertTrue(caption.contains("#1: 👤 Anuj [Known] (78%)"))
        assertTrue(caption.contains("#2: ❓ Unknown face"))
        assertTrue(caption.contains("Tap a face number below to classify it"))

        // Low-landmark unknown face must NOT suggest classifying
        val lowDetailSession = TelegramNotifier.PhotoFaceSession(
            sessionId = "slow123",
            headerTitle = "The Thing • Snapshot",
            workstationLine = null,
            slots = listOf(
                TelegramNotifier.MutableFaceSlot(1, "f-low", null, null, null, null, -1f, false, false, null),
            ),
        )
        val lowCaption = TelegramNotifier.buildSessionCaption(lowDetailSession)
        assertTrue(lowCaption.contains("too small/angled to classify"))
        assertTrue(!lowCaption.contains("Classify Face #1 below"))
        assertEquals("#1 🌫 Low detail", lowDetailSession.slots[0].shortButtonLabel())
    }
}
