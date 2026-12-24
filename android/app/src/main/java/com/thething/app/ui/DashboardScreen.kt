package com.thething.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.thething.app.model.ConnectionStatus
import com.thething.app.model.QuotaInfo
import com.thething.app.model.ThingState
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

private val DashBg = Color(0xFF0D0F14)
private val DashCard = Color(0xFF151A24)
private val DashTrack = Color(0xFF242B3A)
private val DashBorder = Color(0xFF2A3344)
private val DashText = Color(0xFFF1F5F9)
private val DashSoft = Color(0xFFC3CDDB)
private val DashMuted = Color(0xFF9AA6B8)
private val DashBlue = Color(0xFF60A5FA)
private val DashAmber = Color(0xFFFBBF24)
private val DashRed = Color(0xFFF87171)

private val DashSeriesColors = listOf(
    Color(0xFF60A5FA),
    Color(0xFFFBBF24),
    Color(0xFF34D399),
    Color(0xFFA78BFA),
    Color(0xFFF472B6),
)

/** One sans-serif font with tabular numbers everywhere on the desk page. */
@Composable
private fun DashText(
    text: String,
    size: Int,
    color: Color = DashText,
    weight: FontWeight = FontWeight.Normal,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
    overflow: TextOverflow = TextOverflow.Ellipsis,
    textAlign: TextAlign? = null,
) {
    Text(
        text = text,
        modifier = modifier,
        maxLines = maxLines,
        overflow = overflow,
        textAlign = textAlign,
        style = TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontSize = size.sp,
            lineHeight = (size * 1.28f).sp,
            fontWeight = weight,
            color = color,
            fontFeatureSettings = "tnum",
        ),
    )
}

private fun severityColor(severity: Severity): Color = when (severity) {
    Severity.WARN -> DashAmber
    Severity.CRITICAL -> DashRed
    Severity.NORMAL -> DashBlue
    Severity.MUTED -> DashMuted
}

private fun quotaBarColor(percentLeft: Int): Color = when {
    percentLeft <= DashThresholds.QUOTA_EXHAUSTED -> DashRed
    percentLeft <= DashThresholds.QUOTA_LEFT_WARN -> DashAmber
    else -> DashBlue
}

/**
 * Swipe-left Desk page (landscape 3 equal columns, full height).
 * Quota is clickable and opens the weekly depletion graph with burn estimates.
 */
@Composable
fun DeskDashboard(
    state: ThingState,
    connection: ConnectionStatus,
    accentColor: Color,
    isLandscape: Boolean,
    onSendCommand: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(30_000L)
        }
    }
    val clock = remember(nowMs) {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(nowMs))
    }
    val testMode = DebugControls.dashboardTest
    val displayState = remember(state, testMode) { debugDashboardState(state, testMode) }
    val displayConnection = if (testMode == "offline") ConnectionStatus.DISCONNECTED else connection
    var showQuotaGraph by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(DashBg)
            .pointerInput(Unit) { detectTapGestures { } },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            DashboardHeader(displayState, clock)
            if (isLandscape) {
                Row(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    QuotaCard(
                        quota = displayState.quota,
                        nowMs = nowMs,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        onOpenGraph = { showQuotaGraph = true },
                    )
                    Column(
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        val attention = attentionItems(displayState, displayConnection, nowMs)
                        if (attention.isNotEmpty()) {
                            NeedsAttentionCard(
                                items = attention,
                                modifier = Modifier.weight(1.1f).fillMaxWidth(),
                            )
                        }
                        AgentCard(
                            state = displayState,
                            modifier = Modifier.weight(1.25f).fillMaxWidth(),
                        )
                        LaptopCard(
                            state = displayState,
                            modifier = Modifier.weight(1.65f).fillMaxWidth(),
                        )
                    }
                    Column(
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        MediaCard(
                            state = displayState,
                            accentColor = accentColor,
                            onSendCommand = onSendCommand,
                            modifier = Modifier.weight(1.25f).fillMaxWidth(),
                        )
                        WaterCard(
                            state = displayState,
                            modifier = Modifier.weight(1.05f).fillMaxWidth(),
                        )
                        YouCard(
                            state = displayState,
                            modifier = Modifier.weight(0.9f).fillMaxWidth(),
                        )
                    }
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val attention = attentionItems(displayState, displayConnection, nowMs)
                    if (attention.isNotEmpty()) {
                        NeedsAttentionCard(items = attention, modifier = Modifier.fillMaxWidth())
                    }
                    AgentCard(state = displayState, modifier = Modifier.fillMaxWidth())
                    LaptopCard(state = displayState, modifier = Modifier.fillMaxWidth())
                    QuotaCard(
                        quota = displayState.quota,
                        nowMs = nowMs,
                        modifier = Modifier.fillMaxWidth(),
                        fillHeight = false,
                        onOpenGraph = { showQuotaGraph = true },
                    )
                    MediaCard(
                        state = displayState,
                        accentColor = accentColor,
                        onSendCommand = onSendCommand,
                        modifier = Modifier.fillMaxWidth(),
                        fillHeight = false,
                    )
                    WaterCard(state = displayState, modifier = Modifier.fillMaxWidth(), fillHeight = false)
                    YouCard(state = displayState, modifier = Modifier.fillMaxWidth(), fillHeight = false)
                }
            }
        }

        if (showQuotaGraph) {
            QuotaGraphOverlay(
                quota = displayState.quota,
                nowMs = nowMs,
                onClose = { showQuotaGraph = false },
            )
        }
    }
}

