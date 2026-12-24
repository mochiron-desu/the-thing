package com.thething.app.engine

import com.thething.app.model.BgActivity
import com.thething.app.model.ReactionInfo
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

enum class PropAction { CHAI_BREAK, GUITAR_JAM }

/**
 * Coordinates The Thing's autonomous movement between stations in the room,
 * smooth walking/hopping with anticipation & landing squash, 2D directional gaze,
 * expressive double-blinks, reaction expressions, and physical prop interactions.
 */
class SceneBrain(private val room: Room) {
    val rig = CharacterRig().apply {
        x = room.floorByChairX
        y = room.floorY
    }
    val env = RoomEnv()

    var currentIdleBehavior = 0
        private set
    private var idleTimer = 0f
    private var tapHappyTimer = 0f
    private var starCooldown = 14f

    // Temporary physical prop interaction (returns to previous activity on expiry)
    private var propAction: PropAction? = null
    private var propActionTimer = 0f

    // Temporary user-tap gaze target
    private var tapLookX = 0f
    private var tapLookY = 0f
    private var tapLookTimer = 0f

    // Smooth walk & hop kinematics
    private var walkMomentum = 0.4f
    private var hopping = false
    private var hopProgress = 0f // -0.16..0 = crouch anticipation, 0..1 = parabolic flight
    private var hopStartX = 0f
    private var hopStartY = 0f
    private var hopEndX = 0f
    private var hopEndY = 0f
    private var landingSquash = 0f

    // Reaction tone & temporary contextual speech bubble
    private var lastReactionId = ""
    private var moodToneTimer = 0f
    var transientSpeech: String? = null
        private set
    private var transientSpeechTimer = 0f

    // Background-activity showcase (idle + user away)
    private var bgIndex = 0
    private var bgTimer = 0f
    private var goingToWindow = true
    private var carryDwell = 0f
    var currentBgLabel: String? = null
        private set

    private val pileDropX get() = room.pileX + 9f
    private val chargerSpotX = 68f

    fun triggerTapHappy(vx: Float? = null, vy: Float? = null, phrase: String = "Hehe! Ready when you are!") {
        tapHappyTimer = 1.8f
        landingSquash = 0.24f
        if (vx != null && vy != null) lookAtPoint(vx, vy, 2.4f)
        sayTemporarily(phrase, 3.6f)
    }

    fun lookAtPoint(vx: Float, vy: Float, durationSec: Float = 2.4f) {
        tapLookX = vx
        tapLookY = vy
        tapLookTimer = durationSec
    }

    fun sayTemporarily(text: String, durationSec: Float = 4.2f) {
        transientSpeech = text
        transientSpeechTimer = durationSec
    }

    fun onPropTapped(prop: RoomProp, vx: Float, vy: Float): Boolean {
        env.activePropFlash = prop
        env.propFlashTimer = 0.55f
        val (cx, cy) = room.propCenter(prop)
        lookAtPoint(cx, cy, 3.0f)

        return when (prop) {
            RoomProp.DESK_LAMP -> {
                val next = !env.lampOn
                env.lampOverride = next
                env.lampOn = next
                sayTemporarily(if (next) "Clicked the desk lamp on" else "Dimmed the desk lamp", 3.4f)
                true
            }
            RoomProp.DESK_TOY -> {
                env.toyBounceTimer = 1.6f
                tapHappyTimer = 1.5f
                landingSquash = 0.22f
                sayTemporarily("Boop! Desk buddy says hi", 3.6f)
                true
            }
            RoomProp.CHAI_MUG -> {
                propAction = PropAction.CHAI_BREAK
                propActionTimer = 9.5f
                sayTemporarily("Grabbing a quick warm chai!", 4.2f)
                true
            }
            RoomProp.GUITAR -> {
                propAction = PropAction.GUITAR_JAM
                propActionTimer = 9.5f
                env.guitarStrumTimer = 9.5f
                sayTemporarily("Strumming a quick riff!", 4.2f)
                true
            }
            RoomProp.MESH_MONITOR -> {
                sayTemporarily("Inspecting peer mesh...", 2.8f)
                false
            }
            RoomProp.LAPTOP -> {
                sayTemporarily("Checking laptop vitals...", 2.8f)
                false
            }
            RoomProp.PHONE_STAND -> {
                sayTemporarily("Checking recent pings...", 2.8f)
                false
            }
            RoomProp.WATER_BOTTLE -> {
                sayTemporarily("Checking hydration schedule...", 2.8f)
                false
            }
            RoomProp.LED_BOARD -> {
                val txt = env.ledText.ifBlank { "CHILL" }
                sayTemporarily(if (env.ledMode == "alert") "Cleared LED alert!" else "LED Board: $txt", 3.2f)
                env.ledMode == "alert"
            }
        }
    }

