package com.thething.app.ui

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.thething.app.engine.CharacterPackLoader
import com.thething.app.model.ThingCustomization
import com.thething.app.net.TelegramNotifier
import com.thething.app.model.PresenceInfo
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CustomizerSheet(
    customization: ThingCustomization,
    onUpdate: (ThingCustomization) -> Unit,
    onDismiss: () -> Unit,
    onFaceSetup: () -> Unit,
    presence: PresenceInfo,
    onClearPresenceHistory: () -> Unit,
    wifiStatus: String? = null,
    wifiPaired: Boolean = false,
    onPairWifi: (String) -> Unit = {},
    onUseUsb: () -> Unit = {},
) {
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    if (isLandscape) {
        // Floating right-side drawer so The Thing & room stay visible on the left
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.14f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(12.dp)
                    .width(310.dp)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color(0xEB11151E))
                    .border(1.dp, Color(0xFF283044), RoundedCornerShape(18.dp))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    ),
            ) {
                CustomizerContent(
                    customization = customization,
                    onUpdate = onUpdate,
                    onDismiss = onDismiss,
                    onFaceSetup = onFaceSetup,
                    presence = presence,
                    onClearPresenceHistory = onClearPresenceHistory,
                    wifiStatus = wifiStatus,
                    wifiPaired = wifiPaired,
                    onPairWifi = onPairWifi,
                    onUseUsb = onUseUsb,
                )
            }
        }
    } else {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = sheetState,
            containerColor = Color(0xFF11151E),
            contentColor = Color.White,
            scrimColor = Color.Black.copy(alpha = 0.18f),
        ) {
            Box(modifier = Modifier.heightIn(max = 400.dp)) {
                CustomizerContent(
                    customization = customization,
                    onUpdate = onUpdate,
                    onDismiss = null,
                    onFaceSetup = onFaceSetup,
                    presence = presence,
                    onClearPresenceHistory = onClearPresenceHistory,
                    wifiStatus = wifiStatus,
                    wifiPaired = wifiPaired,
                    onPairWifi = onPairWifi,
                    onUseUsb = onUseUsb,
                )
            }
        }
    }
}