@Composable
private fun DashboardHeader(state: ThingState, clock: String) {
    val weather = state.weather?.let { w ->
        val temp = w.tempC?.let { "$it°" } ?: ""
        val cond = w.condition.lowercase(Locale.ENGLISH)
        val city = w.city?.takeIf { it.isNotBlank() }?.let { ", $it" } ?: ""
        "$temp $cond$city".trim()
    } ?: "No weather"
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DashText(
            text = "Desk",
            size = 20,
            weight = FontWeight.Bold,
            modifier = Modifier.weight(1f),
        )
        DashText(
            text = weather,
            size = 13,
            color = DashMuted,
            modifier = Modifier.weight(1f),
            textAlign = TextAlign.Center,
        )
        DashText(
            text = clock,
            size = 20,
            weight = FontWeight.Bold,
            modifier = Modifier.weight(1f),
            textAlign = TextAlign.End,
        )
    }
}

@Composable
private fun DashCard(
    title: String,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(DashCard)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        DashText(
            text = title,
            size = 12,
            color = DashMuted,
            weight = FontWeight.Bold,
        )
        content()
    }
}

@Composable
private fun DashBar(fraction: Float, color: Color, heightDp: Int = 6) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(heightDp.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(DashTrack),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(fraction.coerceIn(0f, 1f))
                .height(heightDp.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(color),
        )
    }
}

@Composable
private fun StatBar(
    label: String,
    value: String,
    fraction: Float,
    color: Color,
    valueColor: Color = DashText,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DashText(
                text = label,
                size = 11,
                color = DashSoft,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            DashText(
                text = value,
                size = 11,
                color = valueColor,
                weight = FontWeight.Bold,
            )
        }
        DashBar(fraction, color)
    }
}