    fun update(
        dt: Float,
        t: Float,
        activeState: String,
        isMediaPlaying: Boolean = false,
        hasNotification: Boolean = false,
        weatherCondition: String = "clear",
        codeSpeed: Float = 1f,
        deskClutter: Int = 0,
        chargingLed: Boolean = false,
        batteryLow: Boolean = false,
        heatShimmer: Boolean = false,
        dimLights: Boolean = false,
        confetti: Boolean = false,
        baseLayer: String = "idle",
        bgActive: Boolean = false,
        bgActivities: List<BgActivity> = emptyList(),
        reaction: ReactionInfo? = null,
        minuteOfDay: Int = room.currentMinuteOfDay(),
        sunriseMin: Int? = null,
        sunsetMin: Int? = null,
    ) {
        if (tapHappyTimer > 0f) tapHappyTimer = (tapHappyTimer - dt).coerceAtLeast(0f)
        if (tapLookTimer > 0f) tapLookTimer = (tapLookTimer - dt).coerceAtLeast(0f)
        if (env.propFlashTimer > 0f) {
            env.propFlashTimer = (env.propFlashTimer - dt).coerceAtLeast(0f)
            if (env.propFlashTimer <= 0f) env.activePropFlash = null
        }
        if (env.toyBounceTimer > 0f) env.toyBounceTimer = (env.toyBounceTimer - dt).coerceAtLeast(0f)
        if (env.guitarStrumTimer > 0f) env.guitarStrumTimer = (env.guitarStrumTimer - dt).coerceAtLeast(0f)
        if (transientSpeechTimer > 0f) {
            transientSpeechTimer = (transientSpeechTimer - dt).coerceAtLeast(0f)
            if (transientSpeechTimer <= 0f) transientSpeech = null
        }
        if (moodToneTimer > 0f) {
            moodToneTimer = (moodToneTimer - dt).coerceAtLeast(0f)
            if (moodToneTimer <= 0f) rig.moodTone = 0
        }
        if (propActionTimer > 0f) {
            propActionTimer = (propActionTimer - dt).coerceAtLeast(0f)
            if (propActionTimer <= 0f) propAction = null
        }

        // Urgent states immediately pre-empt cosmetic prop interactions
        val isUrgent = activeState in listOf("on_call", "approval_needed", "water_reminder", "teams_notif", "sleeping")
        if (isUrgent && propAction != null) {
            propAction = null
            propActionTimer = 0f
            env.guitarStrumTimer = 0f
        }
        // Reset lamp override automatically when entering sleep so bedroom stays dark
        if (activeState == "sleeping" && env.lampOverride == true) {
            env.lampOverride = null
        }

        handleDiscreteReaction(reaction)

        val dayPeriod = room.dayPeriodFor(minuteOfDay, sunriseMin ?: 390, sunsetMin ?: 1095)
        val isCalmPeriod = dayPeriod == DayPeriod.NIGHT || dayPeriod == DayPeriod.MORNING

        // Pick which background activity to act out (rotate every 20s when several are running)
        val showBg = activeState == "idle" && propAction == null && bgActive && bgActivities.isNotEmpty()
        val bg: BgActivity? = if (showBg) {
            bgTimer += dt
            if (bgTimer >= 20f) {
                bgTimer = 0f
                bgIndex++
            }
            bgActivities[bgIndex % bgActivities.size]
        } else {
            bgTimer = 0f
            null
        }
        val bgKind = bg?.kind
        if (bgKind != env.bgKind) {
            goingToWindow = bgKind == "download"
            carryDwell = 0f
            env.carrying = false
        }
        env.bgKind = bgKind
        env.bgIntensity = bg?.intensity ?: 0f
        currentBgLabel = bg?.label

        // Occasional shooting star in the balcony window (when clear)
        if (env.shootingStar >= 0f) {
            env.shootingStar += dt * 0.8f
            if (env.shootingStar > 1.2f) env.shootingStar = -1f
        } else if (weatherCondition == "clear") {
            starCooldown -= dt
            if (starCooldown <= 0f) {
                env.shootingStar = 0f
                starCooldown = 22f + (t % 15f)
            }
        }

        // Expressive natural blinking with occasional quick double-blink
        rig.blinkTimer -= dt
        if (rig.blinkTimer <= 0f) {
            if (rig.isBlinking) {
                rig.isBlinking = false
                if (rig.pendingSecondBlink) {
                    rig.pendingSecondBlink = false
                    rig.blinkTimer = 0.09f
                } else {
                    rig.blinkTimer = (if (isCalmPeriod) 3.4f else 2.8f) + (t % 2.3f)
                }
            } else {
                rig.isBlinking = true
                rig.blinkTimer = 0.12f
                if (((t * 10f).toInt() % 4) == 0 && !rig.pendingSecondBlink) {
                    rig.pendingSecondBlink = true
                }
            }
        }

        // Idle activity cycling (calmer cadence in early morning & night)
        val idleSlots = if (env.connectorAvailable && env.connectorNodes.isNotEmpty()) 6 else 5
        val idleCycleSec = if (isCalmPeriod) 34f else 26f
        if (activeState == "idle" && propAction == null) {
            idleTimer += dt
            if (idleTimer >= idleCycleSec) {
                idleTimer = 0f
                val step = 1 + ((t * 7f).toInt() % (idleSlots - 1)).coerceAtLeast(0)
                currentIdleBehavior = (currentIdleBehavior + step) % idleSlots
            }
        } else if (activeState != "idle") {
            idleTimer = 0f
        }

        // Overlapping states: headphones stay on while coding, approving, or chilling
        rig.headphonesOn = isMediaPlaying && activeState != "on_call" && activeState != "sleeping"
        env.isListeningMusic = isMediaPlaying
        env.weather = weatherCondition
        env.primaryState = activeState
        val autoLamp = activeState != "sleeping"
        env.lampOn = env.lampOverride ?: autoLamp
        env.phoneAlert = hasNotification || activeState == "teams_notif"
        env.deskClutter = deskClutter
        env.chargingLed = chargingLed
        env.batteryLow = batteryLow
        env.heatShimmer = heatShimmer
        env.confetti = confetti
        env.screen = when (activeState) {
            "sleeping" -> ScreenMode.OFF
            "working" -> ScreenMode.CODE
            "approval_needed" -> ScreenMode.APPROVAL
            "water_reminder" -> ScreenMode.WATER
            "on_call" -> ScreenMode.CALL
            "media" -> ScreenMode.MUSIC
            "overheated" -> ScreenMode.HOT
            else -> when (bgKind) {
                "cpu" -> ScreenMode.BG_CPU
                "disk" -> ScreenMode.BG_DISK
                "updating" -> ScreenMode.BG_UPDATE
                "download", "upload" -> ScreenMode.BG_NET
                else -> if (baseLayer in listOf("coding", "terminal", "build_running", "testing")) ScreenMode.CODE else ScreenMode.IDLE
            }
        }
        if (bgKind != null) env.bgPhase += dt * (0.6f + env.bgIntensity * 2.4f)
        if (activeState == "working" || activeState == "approval_needed" || baseLayer in listOf("coding", "build_running", "testing")) {
            val mult = if (activeState == "approval_needed") 0.4f else codeSpeed.coerceIn(0.4f, 3.5f)
            env.codeScroll += dt * 2.2f * mult
        }

        val meshOffline = env.connectorAvailable && env.connectorNodes.any { !it.online }
        val inspectingMesh = activeState == "idle" && propAction == null && bgKind == null &&
            (meshOffline || (idleSlots == 6 && currentIdleBehavior % 6 == 5))

        val doingChai = propAction == PropAction.CHAI_BREAK ||
            (activeState == "idle" && propAction == null && !inspectingMesh && currentIdleBehavior % idleSlots == 1)
        env.mugOnDesk = !(doingChai && !hopping && abs(rig.x - room.chaiX) < 3f)

        // Determine target (x, y, arrivalPose)
        val (targetX, targetY, arrivalPose) = when {
            isUrgent -> urgentTarget(activeState)
            propAction == PropAction.CHAI_BREAK -> Triple(room.chaiX, room.chairSeatY, Pose.CHAI)
            propAction == PropAction.GUITAR_JAM -> Triple(room.guitarSpotX, room.floorY, Pose.GUITAR)
            activeState == "working" -> Triple(room.workX, room.deskSurfaceY, Pose.WORK)
            activeState == "media" -> Triple(room.guitarSpotX, room.floorY, Pose.MUSIC)
            activeState == "overheated" -> Triple(room.floorByChairX, room.floorY, Pose.HOT)
            bgKind != null -> bgTarget(bgKind)
            inspectingMesh -> Triple(room.meshSpotX, room.deskSurfaceY, Pose.IDLE)
            else -> when (currentIdleBehavior % idleSlots) {
                1 -> Triple(room.chaiX, room.chairSeatY, Pose.CHAI)
                2 -> Triple(room.floorByChairX, room.floorY, Pose.STRETCH)
                3 -> Triple(room.windowSpotX, room.floorY, Pose.WINDOW)
                4 -> Triple(room.guitarSpotX, room.floorY, Pose.MUSIC)
                else -> Triple(room.readX, room.floorY, Pose.IDLE)
            }
        }

        // Decay landing squash smoothly
        landingSquash += (0f - landingSquash) * min(1f, dt * 9f)

        // Smooth hop with crouch anticipation (-0.16..0) -> flight (0..1) -> landing cushion
        if (hopping) {
            hopProgress += dt * 2.5f
            if (hopProgress < 0f) {
                // Anticipation crouch before liftoff
                rig.x = hopStartX
                rig.y = hopStartY
                rig.pose = Pose.IDLE
                rig.squash = -0.34f
            } else if (hopProgress >= 1f) {
                rig.x = hopEndX
                rig.y = hopEndY
                hopping = false
                landingSquash = -0.30f
                rig.squash = landingSquash
            } else {
                val p = hopProgress
                val easeP = p * p * (3f - 2f * p)
                rig.x = hopStartX + (hopEndX - hopStartX) * easeP
                val linearY = hopStartY + (hopEndY - hopStartY) * p
                rig.y = linearY - sin(p * PI).toFloat() * 10.5f
                rig.pose = Pose.HOP
                rig.squash = (0.26f * (1f - abs(p - 0.35f) * 1.5f)).coerceIn(-0.1f, 0.28f)
            }
            updatePostureAndGaze(dt, t, arrivalPose, targetX, inspectingMesh, hasNotification)
            return
        }

        val dx = targetX - rig.x
        val dy = targetY - rig.y

        // Elevation change: walk close on floor first, then crouch & hop
        if (abs(dy) > 2f) {
            if (abs(dx) > 24f && abs(rig.y - room.floorY) < 2f) {
                walkToward(targetX, dt, isCalmPeriod)
                rig.squash = landingSquash
                updatePostureAndGaze(dt, t, arrivalPose, targetX, inspectingMesh, hasNotification)
                return
            }
            hopping = true
            hopProgress = -0.16f
            hopStartX = rig.x
            hopStartY = rig.y
            hopEndX = targetX
            hopEndY = targetY
            rig.facing = if (dx >= 0f) 1 else -1
            rig.squash = -0.25f
            walkMomentum = 0.4f
            updatePostureAndGaze(dt, t, arrivalPose, targetX, inspectingMesh, hasNotification)
            return
        }

        if (abs(dx) > 1.0f) {
            walkToward(targetX, dt, isCalmPeriod)
            rig.squash = landingSquash
        } else {
            rig.x = targetX
            rig.y = targetY
            walkMomentum = 0.4f
            rig.pose = if (tapHappyTimer > 0f && arrivalPose != Pose.SLEEP) Pose.HAPPY else arrivalPose
            rig.squash = landingSquash
            if (bgKind == "download" || bgKind == "upload") onCarryArrival(bgKind, dt)
        }

        updatePostureAndGaze(dt, t, arrivalPose, targetX, inspectingMesh, hasNotification)
    }

