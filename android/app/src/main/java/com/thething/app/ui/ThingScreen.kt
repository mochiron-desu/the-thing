package com.thething.app.ui

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Bitmap.CompressFormat
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.thething.app.audio.RetroSfx
import com.thething.app.engine.PixelBuffer
import com.thething.app.engine.Room
import com.thething.app.engine.RoomProp
import com.thething.app.engine.SceneBrain
import com.thething.app.engine.drawCharacter
import com.thething.app.model.ConnectionStatus
import com.thething.app.model.RecapInfo
import com.thething.app.model.ThingCustomization
import com.thething.app.model.ThingState
import kotlinx.coroutines.delay
import java.io.File
import java.io.FileOutputStream
import com.thething.app.ui.PixelPanel
import com.thething.app.ui.PixelText

@Composable
fun ThingScreen(
    state: ThingState,
    connection: ConnectionStatus,
    customization: ThingCustomization,
    onUpdateCustomization: (ThingCustomization) -> Unit,
    onSendCommand: (String) -> Unit,
    onSleepDimChanged: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    var showCustomizer by remember { mutableStateOf(false) }
    var activeInspector by remember { mutableStateOf<InspectorKind?>(null) }
    var cachedRecap by remember { mutableStateOf<RecapInfo?>(null) }
    var shiftTick by remember { mutableIntStateOf(0) }
    var frameTick by remember { mutableIntStateOf(0) }
    var tapWakeNonce by remember { mutableIntStateOf(0) }
    var tapWakeActive by remember { mutableStateOf(false) }
    var ledAlertOnceWake by remember { mutableStateOf(false) }

    if (state.recap.active) {
        cachedRecap = state.recap
    }

    val activeState = customization.previewState ?: state.primaryState

    LaunchedEffect(tapWakeNonce) {
        if (tapWakeNonce > 0) {
            tapWakeActive = true
            delay(6_000L)
            tapWakeActive = false
        }
    }

    val isDisconnected = connection != ConnectionStatus.CONNECTED && customization.previewState == null
    val isLedAlert = state.ledBoard.mode == "alert" && customization.previewState == null
    val isUrgentTrigger = activeState in listOf("on_call", "approval_needed", "water_reminder", "teams_notif") ||
        state.notification != null ||
        state.layers.reaction != null ||
        state.layers.overlay != "none" ||
        state.recap.active
    val isSleeping = activeState == "sleeping" || state.system.screenLocked || state.layers.base == "sleeping"
    val hasActiveTrigger = (!isDisconnected && (!isSleeping || isUrgentTrigger || (isLedAlert && !isSleeping))) ||
        (isLedAlert && ledAlertOnceWake) ||
        showCustomizer ||
        activeInspector != null ||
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
    var minuteOfDay by remember { mutableIntStateOf(room.currentMinuteOfDay()) }
    var debugWeather by remember { mutableStateOf<String?>(null) }
    var debugFrozen by remember { mutableStateOf(false) }
    var debugOverlay by remember { mutableStateOf(false) }
    var debugScreenshot by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        var refreshClockTicks = 0
        while (true) {
            delay(250L)
            refreshClockTicks++
            if (DebugControls.minuteOfDay != null) minuteOfDay = DebugControls.minuteOfDay!!
            else if (refreshClockTicks % 120 == 0) minuteOfDay = room.currentMinuteOfDay()
            debugWeather = DebugControls.weather
            debugFrozen = DebugControls.frozen
            debugOverlay = DebugControls.overlay
            debugScreenshot = DebugControls.screenshotRequested
        }
    }
    val bakeTimeBucket = minuteOfDay / 5
    val currentSunriseMin = state.weather?.sunriseMin
    val currentSunsetMin = state.weather?.sunsetMin
    val resolvedTheme = room.resolveTheme(
        customization.roomTheme,
        minuteOfDay,
        currentSunriseMin ?: 390,
        currentSunsetMin ?: 1095,
    )

    var currentWeatherCond by remember { mutableStateOf(state.weather?.condition ?: "clear") }
    currentWeatherCond = debugWeather ?: state.weather?.condition ?: "clear"

    val bakedLit = remember(resolvedTheme, bakeTimeBucket, currentWeatherCond, currentSunriseMin, currentSunsetMin, isSleeping) {
        room.bake(
            lit = true,
            theme = resolvedTheme,
            minuteOfDay = bakeTimeBucket * 5,
            weather = currentWeatherCond,
            sunriseMin = currentSunriseMin,
            sunsetMin = currentSunsetMin,
            curtainsClosed = isSleeping,
        )
    }
    val bakedNight = remember(resolvedTheme, bakeTimeBucket, currentWeatherCond, currentSunriseMin, currentSunsetMin, isSleeping) {
        room.bake(
            lit = false,
            theme = resolvedTheme,
            minuteOfDay = bakeTimeBucket * 5,
            weather = currentWeatherCond,
            sunriseMin = currentSunriseMin,
            sunsetMin = currentSunsetMin,
            curtainsClosed = isSleeping,
        )
    }
    val frameBuf = remember { PixelBuffer(room.w, room.h) }
    val bitmap = remember { Bitmap.createBitmap(room.w, room.h, Bitmap.Config.ARGB_8888) }
    LaunchedEffect(debugScreenshot) {
        if (debugScreenshot && context.isDebuggable()) {
            val file = File(context.filesDir, "the-thing-debug.png")
            FileOutputStream(file).use { bitmap.compress(CompressFormat.PNG, 100, it) }
            DebugControls.screenshotRequested = false
        }
    }

    // Keep env palette synced
    brain.env.accent = palette.accent.toArgb()
    brain.env.thingBody = palette.body.toArgb()

    var currentActiveState by remember { mutableStateOf(activeState) }
    currentActiveState = activeState

    var currentIsSleeping by remember { mutableStateOf(isSleeping) }
    currentIsSleeping = isSleeping

    var currentMediaPlaying by remember { mutableStateOf(state.media.playing) }
    currentMediaPlaying = state.media.playing || activeState == "media"

    var currentHasNotif by remember { mutableStateOf(state.notification != null) }
    currentHasNotif = state.notification != null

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

    var currentConnector by remember { mutableStateOf(state.connector) }
    currentConnector = if (connection == ConnectionStatus.CONNECTED) {
        state.connector
    } else {
        com.thething.app.model.ConnectorInfo()
    }

    var currentLedBoard by remember { mutableStateOf(state.ledBoard) }
    currentLedBoard = if (connection == ConnectionStatus.CONNECTED && customization.previewState == null) {
        state.ledBoard
    } else {
        com.thething.app.model.LedBoardInfo()
    }

    val latestShouldDim by rememberUpdatedState(shouldDimScreen)
    val latestTapWakeActive by rememberUpdatedState(tapWakeActive)
    val latestInspectorOpen by rememberUpdatedState(activeInspector != null)
    val latestMinuteOfDay by rememberUpdatedState(minuteOfDay)
    val latestSunriseMin by rememberUpdatedState(currentSunriseMin)
    val latestBakedLit by rememberUpdatedState(bakedLit)
    val latestBakedNight by rememberUpdatedState(bakedNight)
    val latestSunsetMin by rememberUpdatedState(currentSunsetMin)

    // Adaptive pixel engine loop: 30 FPS active, ~12.5 FPS thermally throttled, ~1.5 FPS dimmed
    LaunchedEffect(Unit) {
        var t = 0f
        var lastNs = System.nanoTime()
        var isPhoneWarm = false
        var lastThermalCheckMs = 0L

        while (true) {
            val nowNs = System.nanoTime()
            val rawDt = (nowNs - lastNs) / 1_000_000_000f
            lastNs = nowNs
            val dimmed = latestShouldDim
            val dt = if (dimmed) rawDt.coerceIn(0.01f, 0.25f) else rawDt.coerceIn(0.001f, 0.1f)
            if (!debugFrozen) t += rawDt.coerceIn(0.001f, 0.8f)

            val nowMs = nowNs / 1_000_000L
            if (!dimmed && nowMs - lastThermalCheckMs >= 5_000L) {
                lastThermalCheckMs = nowMs
                isPhoneWarm = isDeviceThermallyWarm(context)
            }

            val lyr = currentLayers
            val curMin = DebugControls.minuteOfDay ?: latestMinuteOfDay
            val curRise = latestSunriseMin
            val curSet = latestSunsetMin
            val curTheme = room.resolveTheme(customization.roomTheme, curMin, curRise ?: 390, curSet ?: 1095)
            brain.env.curtainsClosed = currentIsSleeping
            brain.env.connectorAvailable = currentConnector.available
            brain.env.connectorNodes = currentConnector.nodes
            brain.env.ledMode = currentLedBoard.mode
            brain.env.ledText = currentLedBoard.text
            val curWeather = debugWeather ?: currentWeatherCond
            if (!debugFrozen) brain.update(
                dt = dt,
                t = t,
                activeState = currentActiveState,
                isMediaPlaying = currentMediaPlaying || lyr.accessoryOverride == "headphones",
                hasNotification = currentHasNotif,
                weatherCondition = curWeather,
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
                reaction = lyr.reaction,
                minuteOfDay = curMin,
                sunriseMin = curRise,
                sunsetMin = curSet,
            )
            frameBuf.copyFrom(if (brain.env.lampOn) latestBakedLit else latestBakedNight)
            brain.env.windSpeedKmh = state.senses.windSpeedKmh ?: state.weather?.windSpeedKmh ?: 0f
            brain.env.windDirDeg = state.senses.windDirDeg ?: state.weather?.windDirDeg ?: 0
            brain.env.weatherCode = state.senses.weatherCode ?: state.weather?.weatherCode
            brain.env.agentPhase = DebugControls.agentPhase ?: state.senses.agentPhase
            brain.env.sessionMinutes = state.senses.sessionMinutes
            brain.env.filmGrain = customization.filmGrain
            DebugControls.pendingSpawnActor?.let { actorKind ->
                room.actors.spawn(actorKind, room.gapX0, room.gapX1)
                DebugControls.pendingSpawnActor = null
            }
            room.drawDynamic(frameBuf, t, brain.env, curTheme, curMin, curRise, curSet)
            room.drawContactShadow(frameBuf, brain.rig)
            drawCharacter(frameBuf, brain.rig, currentPalette, currentAccessory, t)
            room.drawCarry(frameBuf, brain.rig, brain.env)
            room.drawPostGrade(frameBuf, t, brain.env)

            bitmap.setPixels(frameBuf.data, 0, room.w, 0, 0, room.w, room.h)
            frameTick++

            val frameDelayMs = when {
                dimmed -> 650L // ~1.5 FPS gentle breathing in OLED-dimmed mode
                isPhoneWarm && !latestTapWakeActive && !latestInspectorOpen -> 80L // ~12.5 FPS thermal step-down
                else -> 33L // 30 FPS active interaction
            }
            delay(frameDelayMs)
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
        "water_reminder" -> Color(0xFF38BDF8)
        "teams_notif" -> Color(0xFF818CF8)
        "working" -> Color(0xFF10B981)
        "media" -> palette.accent
        "overheated" -> Color(0xFFF97316)
        "sleeping" -> Color(0xFF64748B)
        else -> palette.accent
    }

    // Read frameTick so transient speech / idle auto-fade updates smoothly with SceneBrain
    @Suppress("UNUSED_VARIABLE")
    val bubbleSyncTick = frameTick
    val isUrgentAlertState = activeState in listOf("on_call", "approval_needed", "water_reminder", "teams_notif")
    val showAwayRecapBubble = customization.previewState == null &&
        connection == ConnectionStatus.CONNECTED &&
        !isUrgentAlertState &&
        brain.transientSpeech == null &&
        state.recap.active &&
        !state.recap.summary.isNullOrBlank()

    val moodLabel: String? = when {
        customization.previewState != null -> "PREVIEW: ${customization.previewState.uppercase()}"
        connection != ConnectionStatus.CONNECTED -> "Waiting for ADB bridge..."
        isUrgentAlertState -> brain.moodTextFor(activeState, state.moodText, currentMediaPlaying) ?: state.moodText
        brain.transientSpeech != null -> brain.transientSpeech
        showAwayRecapBubble -> state.recap.summary
        else -> brain.moodTextFor(activeState, state.moodText, currentMediaPlaying)
    }
    val bubbleBorderColor = if (showAwayRecapBubble) Color(0xFF34D399) else badgeColor

    var lastAlertNotifKey by remember { mutableStateOf<String?>(null) }
    var lastLedAlertId by remember { mutableStateOf<String?>(null) }
    var lastReactionId by remember { mutableStateOf<String?>(null) }
    var lastConfetti by remember { mutableStateOf(false) }
    var lastStateForSfx by remember { mutableStateOf<String?>(null) }
    var lastConnForSfx by remember { mutableStateOf<ConnectionStatus?>(null) }

    // 8-bit connect / disconnect chirp
    LaunchedEffect(connection, customization.soundAlerts) {
        val prev = lastConnForSfx
        lastConnForSfx = connection
        if (prev == null || prev == connection || !customization.soundAlerts) return@LaunchedEffect
        when (connection) {
            ConnectionStatus.CONNECTED -> RetroSfx.playConnect()
            ConnectionStatus.DISCONNECTED -> if (prev == ConnectionStatus.CONNECTED) RetroSfx.playDisconnect()
            else -> {}
        }
    }

    // 8-bit alert on incoming notification (once per distinct notification)
    LaunchedEffect(state.notification, connection, customization.soundAlerts) {
        val n = state.notification
        if (n == null) {
            lastAlertNotifKey = null
            return@LaunchedEffect
        }
        val key = "${n.app}|${n.summary}"
        if (key != lastAlertNotifKey && connection == ConnectionStatus.CONNECTED && customization.soundAlerts) {
            lastAlertNotifKey = key
            RetroSfx.playNotification()
        }
    }

    // Persistent 8-bit buzzer for remote web alert (similar to water reminder):
    // - Unlocked + connected: repeats every 5s and keeps screen lit until dismissed.
    // - Locked or disconnected: plays once (if not yet played for this alert), briefly wakes, then dims back.
    LaunchedEffect(
        state.ledBoard.mode,
        state.ledBoard.alertId,
        state.ledBoard.buzzer,
        isSleeping,
        connection,
        customization.soundAlerts,
    ) {
        val lb = state.ledBoard
        if (lb.mode != "alert" || lb.alertId.isNullOrEmpty()) {
            lastLedAlertId = null
            ledAlertOnceWake = false
            return@LaunchedEffect
        }
        val canRepeat = connection == ConnectionStatus.CONNECTED && !isSleeping
        if (canRepeat) {
            ledAlertOnceWake = false
            lastLedAlertId = lb.alertId
            while (lb.buzzer && customization.soundAlerts) {
                RetroSfx.playBuzzer()
                delay(5_000L)
            }
        } else if (lb.alertId != lastLedAlertId) {
            lastLedAlertId = lb.alertId
            ledAlertOnceWake = true
            if (lb.buzzer && customization.soundAlerts) {
                RetroSfx.playBuzzer()
            }
            delay(2_500L)
            ledAlertOnceWake = false
        } else {
            ledAlertOnceWake = false
        }
    }

    // 8-bit fanfare / SFX on confetti & discrete reaction events
    LaunchedEffect(state.layers.reaction, state.layers.environment.confetti, connection, customization.soundAlerts) {
        val canPlay = connection == ConnectionStatus.CONNECTED && customization.soundAlerts
        val confetti = state.layers.environment.confetti
        if (confetti && !lastConfetti && canPlay) {
            RetroSfx.playConfetti()
        }
        lastConfetti = confetti

        val rx = state.layers.reaction
        if (rx == null || rx.id.isEmpty() || rx.id == lastReactionId) return@LaunchedEffect
        lastReactionId = rx.id
        if (!canPlay) return@LaunchedEffect

        when (rx.type) {
            "build.succeeded", "test.passed", "power.full", "agent.completed" -> if (!confetti) RetroSfx.playConfetti()
            "build.failed", "test.failed", "agent.failed", "wifi.disconnected", "adb.unauthorized", "node.offline" -> RetroSfx.playError()
            "fs.download_complete", "fs.new_music", "fs.new_image", "fs.file_created" -> RetroSfx.playItemPickup()
            "usb.attached", "adb.connected", "node.online" -> RetroSfx.playConnect()
            "node.failover" -> RetroSfx.playNotification()
        }
    }

    // 8-bit state transition chimes (call, overheated, sleep, wake)
    LaunchedEffect(activeState, connection, customization.soundAlerts) {
        val prev = lastStateForSfx
        lastStateForSfx = activeState
        val canPlay = connection == ConnectionStatus.CONNECTED || customization.previewState != null
        if (prev == null || prev == activeState || !canPlay || !customization.soundAlerts) return@LaunchedEffect
        when {
            activeState == "on_call" -> RetroSfx.playCall()
            activeState == "overheated" -> RetroSfx.playOverheated()
            activeState == "sleeping" -> RetroSfx.playSleep()
            prev == "sleeping" && activeState !in listOf("approval_needed", "water_reminder", "teams_notif") -> RetroSfx.playWake()
        }
    }

    // Distinct 8-bit chime repeating every 5s while user input / approval or water break is active
    LaunchedEffect(activeState, connection, customization.soundAlerts) {
        val isApproval = activeState == "approval_needed"
        val isWater = activeState == "water_reminder"
        val canPlay = connection == ConnectionStatus.CONNECTED || customization.previewState in listOf("approval_needed", "water_reminder")
        while ((isApproval || isWater) && canPlay && customization.soundAlerts) {
            if (isApproval) RetroSfx.playApproval() else RetroSfx.playWaterReminder()
            delay(5_000L)
        }
    }

    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    val latestState by rememberUpdatedState(state)
    val latestCustomization by rememberUpdatedState(customization)
    val latestOnSendCommand by rememberUpdatedState(onSendCommand)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .offset { oledOffset },
    ) {
        // Crisp Pixel Buffer Canvas with virtual-coordinate physical prop hotspots
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        tapWakeNonce++
                        val curState = latestState
                        val curCustom = latestCustomization
                        val vx = if (size.width > 0) (offset.x / size.width.toFloat()) * room.w else 108f
                        val vy = if (size.height > 0) (offset.y / size.height.toFloat()) * room.h else 50f
                        val prop = room.hitTestProp(vx, vy)

                        when (prop) {
                            RoomProp.MESH_MONITOR -> {
                                brain.onPropTapped(prop, vx, vy)
                                activeInspector = InspectorKind.MESH
                                if (curCustom.soundAlerts) RetroSfx.playPropTap()
                            }
                            RoomProp.LAPTOP -> {
                                brain.onPropTapped(prop, vx, vy)
                                activeInspector = InspectorKind.LAPTOP
                                if (curCustom.soundAlerts) RetroSfx.playPropTap()
                            }
                            RoomProp.PHONE_STAND -> {
                                brain.onPropTapped(prop, vx, vy)
                                activeInspector = InspectorKind.NOTIFICATIONS
                                if (curCustom.soundAlerts) RetroSfx.playPropTap()
                            }
                            RoomProp.WATER_BOTTLE -> {
                                brain.onPropTapped(prop, vx, vy)
                                activeInspector = InspectorKind.HYDRATION
                                if (curCustom.soundAlerts) RetroSfx.playPropTap()
                            }
                            RoomProp.DESK_LAMP -> {
                                brain.onPropTapped(prop, vx, vy)
                                if (curCustom.soundAlerts) RetroSfx.playLampToggle(brain.env.lampOn)
                            }
                            RoomProp.DESK_TOY -> {
                                brain.onPropTapped(prop, vx, vy)
                                if (curCustom.soundAlerts) RetroSfx.playToySqueak()
                            }
                            RoomProp.CHAI_MUG -> {
                                brain.onPropTapped(prop, vx, vy)
                                if (curCustom.soundAlerts) RetroSfx.playChaiSip()
                            }
                            RoomProp.GUITAR -> {
                                brain.onPropTapped(prop, vx, vy)
                                if (curCustom.soundAlerts) RetroSfx.playGuitarStrum()
                            }
                            RoomProp.LED_BOARD -> {
                                val wasAlert = curState.ledBoard.mode == "alert" && curCustom.previewState == null
                                brain.onPropTapped(prop, vx, vy)
                                if (wasAlert) {
                                    latestOnSendCommand("""{"cmd":"dismiss_led_alert"}""")
                                }
                                if (curCustom.soundAlerts) RetroSfx.playPropTap()
                            }
                            null -> {
                                if (curState.primaryState == "water_reminder" && curCustom.previewState == null) {
                                    latestOnSendCommand("""{"cmd":"dismiss_water"}""")
                                    if (curCustom.soundAlerts) RetroSfx.playWaterGulp()
                                } else {
                                    brain.triggerTapHappy(vx, vy)
                                    if (curCustom.soundAlerts) RetroSfx.playTapHappy()
                                }
                            }
                        }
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

        if (context.isDebuggable() && debugOverlay) {
            Text(
                text = "DEBUG  time=${DebugControls.minuteOfDay ?: minuteOfDay}  weather=${DebugControls.weather ?: currentWeatherCond}  frozen=${DebugControls.frozen}",
                color = Color(0xFFFFD166),
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                modifier = Modifier.align(Alignment.BottomStart).padding(8.dp),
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
                val canDismissBubble = customization.previewState == null &&
                    (state.notification != null || state.primaryState == "water_reminder" || showAwayRecapBubble)
                val onDismissBubble = {
                    when {
                        state.notification != null -> onSendCommand("""{"cmd":"dismiss_notif"}""")
                        state.primaryState == "water_reminder" -> {
                            onSendCommand("""{"cmd":"dismiss_water"}""")
                            if (customization.soundAlerts) RetroSfx.playWaterGulp()
                        }
                        showAwayRecapBubble -> onSendCommand("""{"cmd":"dismiss_recap"}""")
                    }
                }
                val onBubbleClick: (() -> Unit)? = if (showAwayRecapBubble) {
                    { activeInspector = InspectorKind.RECAP }
                } else null
                if (isLandscape) {
                    AnimatedVisibility(
                        visible = moodLabel != null,
                        enter = fadeIn(tween(180)) + scaleIn(tween(180), initialScale = 0.94f),
                        exit = fadeOut(tween(240)) + scaleOut(tween(240), targetScale = 0.94f),
                    ) {
                        SpeechBubble(
                            text = moodLabel ?: "",
                            borderColor = bubbleBorderColor,
                            showDismiss = canDismissBubble,
                            onDismiss = onDismissBubble,
                            onClick = onBubbleClick,
                            modifier = Modifier.widthIn(max = 285.dp),
                        )
                    }
                    if (state.primaryState == "water_reminder" && customization.previewState == null) {
                        WaterActionChip(onClick = onDismissBubble)
                    }
                }
            }

            Box(
                modifier = Modifier.align(Alignment.TopEnd).size(48.dp).clickable { showCustomizer = true }
                    .semantics { contentDescription = "Customize" },
                contentAlignment = Alignment.Center,
            ) { PixelGear(Color(0xFFCBD5E1)) }

            if (!isLandscape) {
                val canDismissPortrait = customization.previewState == null &&
                    (state.notification != null || state.primaryState == "water_reminder" || showAwayRecapBubble)
                val dismissPortrait = {
                    when {
                        state.notification != null -> onSendCommand("""{"cmd":"dismiss_notif"}""")
                        state.primaryState == "water_reminder" -> {
                            onSendCommand("""{"cmd":"dismiss_water"}""")
                            if (customization.soundAlerts) RetroSfx.playWaterGulp()
                        }
                        showAwayRecapBubble -> onSendCommand("""{"cmd":"dismiss_recap"}""")
                    }
                }
                val onPortraitBubbleClick: (() -> Unit)? = if (showAwayRecapBubble) {
                    { activeInspector = InspectorKind.RECAP }
                } else null
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 54.dp),
                ) {
                    AnimatedVisibility(
                        visible = moodLabel != null,
                        enter = fadeIn(tween(180)) + scaleIn(tween(180), initialScale = 0.94f),
                        exit = fadeOut(tween(240)) + scaleOut(tween(240), targetScale = 0.94f),
                    ) {
                        SpeechBubble(
                            text = moodLabel ?: "",
                            borderColor = bubbleBorderColor,
                            showDismiss = canDismissPortrait,
                            onDismiss = dismissPortrait,
                            onClick = onPortraitBubbleClick,
                            modifier = Modifier.widthIn(max = 310.dp),
                        )
                    }
                    if (state.primaryState == "water_reminder" && customization.previewState == null) {
                        WaterActionChip(onClick = dismissPortrait)
                    }
                }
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
                    Column(
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.align(Alignment.BottomStart),
                    ) {
                        if (currentConnector.available && currentConnector.nodes.isNotEmpty()) {
                            ConnectorNodesBar(
                                connector = currentConnector,
                                onClick = { activeInspector = InspectorKind.MESH },
                            )
                        }
                        VitalsText(state = state)
                    }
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
                        if (currentConnector.available && currentConnector.nodes.isNotEmpty()) {
                            ConnectorNodesBar(
                                connector = currentConnector,
                                onClick = { activeInspector = InspectorKind.MESH },
                            )
                        }
                        VitalsText(state = state)
                    }
                }
            }
        }

        if (activeState == "approval_needed" || activeState == "water_reminder" || isLedAlert) {
            ApprovalBorderGlow(
                color = if (isLedAlert) Color(0xFFEF4444) else badgeColor,
                urgent = isLedAlert,
            )
        }

        activeInspector?.let { kind ->
            RoomInspectorOverlay(
                kind = kind,
                state = state,
                cachedRecap = cachedRecap,
                connection = connection,
                accentColor = palette.accent,
                isLandscape = isLandscape,
                onSendCommand = onSendCommand,
                onPlayGulp = { if (customization.soundAlerts) RetroSfx.playWaterGulp() },
                onDismiss = { activeInspector = null },
            )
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
    val isOnCall = activeState == "on_call"
    val pillBg = if (isOnCall) Color(0xE6281016) else Color(0xD9111622)
    val pillBorder = if (isOnCall) Color(0xFFEF4444).copy(alpha = 0.8f) else badgeColor.copy(alpha = 0.5f)
    val dotColor = when {
        connection == ConnectionStatus.DISCONNECTED -> Color(0xFFEF4444)
        connection == ConnectionStatus.CONNECTING -> Color(0xFFF59E0B)
        isOnCall -> Color(0xFFEF4444)
        else -> Color(0xFF22C55E)
    }

    PixelPanel(
        modifier = modifier.height(26.dp),
        fill = pillBg,
        edge = pillBorder,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
        ) {
            Box(Modifier.size(5.dp).background(dotColor))
            Spacer(Modifier.width(7.dp))
            Text(
                text = activeState.replace('_', ' ').uppercase(),
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp,
                color = badgeColor,
            )
        }
    }
}