@Composable
private fun CustomizerContent(
    customization: ThingCustomization,
    onUpdate: (ThingCustomization) -> Unit,
    onDismiss: (() -> Unit)?,
    onFaceSetup: () -> Unit,
    presence: PresenceInfo,
    onClearPresenceHistory: () -> Unit,
    wifiStatus: String? = null,
    wifiPaired: Boolean = false,
    onPairWifi: (String) -> Unit = {},
    onUseUsb: () -> Unit = {},
) {
    val context = LocalContext.current
    val packRoot = remember(context) {
        File(context.getExternalFilesDir(null) ?: context.filesDir, "character_packs")
    }
    val packNames = remember(packRoot) { CharacterPackLoader.listPacks(packRoot) }
    var pairingLink by remember { mutableStateOf("") }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Customize The Thing",
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp,
                color = Color.White,
            )
            if (onDismiss != null) {
                IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "Close", tint = Color(0xFF94A3B8))
                }
            }
        }

        SectionLabel("Face recognition")
        Text(
            text = when (presence.state) {
                "present" -> "PRESENT · recognized at ${presence.today.lastSeenTs?.let(::formatPresenceTime) ?: "recently"}"
                "away" -> "AWAY · camera is active, but you haven't been recognized recently"
                "paused" -> "PAUSED · tracking is off"
                else -> if (presence.reason == "camera_unavailable") "UNKNOWN · camera unavailable" else "UNKNOWN · camera not reporting"
            },
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 10.sp,
            color = Color(0xFFCBD5E1),
        )
        Text(
            presenceSummary(presence),
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = Color(0xFF94A3B8),
        )
        Button(onClick = onFaceSetup, modifier = Modifier.fillMaxWidth()) {
            Text("Manage face recognition", fontFamily = FontFamily.Monospace)
        }
        ToggleRow("Track recognized presence", customization.faceTrackingEnabled) {
            onUpdate(customization.copy(faceTrackingEnabled = it))
        }
        TextButton(onClick = onClearPresenceHistory, modifier = Modifier.fillMaxWidth()) {
            Text("Clear recognized presence history", fontFamily = FontFamily.Monospace)
        }

        TelegramAwayGuardSection(customization, onUpdate)

        // Connection (Wi-Fi pairing / USB)
        SectionLabel("Connection")
        Text(
            text = if (wifiPaired) "PAIRED OVER WI-FI · USB is still tried first when plugged in" else "USB (ADB reverse) · Wi-Fi pairing optional",
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            color = Color(0xFFCBD5E1),
        )
        OutlinedTextField(
            value = pairingLink,
            onValueChange = { pairingLink = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Pairing link", fontFamily = FontFamily.Monospace, fontSize = 11.sp) },
            textStyle = androidx.compose.ui.text.TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
            singleLine = true,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { onPairWifi(pairingLink) }, enabled = pairingLink.isNotBlank()) {
                Text("Pair over Wi-Fi", fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            }
            if (wifiPaired) {
                TextButton(onClick = onUseUsb) {
                    Text("Use USB only", fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                }
            }
        }
        wifiStatus?.let {
            Text(it, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = Color(0xFF94A3B8))
        }
        Text(
            text = "Run scripts/pair_wifi.py on the laptop to get a one-time link.",
            fontFamily = FontFamily.Monospace,
            fontSize = 9.sp,
            color = Color(0xFF64748B),
        )

        // Character pack
        SectionLabel("Character pack")
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = customization.characterPack == "",
                onClick = { onUpdate(customization.copy(characterPack = "")) },
                label = { Text("Built-in", fontFamily = FontFamily.Monospace, fontSize = 11.sp) },
            )
            FilterChip(
                selected = customization.characterPack == "auto",
                onClick = { onUpdate(customization.copy(characterPack = "auto")) },
                label = { Text("Auto", fontFamily = FontFamily.Monospace, fontSize = 11.sp) },
            )
            packNames.forEach { name ->
                FilterChip(
                    selected = customization.characterPack == name,
                    onClick = { onUpdate(customization.copy(characterPack = name)) },
                    label = { Text(name, fontFamily = FontFamily.Monospace, fontSize = 11.sp) },
                )
            }
        }
        Text(
            text = "Put PNG frames in Android/data/com.thething.app/files/character_packs/<name>/ (idle_0.png, thinking_0.png, ...). " +
                "Optional pet.json sets fps, anchor and transitions.",
            fontFamily = FontFamily.Monospace,
            fontSize = 9.sp,
            color = Color(0xFF64748B),
        )

        // Palette Picker
        SectionLabel("Palette")
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            PixelPalettes.all.forEach { pal ->
                val selected = customization.paletteId == pal.id
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onUpdate(customization.copy(paletteId = pal.id)) }
                        .border(
                            width = if (selected) 2.dp else 1.dp,
                            color = if (selected) pal.accent else Color(0xFF283044),
                            shape = RoundedCornerShape(10.dp),
                        )
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(pal.body)
                            .border(2.dp, pal.accent, CircleShape),
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = pal.label.split(" ").first(),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = Color(0xFFCBD5E1),
                    )
                }
            }
        }

        // Accessory Picker
        SectionLabel("Accessory")
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf("none", "beanie", "glasses", "sprout", "crown").forEach { acc ->
                FilterChip(
                    selected = customization.accessoryId == acc,
                    onClick = { onUpdate(customization.copy(accessoryId = acc)) },
                    label = { Text(acc, fontFamily = FontFamily.Monospace, fontSize = 11.sp) },
                )
            }
        }

        // Room Theme
        SectionLabel("Room Window")
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf("auto", "night", "sunset", "cyber").forEach { theme ->
                FilterChip(
                    selected = customization.roomTheme == theme,
                    onClick = { onUpdate(customization.copy(roomTheme = theme)) },
                    label = { Text(theme, fontFamily = FontFamily.Monospace, fontSize = 11.sp) },
                )
            }
        }

        // Preview Animations
        SectionLabel("Preview State (Test Animations)")
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val states = listOf(
                null to "Live",
                "idle" to "Idle",
                "working" to "Working",
                "approval_needed" to "Approval!",
                "water_reminder" to "Water",
                "media" to "Media",
                "on_call" to "On Call",
                "teams_notif" to "Teams",
                "sleeping" to "Sleep",
                "overheated" to "Hot",
            )
            states.forEach { (key, label) ->
                FilterChip(
                    selected = customization.previewState == key,
                    onClick = { onUpdate(customization.copy(previewState = key)) },
                    label = { Text(label, fontFamily = FontFamily.Monospace, fontSize = 11.sp) },
                )
            }
        }

        // Toggles
        ToggleRow("Keep Screen On (Desk Dock)", customization.keepScreenOn) {
            onUpdate(customization.copy(keepScreenOn = it))
        }
        ToggleRow("OLED Burn-In Pixel Shift", customization.oledShift) {
            onUpdate(customization.copy(oledShift = it))
        }
        ToggleRow("Show Laptop Vitals", customization.showVitals) {
            onUpdate(customization.copy(showVitals = it))
        }
        ToggleRow("Sound Alerts", customization.soundAlerts) {
            onUpdate(customization.copy(soundAlerts = it))
        }
        ToggleRow("Lo-fi Night Look", customization.roomTheme == "lofi_night") {
            onUpdate(customization.copy(roomTheme = if (it) "lofi_night" else "auto"))
        }
        ToggleRow("Film Grain (8 fps)", customization.filmGrain) {
            onUpdate(customization.copy(filmGrain = it))
        }
        ToggleRow("Ambient Sounds", customization.ambientSounds) {
            onUpdate(customization.copy(ambientSounds = it))
        }

        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun TelegramAwayGuardSection(
    customization: ThingCustomization,
    onUpdate: (ThingCustomization) -> Unit,
) {
    val context = LocalContext.current
    val existing = remember { TelegramNotifier.loadConfig(context) }
    var token by remember { mutableStateOf("") }
    var chatId by remember { mutableStateOf(existing?.chatId ?: "") }
    var saved by remember { mutableStateOf(existing != null) }
    var busy by remember { mutableStateOf(false) }
    var showToken by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = Color.White,
        unfocusedTextColor = Color.White,
        focusedContainerColor = Color(0xFF0B1220),
        unfocusedContainerColor = Color(0xFF0B1220),
        cursorColor = Color(0xFFA78BFA),
        focusedBorderColor = Color(0xFFA78BFA),
        unfocusedBorderColor = Color(0xFF475569),
        focusedLabelColor = Color(0xFFA78BFA),
        unfocusedLabelColor = Color(0xFFCBD5E1),
        focusedPlaceholderColor = Color(0xFF64748B),
        unfocusedPlaceholderColor = Color(0xFF64748B),
    )

    SectionLabel("Away guard (Telegram alerts)")
    ToggleRow("Watch camera when locked or away", customization.awayGuardEnabled) {
        onUpdate(customization.copy(awayGuardEnabled = it))
    }
    Text(
        text = "While the laptop is locked or you are away, the phone checks the camera for motion and people. A photo is sent to your Telegram chat when a person is detected (at most once per minute). The bot token is encrypted with the Android Keystore and is not included in backups.",
        fontFamily = FontFamily.Monospace,
        fontSize = 11.sp,
        color = Color(0xFF94A3B8),
    )
    Text(
        text = if (saved) "TOKEN: SAVED (encrypted)" else "TOKEN: NOT SAVED YET",
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Bold,
        fontSize = 11.sp,
        color = if (saved) Color(0xFF4ADE80) else Color(0xFFFBBF24),
    )
    OutlinedTextField(
        value = token,
        onValueChange = {
            token = it.replace(" ", "").replace("\n", "")
            status = null
        },
        modifier = Modifier.fillMaxWidth(),
        label = {
            Text(
                if (saved) "New bot token (leave blank to keep saved)" else "Telegram bot token",
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
            )
        },
        placeholder = {
            Text(
                if (saved) "Saved token present" else "Paste token from @BotFather",
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
            )
        },
        visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            TextButton(onClick = { showToken = !showToken }) {
                Text(
                    if (showToken) "Hide" else "Show",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                )
            }
        },
        textStyle = androidx.compose.ui.text.TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp,
            color = Color.White,
        ),
        colors = fieldColors,
        singleLine = true,
    )
    if (token.isNotBlank()) {
        Text(
            text = "Typed ${token.length} characters" + if (showToken) " (visible)" else " (hidden)",
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            color = Color(0xFFCBD5E1),
        )
    }
    OutlinedTextField(
        value = chatId,
        onValueChange = {
            chatId = it.replace(" ", "").replace("\n", "")
            status = null
        },
        modifier = Modifier.fillMaxWidth(),
        label = { Text("Telegram chat ID", fontFamily = FontFamily.Monospace, fontSize = 12.sp) },
        placeholder = { Text("Example: 1210373269", fontFamily = FontFamily.Monospace, fontSize = 12.sp) },
        textStyle = androidx.compose.ui.text.TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp,
            color = Color.White,
        ),
        colors = fieldColors,
        singleLine = true,
    )
    if (chatId.isNotBlank()) {
        Text(
            text = "Chat ID: $chatId",
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = Color(0xFFCBD5E1),
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Button(
            enabled = !busy && chatId.isNotBlank() && (token.isNotBlank() || saved),
            onClick = {
                val current = TelegramNotifier.loadConfig(context)
                val finalToken = token.trim().ifBlank { current?.token.orEmpty() }
                if (finalToken.isBlank()) {
                    status = "Enter a bot token"
                } else if (chatId.isBlank()) {
                    status = "Enter a chat ID"
                } else {
                    val ok = TelegramNotifier.saveConfig(context, finalToken, chatId.trim())
                    if (ok) {
                        saved = true
                        token = ""
                        showToken = false
                        chatId = chatId.trim()
                        status = "Saved in encrypted storage"
                    } else {
                        status = "Could not save the secret"
                    }
                }
            },
        ) {
            Text("Save", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
        }
        TextButton(
            enabled = !busy && saved,
            onClick = {
                busy = true
                status = "Sending test message…"
                TelegramNotifier.sendTestMessage(context) { ok, error ->
                    busy = false
                    status = if (ok) "Test message sent" else "Test failed: ${error ?: "unknown error"}"
                }
            },
        ) {
            Text("Send test", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
        }
    }
    status?.let {
        val okStatus = it.startsWith("Test message sent") || it.startsWith("Saved")
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(if (okStatus) Color(0xFF123524) else Color(0xFF2A1A12))
                .padding(horizontal = 10.dp, vertical = 7.dp),
        ) {
            Text(
                it,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp,
                color = if (okStatus) Color(0xFF86EFAC) else Color(0xFFFDBA74),
            )
        }
    }
    Text(
        text = "Create a bot with @BotFather, send it a message, then read your chat id from api.telegram.org/bot<token>/getUpdates. If Send test fails, turn off VPN or Tailscale on the phone and retry.",
        fontFamily = FontFamily.Monospace,
        fontSize = 10.sp,
        color = Color(0xFF94A3B8),
    )
}

private fun formatPresenceTime(ts: Double): String =
    SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date((ts * 1000).toLong()))

private fun presenceSummary(presence: PresenceInfo): String {
    val today = presence.today
    val firstSeen = today.firstSeenTs ?: return "No recognized presence recorded today. Camera frames are not saved."
    val duration = if (today.recognizedMinutes >= 60) {
        "${today.recognizedMinutes / 60}h ${today.recognizedMinutes % 60}m"
    } else "${today.recognizedMinutes}m"
    val sessionLabel = if (today.sessions == 1) "stretch" else "stretches"
    val gaps = if (today.hasUnknownGaps) " Some intervals were not observed." else ""
    return "I first noticed you at ${formatPresenceTime(firstSeen)}. ${today.sessions} recognized $sessionLabel, roughly $duration.$gaps"
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        fontFamily = FontFamily.Monospace,
        fontSize = 11.sp,
        color = Color(0xFF94A3B8),
    )
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = Color(0xFFE2E8F0))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