    private fun urgentTarget(activeState: String): Triple<Float, Float, Pose> = when (activeState) {
        "approval_needed" -> Triple(room.workX + 1.5f, room.deskSurfaceY, Pose.APPROVAL)
        "water_reminder" -> Triple(room.bottleSpotX, room.deskSurfaceY, Pose.WATER)
        "teams_notif" -> Triple(room.phoneSpotX, room.deskSurfaceY, Pose.NOTIF)
        "on_call" -> Triple(room.chairX, room.chairSeatY, Pose.CALL)
        "sleeping" -> Triple(room.beanCX, room.beanSeatY, Pose.SLEEP)
        else -> Triple(room.workX, room.deskSurfaceY, Pose.WORK)
    }

    private fun updatePostureAndGaze(
        dt: Float,
        t: Float,
        arrivalPose: Pose,
        targetX: Float,
        inspectingMesh: Boolean,
        hasNotification: Boolean,
    ) {
        val atTarget = !hopping && abs(rig.x - targetX) <= 1.2f && rig.pose != Pose.WALK
        val wantSit = if (atTarget && (arrivalPose == Pose.CALL || arrivalPose == Pose.CHAI)) 1f else 0f
        rig.sitAmount += (wantSit - rig.sitAmount) * min(1f, dt * 6.5f)

        val wantCurl = if (atTarget && arrivalPose == Pose.SLEEP) 1f else 0f
        rig.sleepCurl += (wantCurl - rig.sleepCurl) * min(1f, dt * 3.8f)

        // Contextual 2D gaze target in virtual room coordinates
        val headCenterY = rig.y - 13.3f
        val (fx, fy, tiltTarget) = when {
            tapLookTimer > 0f -> Triple(tapLookX, tapLookY, ((tapLookX - rig.x) / 28f).coerceIn(-1f, 1f))
            env.ledMode == "alert" -> Triple(123f, 21f, 0.35f)
            rig.pose == Pose.WALK || hopping -> Triple(rig.x + rig.facing * 18f, headCenterY, rig.facing * 0.2f)
            arrivalPose == Pose.WORK || arrivalPose == Pose.APPROVAL -> Triple(50f, 41f, -0.35f)
            inspectingMesh -> Triple(88f, 37f, 0.45f)
            arrivalPose == Pose.NOTIF || hasNotification -> Triple(27f, 52f, -0.4f)
            arrivalPose == Pose.WATER -> Triple(21f, 50f, -0.35f)
            arrivalPose == Pose.WINDOW -> Triple(191f, 36f, 0.35f)
            arrivalPose == Pose.GUITAR -> Triple(33f, 28f, -0.25f)
            arrivalPose == Pose.MUSIC -> Triple(rig.x + sin(t * 2.2f) * 8f, headCenterY - 2f, sin(t * 2.6f) * 0.45f)
            arrivalPose == Pose.CHAI -> Triple(102f, 52f, -0.2f)
            else -> Triple(rig.x + sin(t * 0.65f) * 9f, headCenterY + sin(t * 0.45f) * 3f, sin(t * 0.65f) * 0.25f)
        }

        if (atTarget && tapLookTimer <= 0f) {
            rig.facing = when {
                arrivalPose == Pose.WINDOW || inspectingMesh -> 1
                arrivalPose == Pose.WORK || arrivalPose == Pose.NOTIF || arrivalPose == Pose.WATER -> -1
                else -> rig.facing
            }
        } else if (tapLookTimer > 0f && atTarget && abs(tapLookX - rig.x) > 4f) {
            rig.facing = if (tapLookX >= rig.x) 1 else -1
        }

        val targetGX = ((fx - rig.x) / 14f).coerceIn(-1.5f, 1.5f)
        val targetGY = ((fy - headCenterY) / 14f).coerceIn(-1.0f, 1.0f)
        val lerpRate = min(1f, dt * 8.5f)
        rig.gazeX += (targetGX - rig.gazeX) * lerpRate
        rig.gazeY += (targetGY - rig.gazeY) * lerpRate
        rig.headTilt += (tiltTarget - rig.headTilt) * min(1f, dt * 6f)
        rig.lookOffset = when {
            rig.gazeX > 0.45f -> 1
            rig.gazeX < -0.45f -> -1
            else -> 0
        }
    }