@Composable
private fun SpeechBubble(
    text: String,
    borderColor: Color,
    showDismiss: Boolean,
    onDismiss: () -> Unit,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    PixelPanel(
        modifier = modifier.then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        fill = Color(0xFF151B28), edge = borderColor.copy(alpha = 0.65f),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = text,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = Color(0xFFF1F5F9),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false).padding(horizontal = 9.dp, vertical = 7.dp),
            )
            if (showDismiss) {
                Spacer(Modifier.width(8.dp))
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Dismiss",
                    tint = Color(0xFFCBD5E1),
                    modifier = Modifier.size(18.dp).clickable { onDismiss() }.padding(end = 7.dp),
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
    PixelPanel(modifier = modifier.height(48.dp), fill = Color(0xFF111622), edge = Color(0xFF344158), visualHeight = 29.dp) {
      Row(
        modifier = Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f),
        ) {
            Icon(Icons.Default.MusicNote, contentDescription = null, tint = accentColor, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(6.dp))
            val label = listOfNotNull(state.media.artist, state.media.title)
                    .joinToString(" - ")
                    .ifEmpty { "Media Player" }
            Text(
                text = label,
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
                modifier = Modifier.size(48.dp),
            ) {
                Icon(Icons.Default.SkipPrevious, contentDescription = "Previous", tint = Color(0xFFCBD5E1), modifier = Modifier.size(16.dp))
            }
            IconButton(
                onClick = { onSendCommand("""{"cmd":"media","action":"play_pause"}""") },
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    if (state.media.playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = "Play or pause",
                    tint = accentColor,
                    modifier = Modifier.size(16.dp),
                )
            }
            IconButton(
                onClick = { onSendCommand("""{"cmd":"media","action":"next"}""") },
                modifier = Modifier.size(48.dp),
            ) {
                Icon(Icons.Default.SkipNext, contentDescription = "Next", tint = Color(0xFFCBD5E1), modifier = Modifier.size(16.dp))
            }
        }
      }
    }
}

