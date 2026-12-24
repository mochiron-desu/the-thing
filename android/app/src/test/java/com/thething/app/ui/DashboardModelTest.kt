package com.thething.app.ui

import com.thething.app.model.ConnectionStatus
import com.thething.app.model.ConnectorInfo
import com.thething.app.model.ConnectorNode
import com.thething.app.model.MediaInfo
import com.thething.app.model.NotifHistoryItem
import com.thething.app.model.QuotaGroup
import com.thething.app.model.QuotaInfo
import com.thething.app.model.QuotaLimit
import com.thething.app.model.QuotaLowest
import com.thething.app.model.ThingState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardModelTest {
    private val now = 1_798_000_000_000L // 2026-12-24T21:46Z approx

    @Test
    fun formatsDurationAndMegabytes() {
        assertEquals("4h 56m", formatDuration(296f))
        assertEquals("23m", formatDuration(23f))
        assertEquals("0m", formatDuration(0f))
        assertEquals("2h", formatDuration(120f))
        assertEquals("7.7 GB", formatMb(7931))
        assertEquals("512 MB", formatMb(512))
        assertEquals("--", formatMb(null))
    }

    @Test
    fun cleansMediaTitles() {
        assertEquals("Instagram", cleanMediaTitle("(8) Instagram"))
        assertEquals("Song", cleanMediaTitle("- Song"))
        assertEquals("Song Name", cleanMediaTitle("(12) - Song Name"))
        assertEquals("Plain", cleanMediaTitle("Plain"))
        assertEquals("", cleanMediaTitle(null))
    }

    @Test
    fun recommendsModelWithMostWeeklyLeft() {
        val quota = sampleQuota(geminiWeekly = 72, claudeWeekly = 24)
        val advice = quotaAdvice(quota, now)
        assertEquals("Use Gemini", advice.label)
        assertEquals(Severity.NORMAL, advice.severity)
    }

    @Test
    fun recommendsOtherModelWhenOneIsExhausted() {
        val quota = sampleQuota(geminiWeekly = 24, claudeWeekly = 0)
        val advice = quotaAdvice(quota, now)
        assertEquals("Use Gemini", advice.label)
        assertTrue(advice.detail.contains("Gemini"))
    }

    @Test
    fun handlesAllQuotasExhausted() {
        val quota = sampleQuota(geminiWeekly = 0, claudeWeekly = 0)
        val advice = quotaAdvice(quota, now)
        assertEquals("All models used up", advice.label)
        assertEquals(Severity.CRITICAL, advice.severity)
        assertTrue(advice.detail.startsWith("Next reset:"))

        val healthy = ThingState(
            quota = quota,
            connector = ConnectorInfo(available = true, health = "healthy", nodes = listOf(ConnectorNode("a", online = true))),
        )
        val items = attentionItems(healthy, ConnectionStatus.CONNECTED, now)
        assertEquals(2, items.size)
        assertTrue(items.all { it.severity == Severity.CRITICAL })
    }

    @Test
    fun handlesMissingQuota() {
        val advice = quotaAdvice(QuotaInfo(), now)
        assertEquals("Quota unavailable", advice.label)
        assertEquals(Severity.MUTED, advice.severity)
    }

    @Test
    fun needsAttentionCountMatchesItemsAndHandlesPeersOfflineAndZeroAlerts() {
        val state = ThingState(
            connector = ConnectorInfo(
                available = true,
                health = "offline",
                nodes = listOf(
                    ConnectorNode("linux", "linux", "Linux", online = false),
                    ConnectorNode("windows", "windows", "Windows", online = false),
                ),
            ),
        )
        val items = attentionItems(state, ConnectionStatus.CONNECTED, now)
        assertEquals(3, items.size)
        assertEquals("Peers 0/2 online, offline", items[0].text)
        assertEquals(Severity.CRITICAL, items[0].severity)
        assertEquals(2, items.count { it.text.endsWith("offline") && it.severity == Severity.WARN })

        val quiet = ThingState(
            connector = ConnectorInfo(available = true, health = "healthy", nodes = listOf(ConnectorNode("a", online = true))),
        )
        assertTrue(attentionItems(quiet, ConnectionStatus.CONNECTED, now).isEmpty())

        val withAlert = quiet.copy(
            notificationHistory = listOf(NotifHistoryItem("Chrome", "Instagram", false, 0.0)),
        )
        val alertItems = attentionItems(withAlert, ConnectionStatus.CONNECTED, now)
        assertEquals(1, alertItems.size)
        assertEquals("Chrome: Instagram", alertItems[0].text)
    }

    @Test
    fun burnEstimateUsesRecentSnapshots() {
        val history = listOf(
            com.thething.app.model.QuotaSnapshot(ts = (now - 24 * 3600_000L) / 1000.0, values = mapOf("Gemini/Weekly" to 60f)),
            com.thething.app.model.QuotaSnapshot(ts = (now - 12 * 3600_000L) / 1000.0, values = mapOf("Gemini/Weekly" to 48f)),
            com.thething.app.model.QuotaSnapshot(ts = now / 1000.0, values = mapOf("Gemini/Weekly" to 36f)),
        )
        val quota = sampleQuota(48, 0).copy(history = history)
        val burns = burnEstimates(quota, now)
        assertEquals(1, burns.size)
        val burn = burns[0]
        assertEquals("Gemini", burn.group)
        assertEquals(48, burn.percentLeft)
        assertNotNull(burn.ratePerDay)
        assertEquals(24f, burn.ratePerDay!!, 0.5f)
        assertEquals(48f, burn.hoursToEmpty!!, 1f)
    }

    @Test
    fun debugStatesCoverEdgeCases() {
        val base = ThingState(
            media = MediaInfo(playing = true, artist = "A", title = "B"),
            notificationHistory = listOf(NotifHistoryItem("App", "Msg", false, 0.0)),
        )
        assertEquals(0, debugDashboardState(base, "exhausted").quota.lowest?.percentLeft)
        assertTrue(debugDashboardState(base, "zero").notificationHistory.isEmpty())
        assertEquals("offline", debugDashboardState(base, "offline").connector.health)
        assertTrue(debugDashboardState(base, "longtitle").media.title!!.contains("Very Long"))
        assertFalse(debugDashboardState(base, "missing").quota.available)
        assertNull(debugDashboardState(base, "missing").weather)
    }

    private fun sampleQuota(geminiWeekly: Int, claudeWeekly: Int): QuotaInfo {
        val groups = listOf(
            QuotaGroup(
                "Gemini",
                listOf(
                    QuotaLimit("Weekly", geminiWeekly, "2026-12-27T07:24:09Z", "weekly"),
                    QuotaLimit("5-hour", 90, "2026-12-24T20:27:41Z", "5h"),
                ),
            ),
            QuotaGroup(
                "Claude and GPT",
                listOf(QuotaLimit("Weekly", claudeWeekly, "2026-12-25T17:07:54Z", "weekly")),
            ),
        )
        val lowest = minOf(geminiWeekly, claudeWeekly)
        return QuotaInfo(
            available = true,
            groups = groups,
            lowest = QuotaLowest(lowest, if (geminiWeekly <= claudeWeekly) "Gemini" else "Claude and GPT", "Weekly"),
        )
    }
}