    private fun handleDiscreteReaction(rx: ReactionInfo?) {
        if (rx == null || rx.id.isEmpty() || rx.id == lastReactionId) return
        lastReactionId = rx.id
        when (rx.type) {
            "build.succeeded" -> {
                rig.moodTone = 1; moodToneTimer = 4.0f; landingSquash = 0.28f
                sayTemporarily("Build passed! Clean ship.", 4.5f)
            }
            "test.passed" -> {
                rig.moodTone = 1; moodToneTimer = 4.0f; landingSquash = 0.28f
                sayTemporarily("All tests green!", 4.5f)
            }
            "agent.completed" -> {
                val who = reactionAgentName(rx)
                rig.moodTone = 1; moodToneTimer = 3.8f; landingSquash = 0.24f
                sayTemporarily("$who finished its run!", 4.5f)
            }
            "power.full" -> {
                rig.moodTone = 1; moodToneTimer = 3.2f
                sayTemporarily("Battery charged to 100%", 4.0f)
            }
            "build.failed" -> {
                rig.moodTone = -1; moodToneTimer = 4.5f; landingSquash = -0.22f
                sayTemporarily("Oof, build failed.", 4.8f)
            }
            "test.failed" -> {
                rig.moodTone = -1; moodToneTimer = 4.5f; landingSquash = -0.22f
                sayTemporarily("A test just broke...", 4.8f)
            }
            "node.offline" -> {
                rig.moodTone = -1; moodToneTimer = 4.2f
                sayTemporarily("Mesh alert: a peer node dropped", 4.5f)
            }
            "node.online" -> {
                rig.moodTone = 1; moodToneTimer = 3.0f
                sayTemporarily("Peer node back on the mesh!", 4.0f)
            }
            "node.failover" -> {
                sayTemporarily("Mesh switched active main node", 4.2f)
            }
            "fs.download_complete" -> {
                rig.moodTone = 1; moodToneTimer = 2.8f
                sayTemporarily("Download finished!", 3.8f)
            }
        }
    }