@Composable
private fun WaterActionChip(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    PixelPanel(
        modifier = modifier.height(48.dp).clickable(onClick = onClick),
        fill = Color(0xFF075985),
        edge = Color(0xFF7DD3FC),
    ) {
        Text(
            "✓ DRANK WATER",
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 11.sp,
            color = Color.White,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 16.dp),
        )
    }
}

@Composable
private fun PixelGear(color: Color) {
    Canvas(Modifier.size(18.dp)) {
        val map = arrayOf("..###..", ".#...#.", "#..#..#", "#.#.#.#", "#..#..#", ".#...#.", "..###..")
        val cell = (size.width / 7f).toInt().coerceAtLeast(1).toFloat()
        for (y in map.indices) for (x in 0 until 7) if (map[y][x] == '#') {
            drawRect(color, Offset(x * cell, y * cell), Size(cell, cell))
        }
        drawRect(Color(0xFF111622), Offset(cell * 3, cell * 3), Size(cell, cell))
    }
}

@Composable
private fun ApprovalBorderGlow(color: Color, urgent: Boolean = false) {
    val transition = rememberInfiniteTransition(label = "approvalGlow")
    val pulse by transition.animateFloat(
        initialValue = if (urgent) 0.15f else 0.25f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (urgent) 260 else 480),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "approvalGlowAlpha",
    )

    val coreColor = if (urgent) Color(0xFFFFD0D0) else Color(0xFFFFF6E0)

    Canvas(modifier = Modifier.fillMaxSize()) {
        val unit = 3.dp.toPx().toInt().coerceAtLeast(1).toFloat()
        val columns = (size.width / unit).toInt()
        val rows = (size.height / unit).toInt()
        val solidBands = if (urgent) 4 else 3
        val ditherBands = 4
        val totalBands = solidBands + ditherBands
        val brightCells = (pulse * 4f).toInt().coerceIn(if (urgent) 2 else 1, 4)

        for (band in 0 until totalBands) {
            val isSolid = band < solidBands
            val alpha = if (isSolid) {
                if (urgent) {
                    (0.55f + 0.45f * pulse).coerceIn(0f, 1f)
                } else {
                    (0.45f + 0.50f * pulse).coerceIn(0f, 1f)
                }
            } else {
                val falloff = (band - solidBands + 1).toFloat() / (ditherBands + 1).toFloat()
                (pulse * (0.85f * (1f - falloff))).coerceAtLeast(0.10f)
            }
            val bandColor = if (isSolid && band < 2 && pulse > 0.72f) {
                androidx.compose.ui.graphics.lerp(color, coreColor, (pulse - 0.72f) / 0.28f * (if (urgent) 0.75f else 0.45f))
            } else {
                color
            }
            val tone = bandColor.copy(alpha = alpha)

            if (isSolid) {
                drawRect(tone, Offset(0f, band * unit), Size(size.width, unit))
                drawRect(tone, Offset(0f, size.height - (band + 1) * unit), Size(size.width, unit))
                drawRect(
                    tone,
                    Offset(band * unit, solidBands * unit),
                    Size(unit, (size.height - 2 * solidBands * unit).coerceAtLeast(0f)),
                )
                drawRect(
                    tone,
                    Offset(size.width - (band + 1) * unit, solidBands * unit),
                    Size(unit, (size.height - 2 * solidBands * unit).coerceAtLeast(0f)),
                )
            } else {
                for (x in 0 until columns) if ((x + band * 3) % 4 < brightCells) {
                    drawRect(tone, Offset(x * unit, band * unit), Size(unit, unit))
                    drawRect(tone, Offset(x * unit, size.height - (band + 1) * unit), Size(unit, unit))
                }
                for (y in totalBands until rows - totalBands) if ((y + band * 3) % 4 < brightCells) {
                    drawRect(tone, Offset(band * unit, y * unit), Size(unit, unit))
                    drawRect(tone, Offset(size.width - (band + 1) * unit, y * unit), Size(unit, unit))
                }
            }
        }
    }
}

