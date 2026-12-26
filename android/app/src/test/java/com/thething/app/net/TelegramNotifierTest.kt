package com.thething.app.net

import org.junit.Assert.assertEquals
import org.junit.Test

class TelegramNotifierTest {
    @Test
    fun feedbackAckUsesEmojiPrefix() {
        assertEquals("✅ added", feedbackAck(true, "added"))
        assertEquals("⚠️ failed", feedbackAck(false, "failed"))
    }
}