    /** Agent display name from the reaction payload, falling back to the event source. */
    private fun reactionAgentName(rx: ReactionInfo): String {
        val fromData = rx.data?.get("agent")?.jsonPrimitive?.contentOrNull?.trim()
        if (!fromData.isNullOrEmpty()) return fromData
        return when (rx.source.lowercase()) {
            "codex" -> "Codex"
            "freebuff" -> "FreeBuff"
            else -> "Antigravity"
        }
    }

    private fun bgTarget(kind: String): Triple<Float, Float, Pose> = when (kind) {
        "download", "upload" -> {
            if (goingToWindow) Triple(room.windowSpotX - 4f, room.floorY, Pose.IDLE)
            else Triple(pileDropX, room.floorY, Pose.IDLE)
        }
        "charging" -> Triple(chargerSpotX, room.deskSurfaceY, Pose.IDLE)
        else -> Triple(room.workX, room.deskSurfaceY, Pose.WORK)
    }

    private fun onCarryArrival(kind: String, dt: Float) {
        carryDwell += dt
        if (carryDwell < 0.7f) return
        carryDwell = 0f
        val atPile = !goingToWindow
        if (kind == "download") {
            env.carrying = !atPile
            if (atPile) env.boxPile = if (env.boxPile >= 5) 2 else env.boxPile + 1
        } else {
            env.carrying = atPile
            if (atPile) env.boxPile = (env.boxPile - 1).coerceAtLeast(1)
        }
        goingToWindow = atPile
    }

