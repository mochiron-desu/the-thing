package com.thething.app.ui

import android.content.res.Configuration
import androidx.compose.foundation.background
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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.thething.app.model.ThingCustomization

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CustomizerSheet(
    customization: ThingCustomization,
    onUpdate: (ThingCustomization) -> Unit,
    onDismiss: () -> Unit,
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
) {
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
