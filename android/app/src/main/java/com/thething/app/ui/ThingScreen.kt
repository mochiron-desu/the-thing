package com.thething.app.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.RingtoneManager
import android.media.ToneGenerator
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.thething.app.engine.PixelBuffer
import com.thething.app.engine.Room
import com.thething.app.engine.SceneBrain
import com.thething.app.engine.drawCharacter
import com.thething.app.model.ConnectionStatus
import com.thething.app.model.ThingCustomization
import com.thething.app.model.ThingState
import kotlinx.coroutines.delay

@Composable
fun ThingScreen(
    state: ThingState,
    connection: ConnectionStatus,
    customization: ThingCustomization,
    onUpdateCustomization: (ThingCustomization) -> Unit,
    onSendCommand: (String) -> Unit,
    onSleepDimChanged: (Boolean) -> Unit = {},
) {
    var showCustomizer by remember { mutableStateOf(false) }
    var shiftTick by remember { mutableIntStateOf(0) }
    var frameTick by remember { mutableIntStateOf(0) }
    var tapWakeNonce by remember { mutableIntStateOf(0) }
    var tapWakeActive by remember { mutableStateOf(false) }

    val activeState = customization.previewState ?: state.primaryState

    LaunchedEffect(tapWakeNonce) {
        if (tapWakeNonce > 0) {
            tapWakeActive = true
            delay(6_000L)
            tapWakeActive = false
        }
    }

    val isDisconnected = connection != ConnectionStatus.CONNECTED && customization.previewState == null
    val isUrgentTrigger = activeState in listOf("on_call", "approval_needed", "teams_notif") ||
        state.notification != null ||
        state.layers.reaction != null ||
        state.layers.overlay != "none"
    val isSleeping = activeState == "sleeping" || state.system.screenLocked || state.layers.base == "sleeping"
    val hasActiveTrigger = (!isDisconnected && (!isSleeping || isUrgentTrigger)) ||
        showCustomizer ||
        tapWakeActive
    val shouldDimScreen = !hasActiveTrigger
    val dimAlpha by animateFloatAsState(
        targetValue = if (shouldDimScreen) 0.88f else 0f,
        animationSpec = tween(durationMillis = 600),
        label = "sleepDimAlpha",
    )

    LaunchedEffect(shouldDimScreen) {
        onSleepDimChanged(shouldDimScreen)
    }
    val palette = PixelPalettes.byId(customization.paletteId)

    val room = remember { Room(216, 100) }
    val brain = remember { SceneBrain(room) }
    val resolvedTheme = room.resolveTheme(customization.roomTheme)

    val bakedLit = remember(resolvedTheme) { room.bake(lit = true, theme = resolvedTheme) }
    val bakedNight = remember(resolvedTheme) { room.bake(lit = false, theme = resolvedTheme) }
    val frameBuf = remember { PixelBuffer(room.w, room.h) }
    val bitmap = remember { Bitmap.createBitmap(room.w, room.h, Bitmap.Config.ARGB_8888) }

    // Keep env palette synced
    brain.env.accent = palette.accent.toArgb()
    brain.env.thingBody = palette.body.toArgb()

    var currentActiveState by remember { mutableStateOf(activeState) }
    currentActiveState = activeState

    var currentMediaPlaying by remember { mutableStateOf(state.media.playing) }
    currentMediaPlaying = state.media.playing || activeState == "media"

    var currentHasNotif by remember { mutableStateOf(state.notification != null) }
    currentHasNotif = state.notification != null

    var currentWeatherCond by remember { mutableStateOf(state.weather?.condition ?: "clear") }
    currentWeatherCond = state.weather?.condition ?: "clear"

    var currentPalette by remember { mutableStateOf(palette) }
    currentPalette = palette

    var currentAccessory by remember { mutableStateOf(customization.accessoryId) }
    currentAccessory = customization.accessoryId

    var currentLayers by remember { mutableStateOf(state.layers) }
    currentLayers = state.layers

    var currentBackground by remember { mutableStateOf(state.background) }
    currentBackground = if (connection == ConnectionStatus.CONNECTED && customization.previewState == null) {
        state.background
    } else {
        com.thething.app.model.BackgroundInfo()
    }

    // 30fps pixel engine loop
    LaunchedEffect(resolvedTheme) {
        var t = 0f
        var lastNs = System.nanoTime()
        while (true) {
            val nowNs = System.nanoTime()
            val dt = ((nowNs - lastNs) / 1_000_000_000f).coerceIn(0.001f, 0.1f)
            lastNs = nowNs
            t += dt

            val lyr = currentLayers
            brain.update(
                dt = dt,
                t = t,
                activeState = currentActiveState,
                isMediaPlaying = currentMediaPlaying || lyr.accessoryOverride == "headphones",
                hasNotification = currentHasNotif,
                weatherCondition = currentWeatherCond,
                codeSpeed = lyr.objects.codeSpeed,
                deskClutter = lyr.objects.deskClutter,
                chargingLed = lyr.objects.chargingLed,
                batteryLow = lyr.objects.batteryLow,
                heatShimmer = lyr.environment.heatShimmer,
                dimLights = lyr.environment.dimLights,
                confetti = lyr.environment.confetti,
                baseLayer = lyr.base,
                bgActive = currentBackground.active,
                bgActivities = currentBackground.activities,
            )
            frameBuf.copyFrom(if (brain.env.lampOn) bakedLit else bakedNight)
            room.drawDynamic(frameBuf, t, brain.env, resolvedTheme)
            drawCharacter(frameBuf, brain.rig, currentPalette, currentAccessory, t)
            room.drawCarry(frameBuf, brain.rig, brain.env)

            bitmap.setPixels(frameBuf.data, 0, room.w, 0, 0, room.w, room.h)
            frameTick++
            delay(33L)
        }
    }

    // OLED burn-in pixel shift
    LaunchedEffect(customization.oledShift) {
        while (customization.oledShift) {
            delay(30_000)
            shiftTick = (shiftTick + 1) % 4
        }
        shiftTick = 0
    }

    val oledOffset = when (shiftTick) {
        1 -> IntOffset(2, 0)
        2 -> IntOffset(2, 2)
        3 -> IntOffset(0, 2)
        else -> IntOffset(0, 0)
    }

    val badgeColor = when (activeState) {
        "on_call" -> Color(0xFFEF4444)
        "approval_needed" -> Color(0xFFF59E0B)
        "teams_notif" -> Color(0xFF818CF8)
        "working" -> Color(0xFF10B981)
        "media" -> palette.accent
        "overheated" -> Color(0xFFF97316)
        "sleeping" -> Color(0xFF64748B)
        else -> palette.accent
    }

    val moodLabel = when {
        customization.previewState != null -> "PREVIEW: ${customization.previewState.uppercase()}"
        connection != ConnectionStatus.CONNECTED -> "Waiting for ADB bridge..."
        else -> brain.moodTextFor(activeState, state.moodText, currentMediaPlaying)
    }

    val context = LocalContext.current
    var lastAlertNotifKey by remember { mutableStateOf<String?>(null) }

    // Sound alert on incoming notification (once per distinct notification)
    LaunchedEffect(state.notification, connection, customization.soundAlerts) {
        val n = state.notification
        if (n == null) {
            lastAlertNotifKey = null
            return@LaunchedEffect
        }
        val key = "${n.app}|${n.summary}"
        if (key != lastAlertNotifKey && connection == ConnectionStatus.CONNECTED && customization.soundAlerts) {
            lastAlertNotifKey = key
            try {
                val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                RingtoneManager.getRingtone(context, uri)?.play()
            } catch (_: Exception) {
                // Ignore if device audio is unavailable
            }
        }
    }

    // Distinct chime repeating every 5s while user input / approval is required
    LaunchedEffect(activeState, connection, customization.soundAlerts) {
        val isApproval = activeState == "approval_needed"
        val canPlay = connection == ConnectionStatus.CONNECTED || customization.previewState == "approval_needed"
        while (isApproval && canPlay && customization.soundAlerts) {
            try {
                val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85)
                tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 320)
                delay(400L)
                tg.release()
            } catch (_: Exception) {
                // Ignore if ToneGenerator fails
            }
            delay(4_600L)
        }
    }

    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .offset { oledOffset },
    ) {
        // Crisp Pixel Buffer Canvas
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures {
                        tapWakeNonce++
                        brain.triggerTapHappy()
                    }
                },
        ) {
            // Read frameTick so Compose redraws each frame
            @Suppress("UNUSED_VARIABLE")
            val tick = frameTick
            val img = bitmap.asImageBitmap()
            drawImage(
                image = img,
                dstSize = IntSize(size.width.toInt(), size.height.toInt()),
                filterQuality = FilterQuality.None,
            )
        }

        // Compact HUD Overlay
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.align(Alignment.TopStart),
            ) {
                StatusPill(
                    activeState = activeState,
                    connection = connection,
                    badgeColor = badgeColor,
                )
                if (isLandscape) {
                    SpeechBubble(
                        text = moodLabel,
                        borderColor = badgeColor,
                        showDismiss = state.notification != null && customization.previewState == null,
                        onDismiss = { onSendCommand("""{"cmd":"dismiss_notif"}""") },
                        modifier = Modifier.widthIn(max = 260.dp),
                    )
                }
            }

            IconButton(
                onClick = { showCustomizer = true },
                modifier = Modifier.align(Alignment.TopEnd),
            ) {
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = "Customize",
                    tint = Color(0xFFCBD5E1),
                )
            }

            if (!isLandscape) {
                SpeechBubble(
                    text = moodLabel,
                    borderColor = badgeColor,
                    showDismiss = state.notification != null && customization.previewState == null,
                    onDismiss = { onSendCommand("""{"cmd":"dismiss_notif"}""") },
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 54.dp)
                        .widthIn(max = 300.dp),
                )
            }

            if (isLandscape) {
                if (currentBackground.active) {
                    ActivityTicker(
                        background = currentBackground,
                        accentColor = palette.accent,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(top = 44.dp),
                    )
                }
                if (customization.showVitals && connection == ConnectionStatus.CONNECTED) {
                    VitalsText(
                        state = state,
                        modifier = Modifier.align(Alignment.BottomStart),
                    )
                }
                if (state.media.title != null || activeState == "media") {
                    MediaBar(
                        state = state,
                        accentColor = palette.accent,
                        onSendCommand = onSendCommand,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .widthIn(max = 310.dp),
                    )
                }
            } else {
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (state.media.title != null || activeState == "media") {
                        MediaBar(
                            state = state,
                            accentColor = palette.accent,
                            onSendCommand = onSendCommand,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (currentBackground.active) {
                        ActivityTicker(background = currentBackground, accentColor = palette.accent)
                    }
                    if (customization.showVitals && connection == ConnectionStatus.CONNECTED) {
                        VitalsText(state = state)
                    }
                }
            }
        }

        if (activeState == "approval_needed") {
            ApprovalBorderGlow(color = badgeColor)
        }

        if (dimAlpha > 0.005f) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = dimAlpha)),
            )
        }
    }

    if (showCustomizer) {
        CustomizerSheet(
            customization = customization,
            onUpdate = onUpdateCustomization,
            onDismiss = { showCustomizer = false },
        )
    }
}