@Composable
private fun ActivityTicker(
    background: com.thething.app.model.BackgroundInfo,
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    PixelPanel(modifier = modifier, fill = Color(0xFF0A0D14), edge = Color(0xFF30394A)) {
      Column(verticalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)) {
        Text("IN THE BACKGROUND", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 9.sp, color = accentColor, maxLines = 1)
        background.activities.take(4).forEach { act ->
            val icon = when (act.kind) { "download" -> "D"; "upload" -> "U"; "cpu" -> "C"; "updating" -> "R"; "disk" -> "K"; "charging" -> "P"; else -> "." }
            Text("$icon ${act.label}", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = Color(0xFFE2E8F0), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
      }
    }
}

@Composable
private fun ConnectorNodesBar(
    connector: com.thething.app.model.ConnectorInfo,
    onClick: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    PixelPanel(modifier = modifier.height(48.dp).clickable(onClick = onClick), fill = Color(0xFF0A0D14), edge = Color(0xFF30394A), visualHeight = 25.dp) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.height(48.dp).padding(horizontal = 8.dp)) {
        Text("MESH", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 9.sp, color = Color(0xFF38BDF8))
        connector.nodes.forEach { node ->
            val dotColor = if (node.online) Color(0xFF22C55E) else Color(0xFFEF4444)
            val mainMark = if (node.isMain) "*" else ""
            val ping = node.latencyMs?.let { if (it > 0f) " ${it.toInt()}ms" else "" } ?: ""
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(
                    modifier = Modifier.size(5.dp).background(dotColor),
                )
                Text("${node.name}$mainMark$ping", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = if (node.online) Color(0xFFE2E8F0) else Color(0xFFFCA5A5), maxLines = 1)
            }
        }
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
        " $t$c"
    } ?: ""
    Text(
        text = "CPU ${state.system.cpuPercent.toInt()}%  |  RAM ${state.system.ramPercent.toInt()}%  |  BAT $batt$plug$wx",
        fontFamily = FontFamily.Monospace,
        fontSize = 11.sp,
        color = Color(0xFFCBD5E1),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.clip(RoundedCornerShape(7.dp)).background(Color(0x990A0D14)).padding(horizontal = 8.dp, vertical = 4.dp),
    )
}

private fun isDeviceThermallyWarm(context: Context): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) {
            return true
        }
    }
    return try {
        val batt = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tenthsC = batt?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        tenthsC >= 390 // 39.0 C
    } catch (_: Exception) {
        false
    }
}
