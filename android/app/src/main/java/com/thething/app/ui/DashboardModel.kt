package com.thething.app.ui

import com.thething.app.model.ConnectionStatus
import com.thething.app.model.ConnectorNode
import com.thething.app.model.MediaInfo
import com.thething.app.model.NotifHistoryItem
import com.thething.app.model.QuotaGroup
import com.thething.app.model.QuotaLimit
import com.thething.app.model.QuotaLowest
import com.thething.app.model.ThingState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.roundToInt

/** All dashboard warning thresholds live here. */
object DashThresholds {
    const val DISK_USED_WARN = 85f
    const val DISK_USED_CRIT = 96f
    const val QUOTA_LEFT_WARN = 25f
    const val QUOTA_EXHAUSTED = 0f
    const val BATTERY_LOW_WARN = 20f
    const val BATTERY_CRIT = 5f
    const val RAM_USED_WARN = 80f
    const val RAM_USED_CRIT = 95f
    const val CPU_USED_WARN = 80f
    const val CPU_USED_CRIT = 95f
}

enum class Severity { NORMAL, WARN, CRITICAL, MUTED }

data class QuotaAdvice(
    val label: String,
    val detail: String,
    val severity: Severity,
)

data class AttentionItem(
    val text: String,
    val severity: Severity,
)

data class BurnEstimate(
    val seriesKey: String,
    val group: String,
    val percentLeft: Int,
    val ratePerDay: Float?,
    val hoursToEmpty: Float?,
)

/** 296 -> "4h 56m", 23 -> "23m". */
fun formatDuration(minutes: Float): String {
    val total = minutes.roundToInt().coerceAtLeast(0)
    val h = total / 60
    val m = total % 60
    return when {
        h <= 0 -> "${m}m"
        m == 0 -> "${h}h"
        else -> "${h}h ${m}m"
    }
}

/** 7931 -> "7.7 GB", 512 -> "512 MB". */
fun formatMb(mb: Int?): String {
    if (mb == null || mb < 0) return "--"
    return if (mb >= 1024) {
        val gb = mb / 1024f
        "${(gb * 10f).roundToInt() / 10f} GB"
    } else {
        "$mb MB"
    }
}

/** Strips leading "- " and unread counts like "(8)" from media labels. */
fun cleanMediaTitle(raw: String?): String {
    var s = raw?.trim().orEmpty()
    while (s.startsWith("-")) s = s.removePrefix("-").trim()
    s = s.replace(Regex("^\\(\\d+\\)\\s*"), "").trim()
    while (s.startsWith("-")) s = s.removePrefix("-").trim()
    return s
}

fun formatReset(iso: String?, nowMs: Long): String? {
    if (iso.isNullOrBlank()) return null
    return try {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val target = fmt.parse(iso)?.time ?: return null
        val sec = (target - nowMs) / 1000L
        when {
            sec <= 0L -> "now"
            sec < 3600L -> "in ${(sec + 59L) / 60L}m"
            sec < 86400L -> "in ${sec / 3600L}h ${(sec % 3600L) / 60L}m"
            else -> "in ${sec / 86400L}d ${(sec % 86400L) / 3600L}h"
        }
    } catch (_: Exception) {
        null
    }
}

private fun groupWeekly(group: QuotaGroup): QuotaLimit? =
    group.limits.firstOrNull { it.label == "Weekly" }

private fun groupAvailability(group: QuotaGroup): Int {
    val weekly = groupWeekly(group)
    return weekly?.percentLeft ?: group.limits.minOfOrNull { it.percentLeft } ?: 100
}

/** True when the weekly allowance is gone (or every limit is gone). */
fun quotaGroupExhausted(group: QuotaGroup): Boolean {
    val weekly = groupWeekly(group)
    return if (weekly != null) {
        weekly.percentLeft <= 0
    } else {
        group.limits.isNotEmpty() && group.limits.all { it.percentLeft <= 0 }
    }
}