@Composable
private fun StatusPill(
    activeState: String,
    connection: ConnectionStatus,
    badgeColor: Color,
    modifier: Modifier = Modifier,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .background(Color(0xD9111622))
            .border(1.dp, badgeColor.copy(alpha = 0.5f), RoundedCornerShape(20.dp))
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        val connColor = when (connection) {
            ConnectionStatus.CONNECTED -> Color(0xFF22C55E)
            ConnectionStatus.CONNECTING -> Color(0xFFF59E0B)
            ConnectionStatus.DISCONNECTED -> Color(0xFFEF4444)
        }
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(connColor),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = activeState.replace('_', ' ').uppercase(),
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 11.sp,
            color = badgeColor,
        )
    }
}

@Composable
private fun SpeechBubble(
    text: String,
    borderColor: Color,
    showDismiss: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xEB151B28))
            .border(1.dp, borderColor.copy(alpha = 0.65f), RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = text,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = Color(0xFFF1F5F9),
                textAlign = TextAlign.Start,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (showDismiss) {
                Spacer(Modifier.width(8.dp))
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Dismiss",
                    tint = Color(0xFF94A3B8),
                    modifier = Modifier
                        .size(16.dp)
                        .clickable { onDismiss() },
                )
            }
        }
    }
}

@Composable
private fun MediaBar(
    state: ThingState,
    accentColor: Color,
    onSendCommand: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xD9111622))
            .border(1.dp, Color(0xFF232C3F), RoundedCornerShape(14.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f),
        ) {
            Icon(
                imageVector = Icons.Default.MusicNote,
                contentDescription = null,
                tint = accentColor,
                modifier = Modifier.size(15.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = listOfNotNull(state.media.artist, state.media.title)
                    .joinToString(" - ")
                    .ifEmpty { "Media Player" },
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = Color(0xFFE2E8F0),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row {
            IconButton(
                onClick = { onSendCommand("""{"cmd":"media","action":"previous"}""") },
                modifier = Modifier.size(28.dp),
            ) {
                Icon(Icons.Default.SkipPrevious, null, tint = Color(0xFFCBD5E1), modifier = Modifier.size(16.dp))
            }
            IconButton(
                onClick = { onSendCommand("""{"cmd":"media","action":"play_pause"}""") },
                modifier = Modifier.size(28.dp),
            ) {
                Icon(
                    if (state.media.playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                    null,
                    tint = accentColor,
                    modifier = Modifier.size(16.dp),
                )
            }
            IconButton(
                onClick = { onSendCommand("""{"cmd":"media","action":"next"}""") },
                modifier = Modifier.size(28.dp),
            ) {
                Icon(Icons.Default.SkipNext, null, tint = Color(0xFFCBD5E1), modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun ApprovalBorderGlow(color: Color) {
    val transition = rememberInfiniteTransition(label = "approvalGlow")
    val pulse by transition.animateFloat(
        initialValue = 0.35f,
        targetValue = 0.95f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 850),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "approvalGlowAlpha",
    )

    Canvas(modifier = Modifier.fillMaxSize()) {
        val edge = 34.dp.toPx()
        val strokePx = 3.dp.toPx()
        val glow = color.copy(alpha = pulse * 0.6f)

        // Top edge
        drawRect(
            brush = Brush.verticalGradient(listOf(glow, Color.Transparent), 0f, edge),
            topLeft = Offset.Zero,
            size = Size(size.width, edge),
        )
        // Bottom edge
        drawRect(
            brush = Brush.verticalGradient(listOf(Color.Transparent, glow), size.height - edge, size.height),
            topLeft = Offset(0f, size.height - edge),
            size = Size(size.width, edge),
        )
        // Left edge
        drawRect(
            brush = Brush.horizontalGradient(listOf(glow, Color.Transparent), 0f, edge),
            topLeft = Offset.Zero,
            size = Size(edge, size.height),
        )
        // Right edge
        drawRect(
            brush = Brush.horizontalGradient(listOf(Color.Transparent, glow), size.width - edge, size.width),
            topLeft = Offset(size.width - edge, 0f),
            size = Size(edge, size.height),
        )
        // Crisp inner perimeter border
        drawRect(
            color = color.copy(alpha = pulse),
            topLeft = Offset(strokePx / 2f, strokePx / 2f),
            size = Size(size.width - strokePx, size.height - strokePx),
            style = Stroke(width = strokePx),
        )
    }
}

@Composable
private fun ActivityTicker(
    background: com.thething.app.model.BackgroundInfo,
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0x990A0D14))
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Text(
            text = "IN THE BACKGROUND",
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 9.sp,
            color = accentColor,
        )
        background.activities.take(4).forEach { act ->
            val icon = when (act.kind) {
                "download" -> "↓"
                "upload" -> "↑"
                "cpu" -> "⚙"
                "updating" -> "⟳"
                "disk" -> "▤"
                "charging" -> "⚡"
                else -> "•"
            }
            Text(
                text = "$icon ${act.label}",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = Color(0xFFE2E8F0),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun VitalsText(
    state: ThingState,
    modifier: Modifier = Modifier,
) {
    val batt = state.system.batteryPercent?.let { "$it%" } ?: "--"
    val plug = if (state.system.batteryPlugged) "+" else ""
    val wx = state.weather?.let { w ->
        val t = w.tempC?.let { "${it}°C " } ?: ""
        val c = w.condition.replaceFirstChar { it.uppercase() }
        val city = w.city?.let { " • $it" } ?: ""
        "  |  $t$c$city"
    } ?: ""
    Text(
        text = "CPU ${state.system.cpuPercent.toInt()}%  |  RAM ${state.system.ramPercent.toInt()}%  |  BAT $batt$plug$wx",
        fontFamily = FontFamily.Monospace,
        fontSize = 11.sp,
        color = Color(0xFF94A3B8),
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0x990A0D14))
            .padding(horizontal = 8.dp, vertical = 4.dp),
    )
}