@Composable
private fun QuotaCard(
    quota: QuotaInfo,
    nowMs: Long,
    modifier: Modifier = Modifier,
    fillHeight: Boolean = true,
    onOpenGraph: () -> Unit,
) {
    val advice = quotaAdvice(quota, nowMs)
    DashCard(
        title = "Antigravity quota",
        modifier = modifier,
        onClick = onOpenGraph,
    ) {
        if (!quota.available || quota.groups.isEmpty()) {
            DashText(
                text = advice.label,
                size = 22,
                weight = FontWeight.Bold,
                color = DashMuted,
                maxLines = 2,
            )
            DashText(
                text = advice.detail,
                size = 11,
                color = DashSoft,
                maxLines = 2,
            )
        } else {
            DashText(
                text = advice.label,
                size = 22,
                weight = FontWeight.Bold,
                color = severityColor(advice.severity),
                maxLines = 2,
            )
            DashText(
                text = advice.detail,
                size = 11,
                color = DashSoft,
                maxLines = 2,
            )
            Spacer(Modifier.height(2.dp))
            quota.groups.forEach { group ->
                DashText(
                    text = group.name,
                    size = 13,
                    weight = FontWeight.Bold,
                    color = DashText,
                )
                group.limits.forEach { limit ->
                    val reset = formatReset(limit.resetsAt, nowMs)
                    val label = if (reset != null) "${limit.label}, resets $reset" else limit.label
                    val pctColor = when {
                        limit.percentLeft <= 0 -> DashRed
                        limit.percentLeft <= DashThresholds.QUOTA_LEFT_WARN -> DashAmber
                        else -> DashText
                    }
                    StatBar(
                        label = label,
                        value = "${limit.percentLeft}% left",
                        fraction = limit.percentLeft / 100f,
                        color = quotaBarColor(limit.percentLeft),
                        valueColor = pctColor,
                    )
                }
            }
        }
        if (fillHeight) Spacer(Modifier.weight(1f)) else Spacer(Modifier.height(2.dp))
        DashText(
            text = "Tap for depletion graph ›",
            size = 11,
            color = DashMuted,
        )
    }
}

@Composable
private fun NeedsAttentionCard(
    items: List<AttentionItem>,
    modifier: Modifier = Modifier,
    // There is no sync command in the daemon yet, so this stays null and the button is hidden.
    onSyncNow: (() -> Unit)? = null,
) {
    DashCard(title = "Needs attention (${items.size})", modifier = modifier) {
        Column(
            modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items.forEach { item ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(severityColor(item.severity)),
                    )
                    DashText(
                        text = item.text,
                        size = 11,
                        color = DashText,
                        weight = if (item.severity == Severity.CRITICAL) FontWeight.Bold else FontWeight.Normal,
                        maxLines = 1,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
        if (onSyncNow != null) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(DashBlue)
                    .clickable(onClick = onSyncNow),
            ) {
                DashText(text = "Sync now", size = 14, weight = FontWeight.Bold, color = Color(0xFF0B1220))
            }
        }
    }
}

@Composable
private fun AgentCard(state: ThingState, modifier: Modifier = Modifier) {
    val ag = state.antigravity
    val stateLabel = when (ag.state) {
        "approval_needed" -> "Approval needed"
        "working" -> "Working"
        else -> "Idle"
    }
    val stateColor = if (ag.state == "approval_needed") DashAmber else DashText
    val source = when (ag.source.lowercase()) {
        "codex" -> "Codex"
        "freebuff" -> "Freebuff"
        else -> "Antigravity"
    }
    val sessionWord = if (ag.activeSessions == 1) "session" else "sessions"
    val s = state.senses
    val title = if (state.approvals.count > 0) {
        "AI agent · ${state.approvals.count} approval"
    } else "AI agent"
    DashCard(title = title, modifier = modifier) {
        DashText(
            text = stateLabel,
            size = 20,
            weight = FontWeight.Bold,
            color = stateColor,
        )
        DashText(
            text = "$source, ${ag.activeSessions} $sessionWord",
            size = 11,
            color = DashSoft,
        )
        DashText(
            text = "Today: ${formatDuration(s.sessionMinutes)}, ${s.commitsToday} commits, ${s.buildFailStreak} failed builds",
            size = 10,
            color = DashMuted,
            maxLines = 1,
        )
    }
}