fun quotaAdvice(quota: com.thething.app.model.QuotaInfo, nowMs: Long = System.currentTimeMillis()): QuotaAdvice {
    if (!quota.available || quota.groups.isEmpty()) {
        return QuotaAdvice(
            label = "Quota unavailable",
            detail = "Sign in to agy or check that it is installed.",
            severity = Severity.MUTED,
        )
    }
    val best = quota.groups.maxByOrNull { groupAvailability(it) }
        ?: return QuotaAdvice("Quota unavailable", "No limits reported.", Severity.MUTED)
    val bestLeft = groupAvailability(best)
    if (bestLeft <= 0) {
        val resets = quota.groups
            .flatMap { g -> g.limits.filter { it.percentLeft <= 0 }.map { g.name to it } }
            .mapNotNull { (name, limit) ->
                formatReset(limit.resetsAt, nowMs)?.let { Triple(name, limit.label, it) }
            }
            .minByOrNull { resetSeconds(it.third) }
        val detail = if (resets != null) {
            "Next reset: ${resets.first} ${resets.second} ${resets.third}."
        } else {
            "Wait for the next reset or top up credits."
        }
        return QuotaAdvice(label = "All models used up", detail = detail, severity = Severity.CRITICAL)
    }
    val weekly = groupWeekly(best)
    val reset = weekly?.resetsAt?.let { formatReset(it, nowMs) }
    val detail = buildString {
        append("${best.name} has the most weekly allowance left")
        if (reset != null) append(" (resets $reset)")
        append(".")
    }
    return QuotaAdvice(
        label = "Use ${best.name}",
        detail = detail,
        severity = if (bestLeft <= DashThresholds.QUOTA_LEFT_WARN) Severity.WARN else Severity.NORMAL,
    )
}

private fun resetSeconds(resetText: String): Long {
    val m = Regex("in (?:(\\d+)d )?(?:(\\d+)h )?(?:(\\d+)m)").find(resetText) ?: return Long.MAX_VALUE
    val d = m.groupValues[1].toLongOrNull() ?: 0
    val h = m.groupValues[2].toLongOrNull() ?: 0
    val min = m.groupValues[3].toLongOrNull() ?: 0
    return d * 86400 + h * 3600 + min * 60
}

/**
 * Everything that needs a look: sync problems, exhausted quotas, then recent alerts.
 * The card title count is exactly this list's size.
 */
fun attentionItems(
    state: ThingState,
    connection: ConnectionStatus,
    nowMs: Long = System.currentTimeMillis(),
): List<AttentionItem> {
    val items = mutableListOf<AttentionItem>()
    val c = state.connector
    if (connection != ConnectionStatus.CONNECTED) {
        items += AttentionItem("Laptop bridge disconnected", Severity.CRITICAL)
    } else if (!c.available || c.nodes.isEmpty()) {
        items += AttentionItem("Peers unavailable", Severity.WARN)
    } else if (c.health != "healthy") {
        val online = c.nodes.count { it.online }
        val health = c.health.replace('_', ' ')
        items += AttentionItem(
            "Peers $online/${c.nodes.size} online, $health",
            if (c.health == "offline") Severity.CRITICAL else Severity.WARN,
        )
        c.nodes.filter { !it.online }.forEach { node ->
            val label = node.label.ifBlank { node.name }.ifBlank { "Peer" }
            items += AttentionItem("$label offline", Severity.WARN)
        }
    }
    state.quota.groups.forEach { group ->
        if (quotaGroupExhausted(group)) {
            items += AttentionItem("${group.name} quota used up", Severity.CRITICAL)
        }
    }
    state.notificationHistory.forEach { item ->
        val label = listOf(item.app, item.summary)
            .filter { it.isNotBlank() }
            .joinToString(": ")
            .ifBlank { "Alert" }
        items += AttentionItem(label, Severity.NORMAL)
    }
    return items
}