    private fun walkToward(targetX: Float, dt: Float, isCalmPeriod: Boolean) {
        walkMomentum = (walkMomentum + dt * 4.5f).coerceAtMost(1f)
        val dx = targetX - rig.x
        val arrivalEase = (abs(dx) / 4.5f).coerceIn(0.45f, 1f)
        val baseSpeed = if (isCalmPeriod) 21.5f else 24.5f
        val speed = baseSpeed * walkMomentum * arrivalEase
        val step = speed * dt
        rig.facing = if (dx >= 0f) 1 else -1
        if (abs(dx) <= step) {
            rig.x = targetX
        } else {
            rig.x += rig.facing * step
        }
        rig.pose = Pose.WALK
        rig.walkPhase += dt * (10.5f * walkMomentum * arrivalEase).coerceAtLeast(5.5f)
    }

    /** Returns persistent/active status text, or null during quiet idle moments after initial settle. */
    fun moodTextFor(activeState: String, liveMood: String, isMediaPlaying: Boolean = false): String? {
        transientSpeech?.let { return it }

        val idleSlots = if (env.connectorAvailable && env.connectorNodes.isNotEmpty()) 6 else 5
        val offlineNode = if (env.connectorAvailable) env.connectorNodes.firstOrNull { !it.online } else null

        val base: String? = when {
            tapHappyTimer > 0f -> "Hehe! Ready when you are!"
            propAction == PropAction.CHAI_BREAK -> "Sipping warm chai on break..."
            propAction == PropAction.GUITAR_JAM -> "Jamming a quick guitar riff!"
            (rig.pose == Pose.WALK || rig.pose == Pose.HOP) && currentBgLabel != null -> currentBgLabel
            currentBgLabel != null -> currentBgLabel
            activeState == "idle" && offlineNode != null -> "Mesh alert: ${offlineNode.name} offline"
            activeState == "idle" && liveMood == "At the Desk" -> "At the Desk"
            activeState == "idle" -> {
                // Expressive, not chatty: show idle activity thought briefly at the start of each cycle, then rest quietly
                if (idleTimer > 8.5f) null
                else when (currentIdleBehavior % idleSlots) {
                    1 -> "Sipping warm chai in the chair..."
                    2 -> "*big stretch*"
                    3 -> "Watching the balcony sky..."
                    4 -> "Vibing under the guitar"
                    5 -> "Mesh check: ${env.connectorNodes.count { it.online }}/${env.connectorNodes.size} online"
                    else -> "Chilling on your desk"
                }
            }
            else -> liveMood
        } ?: return null

        return if (isMediaPlaying && activeState in listOf("working", "approval_needed", "teams_notif")) {
            "$base  ♪"
        } else {
            base
        }
    }
}
