package com.thething.app.engine

import kotlin.math.abs
import kotlin.math.sin

/**
 * Coordinates The Thing's autonomous movement between stations in the room,
 * smooth walking/hopping, blinking, look-arounds, and environment reactions.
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

    // Hop arc state when getting onto/off desk or chair or beanbag
    private var hopping = false
    private var hopProgress = 0f
    private var hopStartX = 0f
    private var hopStartY = 0f
    private var hopEndX = 0f
    private var hopEndY = 0f

    fun triggerTapHappy() {
        tapHappyTimer = 1.6f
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
    ) {
        if (tapHappyTimer > 0f) tapHappyTimer -= dt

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

        // Natural blinking every ~3.5s
        rig.blinkTimer -= dt
        if (rig.blinkTimer <= 0f) {
            if (rig.isBlinking) {
                rig.isBlinking = false
                rig.blinkTimer = 3.0f + (t % 2.4f)
            } else {
                rig.isBlinking = true
                rig.blinkTimer = 0.13f
            }
        }

        // Idle activity cycling every 28s (calm, unhurried)
        if (activeState == "idle") {
            idleTimer += dt
            if (idleTimer >= 28f) {
                idleTimer = 0f
                currentIdleBehavior = (currentIdleBehavior + 1) % 5
            }
        } else {
            idleTimer = 0f
        }

        // Overlapping states: headphones stay on while coding, approving, or chilling!
        rig.headphonesOn = isMediaPlaying && activeState != "on_call" && activeState != "sleeping"
        env.isListeningMusic = isMediaPlaying
        env.weather = weatherCondition
        env.lampOn = activeState != "sleeping" && !dimLights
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
            "on_call" -> ScreenMode.CALL
            "media" -> ScreenMode.MUSIC
            "overheated" -> ScreenMode.HOT
            else -> if (baseLayer in listOf("coding", "terminal", "build_running", "testing")) ScreenMode.CODE else ScreenMode.IDLE
        }
        if (activeState == "working" || activeState == "approval_needed" || baseLayer in listOf("coding", "build_running", "testing")) {
            val mult = if (activeState == "approval_needed") 0.4f else codeSpeed.coerceIn(0.4f, 3.5f)
            env.codeScroll += dt * 2.2f * mult
        }
        env.mugOnDesk = !(activeState == "idle" && currentIdleBehavior == 1 && !hopping && abs(rig.x - room.chaiX) < 3f)

        // Determine target (x, y, arrivalPose)
        val (targetX, targetY, arrivalPose) = when (activeState) {
            "working" -> Triple(room.workX, room.deskSurfaceY, Pose.WORK)
            "approval_needed" -> Triple(room.workX + 8f, room.deskSurfaceY, Pose.APPROVAL)
            "teams_notif" -> Triple(room.phoneSpotX, room.deskSurfaceY, Pose.NOTIF)
            "media" -> Triple(room.guitarSpotX, room.floorY, Pose.MUSIC)
            "on_call" -> Triple(room.chairX, room.chairSeatY, Pose.CALL)
            "sleeping" -> Triple(room.beanCX, room.beanSeatY, Pose.SLEEP)
            "overheated" -> Triple(room.floorByChairX, room.floorY, Pose.HOT)
            else -> when (currentIdleBehavior % 5) {
                1 -> Triple(room.chaiX, room.deskSurfaceY, Pose.CHAI)
                2 -> Triple(room.floorByChairX, room.floorY, Pose.STRETCH)
                3 -> Triple(room.windowSpotX, room.floorY, Pose.WINDOW)
                4 -> Triple(room.guitarSpotX, room.floorY, Pose.MUSIC)
                else -> Triple(room.readX, room.floorY, Pose.IDLE)
            }
        }

        // Movement: either hopping onto/off elevated surfaces or walking along floor/desk
        if (hopping) {
            hopProgress += dt * 2.6f
            if (hopProgress >= 1f) {
                rig.x = hopEndX
                rig.y = hopEndY
                hopping = false
            } else {
                val p = hopProgress
                rig.x = hopStartX + (hopEndX - hopStartX) * p
                val linearY = hopStartY + (hopEndY - hopStartY) * p
                rig.y = linearY - sin(p * Math.PI).toFloat() * 10f
            }
            rig.pose = Pose.HOP
            return
        }

        val dx = targetX - rig.x
        val dy = targetY - rig.y

        // Need to change elevation? Hop onto/off desk/chair/beanbag!
        if (abs(dy) > 2f) {
            // Walk close to edge first if far away on floor
            if (abs(dx) > 26f && abs(rig.y - room.floorY) < 2f) {
                walkToward(targetX, dt)
                return
            }
            hopping = true
            hopProgress = 0f
            hopStartX = rig.x
            hopStartY = rig.y
            hopEndX = targetX
            hopEndY = targetY
            rig.facing = if (dx >= 0f) 1 else -1
            rig.pose = Pose.HOP
            return
        }

        if (abs(dx) > 1.2f) {
            walkToward(targetX, dt)
        } else {
            rig.x = targetX
            rig.y = targetY
            rig.pose = if (tapHappyTimer > 0f) Pose.HAPPY else arrivalPose
            if (arrivalPose == Pose.WINDOW) {
                rig.facing = 1
                rig.lookOffset = 1
            } else if (arrivalPose == Pose.WORK || arrivalPose == Pose.NOTIF) {
                rig.facing = -1
                rig.lookOffset = -1
            } else {
                rig.lookOffset = 0
            }
        }
    }

    private fun walkToward(targetX: Float, dt: Float) {
        val speed = 24f // virtual pixels per second
        val step = speed * dt
        val dx = targetX - rig.x
        rig.facing = if (dx >= 0f) 1 else -1
        if (abs(dx) <= step) {
            rig.x = targetX
        } else {
            rig.x += rig.facing * step
        }
        rig.pose = Pose.WALK
        rig.walkPhase += dt * 11f
    }

    fun moodTextFor(activeState: String, liveMood: String, isMediaPlaying: Boolean = false): String {
        val base = when {
            tapHappyTimer > 0f -> "Hehe! Ready when you are!"
            rig.pose == Pose.WALK || rig.pose == Pose.HOP -> "Walking over..."
            activeState == "idle" -> when (currentIdleBehavior % 5) {
                1 -> "Sipping warm chai at the desk..."
                2 -> "*big stretch*"
                3 -> "Watching the balcony lights..."
                4 -> "Jamming under the guitar"
                else -> "Chilling in your room"
            }
            else -> liveMood
        }
        return if (isMediaPlaying && activeState in listOf("working", "approval_needed", "teams_notif")) {
            "$base  ♪"
        } else {
            base
        }
    }
}