/** Linear burn rate over the last 24 h of weekly snapshots, per group. */
fun burnEstimates(quota: com.thething.app.model.QuotaInfo, nowMs: Long): List<BurnEstimate> {
    if (!quota.available) return emptyList()
    val history = quota.history
        .filter { it.ts > 0.0 && it.values.isNotEmpty() }
        .sortedBy { it.ts }
    val keys = linkedSetOf<String>()
    history.forEach { snap -> keys += snap.values.keys }
    if (keys.isEmpty()) return emptyList()
    val cutoffMs = nowMs - 24 * 3600_000L
    return keys.map { key ->
        val group = key.substringBefore("/Weekly")
        val currentGroup = quota.groups.firstOrNull { it.name == group }
        val currentLeft = currentGroup?.let { groupWeekly(it)?.percentLeft }
            ?: history.lastOrNull { it.values.containsKey(key) }?.values?.get(key)?.roundToInt() ?: 0
        val points = history
            .filter { it.values.containsKey(key) }
            .map { it.ts * 1000.0 to it.values.getValue(key) }
        val window = points.filter { it.first >= cutoffMs }.let { if (it.size >= 2) it else points }
        var ratePerDay: Float? = null
        if (window.size >= 2) {
            val t0 = window.first().first
            val xs = window.map { (it.first - t0) / 3600_000.0 }
            val ys = window.map { it.second.toDouble() }
            val n = xs.size.toDouble()
            val meanX = xs.sum() / n
            val meanY = ys.sum() / n
            var num = 0.0
            var den = 0.0
            for (i in xs.indices) {
                num += (xs[i] - meanX) * (ys[i] - meanY)
                den += (xs[i] - meanX) * (xs[i] - meanX)
            }
            if (den > 1e-9) {
                val slopePerHour = num / den
                val rate = (-slopePerHour * 24.0).toFloat()
                if (rate > 0.05f) ratePerDay = rate
            }
        }
        val hoursToEmpty = ratePerDay?.takeIf { it > 0f && currentLeft > 0 }?.let {
            currentLeft / (it / 24f)
        }
        BurnEstimate(key, group, currentLeft, ratePerDay, hoursToEmpty)
    }
}

/** Debug-only synthetic states for the screenshot checks. */
fun debugDashboardState(state: ThingState, mode: String?): ThingState {
    if (mode == null) return state
    val geminiReset = "2026-12-27T07:24:09Z"
    val claudeReset = "2026-12-25T17:07:54Z"
    val fiveHourReset = "2026-12-24T20:27:41Z"
    return when (mode) {
        "exhausted" -> state.copy(
            quota = state.quota.copy(
                available = true,
                groups = listOf(
                    QuotaGroup(
                        "Gemini",
                        listOf(
                            QuotaLimit("Weekly", 0, geminiReset, "weekly"),
                            QuotaLimit("5-hour", 0, fiveHourReset, "5h"),
                        ),
                    ),
                    QuotaGroup(
                        "Claude and GPT",
                        listOf(QuotaLimit("Weekly", 0, claudeReset, "weekly")),
                    ),
                ),
                lowest = QuotaLowest(0, "Gemini", "Weekly"),
            ),
            notificationHistory = emptyList(),
        )
        "offline" -> state.copy(
            connector = state.connector.copy(
                available = true,
                health = "offline",
                onlineCount = 0,
                nodes = listOf(
                    ConnectorNode("linux", "linux", "Linux", online = false, isMain = true),
                    ConnectorNode("windows", "windows", "Windows", online = false),
                ),
            ),
            notificationHistory = emptyList(),
        )
        "zero" -> state.copy(
            notificationHistory = emptyList(),
            notification = null,
            toast = null,
        )
        "longtitle" -> state.copy(
            media = MediaInfo(
                playing = true,
                player = "Chrome",
                artist = "- The Extremely Long Artist Name That Keeps Going And Going",
                title = "(8) - A Very Long Track Title About Rivers, Islands And Everything Else That Must Clip",
            ),
            notificationHistory = listOf(
                NotifHistoryItem(
                    app = "Google Chrome",
                    summary = "Instagram message from a friend with a very long preview that should fit",
                    isTeams = false,
                    ts = 0.0,
                ),
            ),
        )
        "history" -> {
            val baseSec = if (state.timestamp > 1_000_000.0) state.timestamp else System.currentTimeMillis() / 1000.0
            val snaps = (6 downTo 0).map { i ->
                val frac = i / 6f
                com.thething.app.model.QuotaSnapshot(
                    ts = baseSec - i * 4 * 3600.0,
                    values = mapOf(
                        "Gemini/Weekly" to (24f + 56f * frac),
                        "Claude and GPT/Weekly" to (0f + 60f * frac),
                    ),
                )
            }
            state.copy(
                quota = state.quota.copy(
                    available = true,
                    groups = listOf(
                        QuotaGroup(
                            "Gemini",
                            listOf(
                                QuotaLimit("Weekly", 24, geminiReset, "weekly"),
                                QuotaLimit("5-hour", 97, fiveHourReset, "5h"),
                            ),
                        ),
                        QuotaGroup(
                            "Claude and GPT",
                            listOf(QuotaLimit("Weekly", 0, claudeReset, "weekly")),
                        ),
                    ),
                    lowest = QuotaLowest(0, "Claude and GPT", "Weekly"),
                    history = snaps,
                ),
            )
        }
        "missing" -> ThingState(timestamp = state.timestamp)
        else -> state
    }
}
