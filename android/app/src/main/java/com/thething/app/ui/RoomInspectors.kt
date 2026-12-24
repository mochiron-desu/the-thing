package com.thething.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.thething.app.model.ConnectionStatus
import com.thething.app.model.ConnectorInfo
import com.thething.app.model.ConnectorNode
import com.thething.app.model.HydrationInfo
import com.thething.app.model.RecapInfo
import com.thething.app.model.ThingState
import kotlin.math.max
import kotlin.math.roundToInt

enum class InspectorKind {
    MESH,
    LAPTOP,
    NOTIFICATIONS,
    HYDRATION,
    RECAP,
}

@Composable
fun RoomInspectorOverlay(
    kind: InspectorKind,
    state: ThingState,
    cachedRecap: RecapInfo?,
    connection: ConnectionStatus,
    accentColor: Color,
    isLandscape: Boolean,
    onSendCommand: (String) -> Unit,
    onPlayGulp: () -> Unit,
    onDismiss: () -> Unit,
) {
    when (kind) {
        InspectorKind.MESH -> MeshInspectorPanel(
            connector = state.connector,
            nowTs = state.timestamp,
            connection = connection,
            isLandscape = isLandscape,
            onDismiss = onDismiss,
        )
        InspectorKind.LAPTOP -> LaptopVitalsPanel(
            state = state,
            connection = connection,
            accentColor = accentColor,
            isLandscape = isLandscape,
            onDismiss = onDismiss,
        )
        InspectorKind.NOTIFICATIONS -> NotificationsInspectorPanel(
            state = state,
            connection = connection,
            isLandscape = isLandscape,
            onDismissActive = { onSendCommand("""{"cmd":"dismiss_notif"}""") },
            onDismiss = onDismiss,
        )
        InspectorKind.HYDRATION -> HydrationInspectorPanel(
            hydration = state.hydration,
            connection = connection,
            isLandscape = isLandscape,
            onLogSip = {
                val cmd = if (state.hydration.active) "dismiss_water" else "log_water"
                onSendCommand("""{"cmd":"$cmd"}""")
                onPlayGulp()
            },
            onDismiss = onDismiss,
        )
        InspectorKind.RECAP -> AwayRecapPanel(
            recap = if (state.recap.active) state.recap else (cachedRecap ?: state.recap),
            isLandscape = isLandscape,
            onClearRecap = {
                onSendCommand("""{"cmd":"dismiss_recap"}""")
                onDismiss()
            },
            onDismiss = onDismiss,
        )
    }
}

@Composable
private fun InspectorFrame(
    title: String,
    badgeText: String,
    badgeColor: Color,
    isLandscape: Boolean,
    wideLandscape: Boolean = false,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val maxW = when {
        isLandscape && wideLandscape -> 575.dp
        isLandscape -> 410.dp
        else -> 340.dp
    }
    val maxH = if (isLandscape) 295.dp else 390.dp
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.24f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .padding(horizontal = 18.dp, vertical = 12.dp)
                .widthIn(max = maxW)
                .heightIn(max = maxH)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xF0101521))
                .border(1.dp, badgeColor.copy(alpha = 0.6f), RoundedCornerShape(16.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
                .padding(horizontal = 14.dp, vertical = 12.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = title,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        color = Color(0xFFF8FAFC),
                    )
                    StatusTag(text = badgeText, color = badgeColor)
                }
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Close",
                    tint = Color(0xFF94A3B8),
                    modifier = Modifier
                        .size(18.dp)
                        .clickable(onClick = onDismiss),
                )
            }
            content()
        }
    }
}