@Composable
private fun LaptopCard(state: ThingState, modifier: Modifier = Modifier) {
    val sys = state.system
    val tel = state.telemetry
    DashCard(title = "Laptop", modifier = modifier) {
        val ram = sys.ramPercent
        val ramFree = tel.ramAvailableMb?.let { " (${formatMb(it)} free)" } ?: ""
        val ramColor = when {
            ram >= DashThresholds.RAM_USED_CRIT -> DashRed
            ram >= DashThresholds.RAM_USED_WARN -> DashAmber
            else -> DashBlue
        }
        StatBar(
            label = "RAM$ramFree",
            value = "${ram.roundToInt()}%",
            fraction = ram / 100f,
            color = ramColor,
        )
        val disk = tel.diskPercent
        val diskColor = when {
            disk >= DashThresholds.DISK_USED_CRIT -> DashRed
            disk >= DashThresholds.DISK_USED_WARN -> DashAmber
            else -> DashBlue
        }
        StatBar(
            label = "Disk used",
            value = "${disk.roundToInt()}%",
            fraction = disk / 100f,
            color = diskColor,
        )
        val batt = sys.batteryPercent
        val battColor = when {
            batt == null -> DashMuted
            batt <= DashThresholds.BATTERY_CRIT -> DashRed
            batt <= DashThresholds.BATTERY_LOW_WARN -> DashAmber
            else -> DashBlue
        }
        StatBar(
            label = if (sys.batteryPlugged) "Battery (plugged in)" else "Battery",
            value = batt?.let { "$it%" } ?: "--",
            fraction = (batt ?: 0) / 100f,
            color = battColor,
        )
        val cpu = sys.cpuPercent
        val temp = tel.cpuTempC?.let { ", ${it.roundToInt()}°C" } ?: ""
        val cpuColor = when {
            cpu >= DashThresholds.CPU_USED_CRIT -> DashRed
            cpu >= DashThresholds.CPU_USED_WARN -> DashAmber
            else -> DashBlue
        }
        StatBar(
            label = "CPU$temp",
            value = "${cpu.roundToInt()}%",
            fraction = cpu / 100f,
            color = cpuColor,
        )
    }
}

@Composable
private fun MediaCard(
    state: ThingState,
    accentColor: Color,
    onSendCommand: (String) -> Unit,
    modifier: Modifier = Modifier,
    fillHeight: Boolean = true,
) {
    val media = state.media
    val artist = cleanMediaTitle(media.artist)
    val title = cleanMediaTitle(media.title)
    val track = listOf(artist, title).filter { it.isNotBlank() }.joinToString(" - ")
    DashCard(title = "Media", modifier = modifier) {
        DashText(
            text = when {
                track.isNotBlank() -> track
                media.playing -> "Playing"
                else -> "Nothing playing"
            },
            size = 13,
            weight = if (track.isNotBlank()) FontWeight.Bold else FontWeight.Normal,
            color = if (track.isNotBlank()) DashText else DashMuted,
            maxLines = 2,
        )
        if (fillHeight) Spacer(Modifier.weight(1f)) else Spacer(Modifier.height(2.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            MediaButton(
                icon = Icons.Default.SkipPrevious,
                label = "Previous",
                background = DashTrack,
                tint = DashText,
                modifier = Modifier.weight(1f),
                onClick = { onSendCommand("""{"cmd":"media","action":"previous"}""") },
            )
            MediaButton(
                icon = if (media.playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                label = "Play or pause",
                background = accentColor,
                tint = Color(0xFF0D0F14),
                modifier = Modifier.weight(1f),
                onClick = { onSendCommand("""{"cmd":"media","action":"play_pause"}""") },
            )
            MediaButton(
                icon = Icons.Default.SkipNext,
                label = "Next",
                background = DashTrack,
                tint = DashText,
                modifier = Modifier.weight(1f),
                onClick = { onSendCommand("""{"cmd":"media","action":"next"}""") },
            )
        }
    }
}

@Composable
private fun MediaButton(
    icon: ImageVector,
    label: String,
    background: Color,
    tint: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(background)
            .clickable(onClick = onClick),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = tint,
            modifier = Modifier.size(22.dp),
        )
    }
}

