package com.thething.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

data class WatchCardData(
    val key: String,
    val app: String,
    val title: String,
    val text: String,
    val locked: Boolean,
)

/**
 * Watch-style notification card: big app badge, app name, title, one line of text.
 * Tap to expand; untouched it closes after 6 s (20 s while expanded).
 * While the laptop is locked it shows only a generic line and never reveals private text.
 */
@Composable
fun WatchNotificationCard(
    data: WatchCardData,
    accentColor: Color,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember(data.key) { mutableStateOf(false) }

    LaunchedEffect(data.key, expanded) {
        delay(if (expanded && !data.locked) 20_000L else 6_000L)
        onClose()
    }

    val appLabel = if (data.locked) "LOCKED" else data.app.uppercase()
    val title = if (data.locked) "New notification" else data.title
    val body = if (data.locked) "Unlock your laptop to view" else data.text
    val badgeChar = when {
        data.locked -> "!"
        data.app.isNotBlank() -> data.app.trim().first().uppercase()
        else -> "?"
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .widthIn(max = 300.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xF20B0F18))
            .border(1.dp, accentColor.copy(alpha = 0.7f), RoundedCornerShape(12.dp))
            .clickable(enabled = !data.locked) { expanded = !expanded }
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(46.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(accentColor.copy(alpha = 0.22f))
                .border(1.dp, accentColor.copy(alpha = 0.8f), RoundedCornerShape(10.dp)),
        ) {
            Text(
                text = badgeChar,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 22.sp,
                color = accentColor,
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = appLabel,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 10.sp,
            color = accentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = title,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 13.sp,
            color = Color(0xFFF1F5F9),
            maxLines = if (expanded) 4 else 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (body.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = body,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = Color(0xFFCBD5E1),
                maxLines = if (expanded) 8 else 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (!data.locked && data.text.length > 40) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = if (expanded) "TAP TO CLOSE" else "TAP TO EXPAND",
                fontFamily = FontFamily.Monospace,
                fontSize = 8.sp,
                color = Color(0xFF7B8CA3),
            )
        }
    }
}

data class ApprovalCardData(
    val key: String,
    val id: String,
    val source: String,
    val project: String,
    val tool: String,
    val detail: String,
    val highRisk: Boolean,
    val remainingSec: Double,
)

/**
 * Phone-side Allow / Deny card for AI permission prompts.
 * High-risk requests need a second tap within 3 s before Allow is sent.
 */
@Composable
fun ApprovalRequestCard(
    data: ApprovalCardData,
    accentColor: Color,
    onDecision: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var armedUntil by remember(data.key) { mutableStateOf(0L) }
    var nowMs by remember(data.key) { mutableStateOf(System.currentTimeMillis()) }
    var remaining by remember(data.key) { mutableStateOf(data.remainingSec.coerceAtLeast(0.0)) }

    LaunchedEffect(data.key) {
        while (remaining > 0.0) {
            delay(1000L)
            remaining = (remaining - 1.0).coerceAtLeast(0.0)
            nowMs = System.currentTimeMillis()
        }
    }

    val armed = armedUntil > nowMs
    val sourceLabel = data.source.uppercase()
    val projectLine = if (data.project.isNotBlank()) " · ${data.project}" else ""

    Column(
        horizontalAlignment = Alignment.Start,
        modifier = modifier
            .widthIn(max = 340.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xF50B0F18))
            .border(2.dp, Color(0xFFF59E0B).copy(alpha = 0.85f), RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "APPROVAL NEEDED",
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 10.sp,
                color = Color(0xFFF59E0B),
            )
            Spacer(Modifier.height(0.dp))
            Text(
                text = "  $sourceLabel$projectLine",
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                color = Color(0xFF94A3B8),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = data.tool.ifBlank { "Tool request" },
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 13.sp,
            color = Color(0xFFF1F5F9),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (data.detail.isNotBlank() && data.detail != data.tool) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = data.detail,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = Color(0xFFCBD5E1),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (data.highRisk) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = if (armed) "HIGH RISK · TAP ALLOW AGAIN TO CONFIRM" else "HIGH RISK · ALLOW NEEDS A SECOND TAP",
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 9.sp,
                color = Color(0xFFFCA5A5),
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Expires in ${remaining.toInt()}s",
            fontFamily = FontFamily.Monospace,
            fontSize = 9.sp,
            color = Color(0xFF7B8CA3),
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp)) {
            CardActionButton(
                label = "DENY",
                background = Color(0xFF3B1218),
                edge = Color(0xFFEF4444),
                textColor = Color(0xFFFECACA),
                modifier = Modifier.weight(1f),
            ) { onDecision("deny") }
            CardActionButton(
                label = if (armed) "CONFIRM ALLOW" else "ALLOW",
                background = if (armed) Color(0xFF14532D) else Color(0xFF123226),
                edge = Color(0xFF22C55E),
                textColor = Color(0xFFDCFCE7),
                modifier = Modifier.weight(1f),
            ) {
                if (data.highRisk && !armed) {
                    armedUntil = System.currentTimeMillis() + 3000L
                    nowMs = System.currentTimeMillis()
                } else {
                    armedUntil = 0L
                    onDecision("allow")
                }
            }
        }
    }
}

@Composable
private fun CardActionButton(
    label: String,
    background: Color,
    edge: Color,
    textColor: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(background)
            .border(1.dp, edge, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
    ) {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 11.sp,
            color = textColor,
        )
    }
}