@Composable
private fun MeshInspectorPanel(
    connector: ConnectorInfo,
    nowTs: Double,
    connection: ConnectionStatus,
    isLandscape: Boolean,
    onDismiss: () -> Unit,
) {
    val effectiveHealth = when {
        connection != ConnectionStatus.CONNECTED -> "bridge_offline"
        !connector.enabled -> "disabled"
        !connector.available || connector.nodes.isEmpty() -> "unavailable"
        else -> connector.health
    }
    val (badgeLabel, badgeCol) = when (effectiveHealth) {
        "healthy" -> "${connector.onlineCount.coerceAtLeast(connector.nodes.count { it.online })}/${connector.nodes.size} ONLINE" to Color(0xFF22C55E)
        "out_of_sync" -> "OUT OF SYNC" to Color(0xFFF59E0B)
        "degraded" -> "${connector.nodes.count { it.online }}/${connector.nodes.size} DEGRADED" to Color(0xFFF97316)
        "offline" -> "0/${connector.nodes.size} OFFLINE" to Color(0xFFEF4444)
        "disabled" -> "DISABLED" to Color(0xFF64748B)
        "bridge_offline" -> "DISCONNECTED" to Color(0xFFEF4444)
        else -> "UNAVAILABLE" to Color(0xFF64748B)
    }

    InspectorFrame(
        title = "PEER MESH MONITOR",
        badgeText = badgeLabel,
        badgeColor = badgeCol,
        isLandscape = isLandscape,
        wideLandscape = true,
        onDismiss = onDismiss,
    ) {
        when (effectiveHealth) {
            "bridge_offline" -> InfoNotice("Laptop bridge is disconnected. Reconnect USB/ADB to inspect live peer nodes.")
            "disabled" -> InfoNotice("Telegram-Antigravity-Connector integration is disabled in config.yaml.")
            "unavailable" -> InfoNotice("Mesh telemetry unavailable. Local connector endpoint (127.0.0.1:8765) is not responding.")
            else -> {
                val activeMain = connector.nodes.firstOrNull { it.isMain }?.name ?: connector.activeNode ?: "none"
                val healthSummary = when (effectiveHealth) {
                    "healthy" -> "All nodes connected & synchronized"
                    "out_of_sync" -> "Connected, state sync drift detected"
                    "degraded" -> "Partial mesh: peer node unreachable"
                    else -> "All mesh nodes unreachable"
                }
                Text(
                    text = "$healthSummary  •  Main: $activeMain",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = Color(0xFF94A3B8),
                )
                if (isLandscape && connector.nodes.size == 2) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        connector.nodes.forEach { node ->
                            MeshNodeDetailCard(
                                node = node,
                                refTs = nowTs,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                } else {
                    connector.nodes.forEach { node ->
                        MeshNodeDetailCard(node = node, refTs = nowTs)
                    }
                }
            }
        }
    }
}

@Composable
private fun MeshNodeDetailCard(
    node: ConnectorNode,
    refTs: Double,
    modifier: Modifier = Modifier,
) {
    val stateColor = when {
        !node.online -> Color(0xFFEF4444)
        !node.inSync -> Color(0xFFF59E0B)
        else -> Color(0xFF22C55E)
    }
    val stateLabel = when {
        !node.online -> "DISCONNECTED"
        !node.inSync -> "OUT OF SYNC"
        else -> "CONNECTED"
    }
    val osText = node.os.ifBlank { node.name }.uppercase()
    val roleText = if (node.isMain) "★ TELEGRAM MAIN" else node.role.uppercase()
    val cpuText = if (node.online && node.cpuPercent != null) "${node.cpuPercent.roundToInt()}%" else "--"
    val battText = when {
        node.battery == null -> "--"
        node.powerPlugged == true -> "${node.battery}% ⚡"
        else -> "${node.battery}%"
    }
    val latText = when {
        !node.online || node.latencyMs == null -> "--"
        node.latencyMs <= 0.5f -> "<1 ms"
        else -> "${node.latencyMs.roundToInt()} ms"
    }
    val syncText = when {
        !node.online -> "Offline"
        node.inSync -> "In sync"
        else -> node.syncStatus.replace('_', ' ')
    }
    val hbText = formatAge(refTs, node.lastHeartbeatTs)

    Column(
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF161D2E))
            .border(1.dp, stateColor.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(stateColor),
                )
                Text(
                    text = "${node.name} ($osText)",
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp,
                    color = Color(0xFFF1F5F9),
                )
            }
            StatusTag(text = stateLabel, color = stateColor)
        }
        if (node.label.isNotBlank() && node.label != node.name) {
            Text(
                text = node.label + (node.version?.let { " • $it" } ?: ""),
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                color = Color(0xFF94A3B8),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        KeyValueRow("Role", roleText, if (node.isMain) Color(0xFFFACC15) else Color(0xFFCBD5E1))
        KeyValueRow("CPU / Battery", "$cpuText  |  BAT $battText")
        KeyValueRow("Latency / Sync", "$latText  |  $syncText", if (!node.inSync && node.online) Color(0xFFFBBF24) else Color(0xFFE2E8F0))
        if (hbText != null) {
            KeyValueRow("Last heartbeat", hbText, Color(0xFF94A3B8))
        }
    }
}