@Composable
private fun WaterCard(state: ThingState, modifier: Modifier = Modifier, fillHeight: Boolean = true) {
    val h = state.hydration
    val total = max(1, h.totalToday)
    val done = h.completedToday.coerceIn(0, total)
    val toGo = (total - done).coerceAtLeast(0)
    val goalMet = h.enabled && h.totalToday > 0 && done >= total
    val headline = when {
        !h.enabled -> "Reminders off"
        h.active -> "Drink now"
        goalMet -> "Next reminder tomorrow"
        h.nextSlot != null -> "Next at ${h.nextSlot}"
        else -> "No reminder scheduled"
    }
    DashCard(title = "Water", modifier = modifier) {
        DashText(
            text = headline,
            size = 16,
            weight = FontWeight.Bold,
            color = if (h.active) DashBlue else DashText,
            maxLines = 2,
        )
        if (fillHeight) Spacer(Modifier.weight(1f)) else Spacer(Modifier.height(2.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DashText(
                text = if (h.enabled) "$done of $total glasses" else "Hydration is off",
                size = 11,
                color = DashSoft,
            )
            if (h.enabled) {
                DashText(
                    text = if (toGo == 0) "All done" else "$toGo to go",
                    size = 10,
                    color = DashSoft,
                    weight = FontWeight.Bold,
                )
            }
        }
        if (h.enabled) {
            DashBar(done.toFloat() / total.toFloat(), DashBlue)
        }
    }
}

@Composable
private fun YouCard(state: ThingState, modifier: Modifier = Modifier, fillHeight: Boolean = true) {
    val p = state.presence
    val stateLabel = p.state.replaceFirstChar { it.uppercase(Locale.ENGLISH) }
    val camera = if (p.cameraActive) "camera on" else "camera off"
    DashCard(title = "You", modifier = modifier) {
        DashText(
            text = when (p.state) {
                "unknown", "unavailable" -> "Presence unknown"
                else -> "$stateLabel, $camera"
            },
            size = 14,
            weight = FontWeight.Bold,
            color = DashText,
            maxLines = 2,
        )
        if (fillHeight) Spacer(Modifier.weight(1f)) else Spacer(Modifier.height(2.dp))
        DashText(
            text = "${formatDuration(p.today.recognizedMinutes.toFloat())} at desk, ${p.today.sessions} stretches",
            size = 11,
            color = DashSoft,
            maxLines = 2,
        )
    }
}

@Composable
private fun QuotaGraphOverlay(
    quota: QuotaInfo,
    nowMs: Long,
    onClose: () -> Unit,
) {
    val burns = remember(quota, nowMs) { burnEstimates(quota, nowMs) }
    val history = remember(quota) {
        quota.history.filter { it.ts > 0.0 && it.values.isNotEmpty() }.sortedBy { it.ts }
    }
    val seriesKeys = remember(history) {
        history.flatMap { it.values.keys }.distinct().sorted()
    }
    val seriesColors = remember(seriesKeys) {
        seriesKeys.mapIndexed { i, key -> key to DashSeriesColors[i % DashSeriesColors.size] }.toMap()
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.7f))
            .pointerInput(Unit) { detectTapGestures { onClose() } }
            .padding(20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(16.dp))
                .background(DashCard)
                .border(1.dp, DashBorder, RoundedCornerShape(16.dp))
                .pointerInput(Unit) { detectTapGestures { } }
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    DashText(text = "Quota depletion", size = 20, weight = FontWeight.Bold)
                    DashText(
                        text = "Weekly allowance left · snapshots every 5 minutes",
                        size = 12,
                        color = DashMuted,
                    )
                }
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(DashTrack)
                        .clickable(onClick = onClose),
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close graph",
                        tint = DashText,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            if (burns.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    burns.forEach { burn ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            val col = seriesColors[burn.seriesKey] ?: DashBlue
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(col),
                            )
                            val reset = quota.groups
                                .firstOrNull { it.name == burn.group }
                                ?.limits
                                ?.firstOrNull { it.label == "Weekly" }
                                ?.resetsAt
                                ?.let { formatReset(it, nowMs) }
                            val burnText = when {
                                burn.percentLeft <= 0 -> "empty now" + (reset?.let { ", resets $it" } ?: "")
                                burn.ratePerDay == null -> "no burn in last 24h"
                                burn.hoursToEmpty != null -> {
                                    val rate = (burn.ratePerDay * 10f).toInt() / 10f
                                    val t = burn.hoursToEmpty
                                    val empty = if (t >= 24f) {
                                        "empty in ${(t / 24f).toInt()}d ${(t % 24f).toInt()}h"
                                    } else {
                                        "empty in ${t.toInt()}h"
                                    }
                                    "${rate}%/day · $empty"
                                }
                                else -> "${(burn.ratePerDay * 10f).toInt() / 10f}%/day"
                            }
                            DashText(
                                text = "${burn.group}: ${burn.percentLeft}% left · $burnText",
                                size = 13,
                                color = DashSoft,
                                maxLines = 1,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            if (history.size < 2 || seriesKeys.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    DashText(
                        text = "No history yet. Snapshots are saved every 5 minutes.",
                        size = 14,
                        color = DashMuted,
                        maxLines = 2,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                val xMin = history.first().ts * 1000.0
                val xMax = history.last().ts * 1000.0
                val span = (xMax - xMin).coerceAtLeast(60_000.0)
                Canvas(
                    modifier = Modifier.fillMaxWidth().weight(1f).padding(top = 4.dp),
                ) {
                    val leftPad = 40.dp.toPx()
                    val rightPad = 10.dp.toPx()
                    val topPad = 6.dp.toPx()
                    val bottomPad = 6.dp.toPx()
                    val chartW = (size.width - leftPad - rightPad).coerceAtLeast(1f)
                    val chartH = (size.height - topPad - bottomPad).coerceAtLeast(1f)
                    fun xFor(tsMs: Double): Float =
                        leftPad + (((tsMs - xMin) / span).toFloat().coerceIn(0f, 1f)) * chartW
                    fun yFor(v: Float): Float =
                        topPad + (1f - (v / 100f).coerceIn(0f, 1f)) * chartH

                    val paint = android.graphics.Paint().apply {
                        isAntiAlias = true
                        textSize = 10.sp.toPx()
                        color = DashMuted.toArgb()
                        fontFeatureSettings = "tnum"
                    }
                    listOf(100, 75, 50, 25, 0).forEach { v ->
                        val y = yFor(v.toFloat())
                        drawLine(
                            color = DashBorder,
                            start = Offset(leftPad, y),
                            end = Offset(size.width - rightPad, y),
                            strokeWidth = 1.dp.toPx(),
                        )
                        drawContext.canvas.nativeCanvas.drawText(
                            "$v%",
                            2.dp.toPx(),
                            y + 3.dp.toPx(),
                            paint,
                        )
                    }
                    seriesKeys.forEach { key ->
                        val col = seriesColors[key] ?: DashBlue
                        val pts = history
                            .filter { it.values.containsKey(key) }
                            .map { it.ts * 1000.0 to it.values.getValue(key) }
                        if (pts.isEmpty()) return@forEach
                        if (pts.size == 1) {
                            drawCircle(
                                color = col,
                                radius = 4.dp.toPx(),
                                center = Offset(xFor(pts[0].first), yFor(pts[0].second)),
                            )
                        } else {
                            val path = Path()
                            pts.forEachIndexed { i, (ts, v) ->
                                val x = xFor(ts)
                                val y = yFor(v)
                                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                            }
                            drawPath(
                                path = path,
                                color = col,
                                style = Stroke(
                                    width = 2.5.dp.toPx(),
                                    cap = StrokeCap.Round,
                                    join = StrokeJoin.Round,
                                ),
                            )
                            val last = pts.last()
                            drawCircle(
                                color = col,
                                radius = 4.dp.toPx(),
                                center = Offset(xFor(last.first), yFor(last.second)),
                            )
                        }
                    }
                }
                val fmt = remember { SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()) }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    DashText(
                        text = fmt.format(Date((history.first().ts * 1000.0).toLong())),
                        size = 11,
                        color = DashMuted,
                    )
                    DashText(text = "now", size = 11, color = DashMuted)
                }
            }
        }
    }
}