@Composable
private fun LaptopVitalsPanel(
    state: ThingState,
    connection: ConnectionStatus,
    accentColor: Color,
    isLandscape: Boolean,
    onDismiss: () -> Unit,
) {
    val connected = connection == ConnectionStatus.CONNECTED
    InspectorFrame(
        title = "WORKSTATION VITALS",
        badgeText = if (connected) state.primaryState.replace('_', ' ').uppercase() else "OFFLINE",
        badgeColor = if (connected) accentColor else Color(0xFFEF4444),
        isLandscape = isLandscape,
        onDismiss = onDismiss,
    ) {
        if (!connected) {
            InfoNotice("Waiting for ADB bridge connection to read live laptop telemetry.")
            return@InspectorFrame
        }
        val tempStr = state.telemetry.cpuTempC?.let { " • ${it.roundToInt()}°C" } ?: ""
        val freqStr = state.telemetry.cpuFreqMhz?.let { " • ${(it / 1000f * 10f).roundToInt() / 10f}GHz" } ?: ""
        val ramFree = state.telemetry.ramAvailableMb?.let { " (${it} MB free)" } ?: ""
        val batt = state.system.batteryPercent?.let {
            "$it%" + if (state.system.batteryPlugged) " (Plugged in)" else " (On battery)"
        } ?: "AC Power"
        val netParts = buildList {
            add(if (state.telemetry.wifiConnected) "Wi-Fi" else if (state.telemetry.internetOk) "Online" else "Offline")
            if (state.telemetry.vpnConnected) add("VPN")
            state.telemetry.latencyMs?.let { add("${it.roundToInt()}ms") }
        }.joinToString(" • ")
        val traffic = "↓ ${formatRate(state.telemetry.netRxKbps)}  ↑ ${formatRate(state.telemetry.netTxKbps)}"
        val gitInfo = state.telemetry.gitBranch?.let {
            it + if (state.telemetry.gitDirty) " (modified)" else " (clean)"
        } ?: "No active repo"
        val sessCount = state.antigravity.activeSessions
        val sessWord = if (sessCount == 1) "session" else "sessions"
        val agySummary = when (state.antigravity.state) {
            "approval_needed" -> "Approval required ($sessCount $sessWord)"
            "working" -> "Active • ${state.antigravity.phase} ($sessCount $sessWord)"
            else -> if (sessCount > 0) "Idle ($sessCount recent)" else "Idle"
        }

        KeyValueRow("CPU", "${state.system.cpuPercent.roundToInt()}%$tempStr$freqStr")
        KeyValueRow("Memory", "${state.system.ramPercent.roundToInt()}%$ramFree")
        KeyValueRow("Disk / Battery", "${state.telemetry.diskPercent.roundToInt()}% used  |  $batt")
        KeyValueRow("Network", "$netParts  |  $traffic")
        val agyLabel = when (state.antigravity.source.lowercase()) {
            "codex" -> "Codex"
            "freebuff" -> "FreeBuff"
            else -> "Antigravity"
        }
        KeyValueRow(agyLabel, agySummary, if (state.antigravity.state == "approval_needed") Color(0xFFF59E0B) else Color(0xFF4ADE80))
        KeyValueRow("Git / Build", "$gitInfo  |  build: ${state.telemetry.buildStatus}")

        val senses = state.senses
        val focusText = when {
            senses.sessionMinutes >= 60f -> "${(senses.sessionMinutes / 60f).roundToInt()}h ${(senses.sessionMinutes % 60f).roundToInt()}m"
            else -> "${senses.sessionMinutes.roundToInt()}m"
        }
        val commitWord = if (senses.commitsToday == 1) "commit" else "commits"
        val streakText = if (senses.buildFailStreak > 0) "  |  ${senses.buildFailStreak} failed builds in a row" else ""
        KeyValueRow("Today", "$focusText focused  |  ${senses.commitsToday} $commitWord$streakText")
        KeyValueRow("Activity 35d", activitySparkline(senses.activity35d))
        val micText = when {
            state.layers.objects.micMuted -> "Muted"
            state.system.micActive -> "Live"
            else -> "Off"
        }
        KeyValueRow("Mic", micText, if (state.system.micActive && !state.layers.objects.micMuted) Color(0xFFF87171) else Color(0xFFE2E8F0))
    }
}

/** Compact 35-day commit activity strip using block glyphs. */
private fun activitySparkline(values: List<Int>): String {
    if (values.isEmpty()) return "No history yet"
    val glyphs = listOf("·", "▁", "▂", "▃", "▄", "▅", "▆", "▇", "█")
    val peak = max(1, values.max())
    return values.joinToString("") { v ->
        if (v <= 0) {
            glyphs[0]
        } else {
            val level = ((v.toFloat() / peak) * (glyphs.size - 1)).roundToInt().coerceIn(1, glyphs.size - 1)
            glyphs[level]
        }
    }
}

@Composable
private fun NotificationsInspectorPanel(
    state: ThingState,
    connection: ConnectionStatus,
    isLandscape: Boolean,
    onDismissActive: () -> Unit,
    onDismiss: () -> Unit,
) {
    val active = state.notification
    val history = state.notificationHistory
    val badgeCol = if (active != null) Color(0xFF818CF8) else Color(0xFF64748B)
    InspectorFrame(
        title = "PHONE STAND • ALERTS",
        badgeText = if (active != null) "ACTIVE PING" else "${history.size} RECENT",
        badgeColor = badgeCol,
        isLandscape = isLandscape,
        onDismiss = onDismiss,
    ) {
        if (connection != ConnectionStatus.CONNECTED) {
            InfoNotice("Connect to the laptop daemon to inspect desktop notification activity.")
            return@InspectorFrame
        }
        if (active != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF1E1B4B))
                    .border(1.dp, Color(0xFF818CF8), RoundedCornerShape(10.dp))
                    .padding(10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "LIVE • ${active.app}",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp,
                        color = Color(0xFFC7D2FE),
                    )
                    Text(
                        text = active.summary.ifBlank { "Priority notification" },
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = Color(0xFFE2E8F0),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                ActionPill(text = "Dismiss", color = Color(0xFF6366F1), onClick = onDismissActive)
            }
        }
        if (history.isEmpty()) {
            InfoNotice("No priority notifications recorded in this session yet.")
        } else {
            history.forEach { item ->
                val age = formatAge(state.timestamp, item.ts) ?: ""
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF161D2E))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = item.app,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 10.sp,
                            color = if (item.isTeams) Color(0xFFA5B4FC) else Color(0xFFCBD5E1),
                        )
                        Text(
                            text = item.summary,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            color = Color(0xFF94A3B8),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (age.isNotEmpty()) {
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = age,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 9.sp,
                            color = Color(0xFF64748B),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HydrationInspectorPanel(
    hydration: HydrationInfo,
    connection: ConnectionStatus,
    isLandscape: Boolean,
    onLogSip: () -> Unit,
    onDismiss: () -> Unit,
) {
    val aqua = Color(0xFF38BDF8)
    val total = max(1, hydration.totalToday)
    val done = hydration.completedToday.coerceIn(0, total)
    InspectorFrame(
        title = "STEEL BOTTLE • HYDRATION",
        badgeText = "$done/$total TODAY",
        badgeColor = aqua,
        isLandscape = isLandscape,
        onDismiss = onDismiss,
    ) {
        if (connection != ConnectionStatus.CONNECTED) {
            InfoNotice("Connect to the laptop daemon to sync daily hydration progress.")
            return@InspectorFrame
        }
        // Pixel-segmented progress bar
        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            for (i in 0 until total) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(8.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(if (i < done) aqua else Color(0xFF1E293B)),
                )
            }
        }
        val statusLine = when {
            !hydration.enabled -> "Hydration reminders disabled in config.yaml"
            hydration.active -> "Reminder active now (${hydration.slot ?: "due"})!"
            hydration.nextSlot != null -> "Next scheduled reminder: ${hydration.nextSlot}"
            else -> "Daily hydration goal on track"
        }
        KeyValueRow("Schedule", statusLine, if (hydration.active) aqua else Color(0xFFE2E8F0))

        if (hydration.schedule.isNotEmpty()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            ) {
                hydration.schedule.forEachIndexed { idx, slot ->
                    val isDone = idx < done
                    val isCurrent = hydration.active && hydration.slot == slot
                    val col = when {
                        isCurrent -> Color(0xFF0284C7)
                        isDone -> Color(0xFF0F3A4D)
                        else -> Color(0xFF161D2E)
                    }
                    Text(
                        text = if (isDone) "✓$slot" else slot,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = if (isDone || isCurrent) Color(0xFFE0F2FE) else Color(0xFF64748B),
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(col)
                            .padding(horizontal = 7.dp, vertical = 3.dp),
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            ActionPill(
                text = if (hydration.active) "✓ Drank Water (Dismiss)" else "+ Log a Sip",
                color = Color(0xFF0284C7),
                onClick = onLogSip,
            )
        }
    }
}

@Composable
private fun AwayRecapPanel(
    recap: RecapInfo,
    isLandscape: Boolean,
    onClearRecap: () -> Unit,
    onDismiss: () -> Unit,
) {
    val mint = Color(0xFF34D399)
    val mins = recap.awaySec / 60
    val secs = recap.awaySec % 60
    val durLabel = if (mins > 0) "AWAY ${mins}M ${secs}S" else "AWAY ${max(1, secs)}S"

    InspectorFrame(
        title = "WELCOME BACK • RECAP",
        badgeText = durLabel,
        badgeColor = mint,
        isLandscape = isLandscape,
        onDismiss = onDismiss,
    ) {
        if (recap.items.isEmpty()) {
            InfoNotice("Everything stayed quiet while you were away from the laptop.")
        } else {
            recap.items.forEach { item ->
                val dotCol = when {
                    item.kind.endsWith("failed") || item.kind.endsWith("offline") -> Color(0xFFEF4444)
                    item.kind.endsWith("succeeded") || item.kind.endsWith("passed") || item.kind == "agent.completed" -> Color(0xFF4ADE80)
                    else -> Color(0xFF38BDF8)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF161D2E))
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(dotCol),
                    )
                    Text(
                        text = item.label,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = Color(0xFFE2E8F0),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            ActionPill(text = "Done", color = Color(0xFF059669), onClick = onClearRecap)
        }
    }
}

@Composable
private fun StatusTag(text: String, color: Color) {
    Text(
        text = text,
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Bold,
        fontSize = 9.sp,
        color = color,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(color.copy(alpha = 0.16f))
            .border(1.dp, color.copy(alpha = 0.45f), RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
private fun ActionPill(text: String, color: Color, onClick: () -> Unit) {
    Text(
        text = text,
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Bold,
        fontSize = 10.sp,
        color = Color.White,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(color)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    )
}

@Composable
private fun InfoNotice(text: String) {
    Text(
        text = text,
        fontFamily = FontFamily.Monospace,
        fontSize = 11.sp,
        color = Color(0xFF94A3B8),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF161D2E))
            .padding(10.dp),
    )
}

@Composable
private fun KeyValueRow(label: String, value: String, valueColor: Color = Color(0xFFE2E8F0)) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            color = Color(0xFF94A3B8),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = value,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun formatAge(nowTs: Double, eventTs: Double?): String? {
    if (eventTs == null || eventTs <= 0.0) return null
    val ref = if (nowTs > 1_000_000.0) nowTs else (System.currentTimeMillis() / 1000.0)
    val sec = max(0, (ref - eventTs).roundToInt())
    return when {
        sec < 3 -> "just now"
        sec < 60 -> "${sec}s ago"
        sec < 3600 -> "${sec / 60}m ago"
        else -> "${sec / 3600}h ago"
    }
}

private fun formatRate(kbps: Float): String = when {
    kbps >= 1024f -> "${((kbps / 1024f) * 10f).roundToInt() / 10f} MB/s"
    kbps >= 1f -> "${kbps.roundToInt()} KB/s"
    else -> "0 KB/s"
}
