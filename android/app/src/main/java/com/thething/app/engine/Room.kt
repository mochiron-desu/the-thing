package com.thething.app.engine

import com.thething.app.model.ConnectorNode
import com.thething.app.world.ActorManager
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

enum class ScreenMode { OFF, IDLE, CODE, APPROVAL, WATER, CALL, MUSIC, HOT, BG_CPU, BG_DISK, BG_UPDATE, BG_NET }

enum class DayPeriod { MORNING, AFTERNOON, EVENING, NIGHT }

enum class RoomProp {
    MESH_MONITOR,
    LAPTOP,
    PHONE_STAND,
    WATER_BOTTLE,
    CHAI_MUG,
    GUITAR,
    DESK_LAMP,
    DESK_TOY,
    LED_BOARD,
}

private data class TimeKeyframe(
    val minute: Int,
    val wall: Int,
    val skyTop: Int,
    val skyBot: Int,
    val building: Int,
    val ambientLit: Float,
    val ambientUnlit: Float,
    val lampWeight: Float,
    val balconyCol: Int,
    val balconyStrength: Float,
    val starAlpha: Float,
    val cityLights: Boolean,
)

private data class TimeLighting(
    val wall: Int,
    val skyTop: Int,
    val skyBot: Int,
    val building: Int,
    val ambientLit: Float,
    val ambientUnlit: Float,
    val lampWeight: Float,
    val balconyCol: Int,
    val balconyStrength: Float,
    val starAlpha: Float,
    val fairyGlow: Float,
    val cityLights: Boolean,
)

private val CONFETTI_COLS = intArrayOf(
    c(0xFFFACC15), // royal gold
    c(0xFF4ADE80), // emerald
    c(0xFF38BDF8), // cyan
    c(0xFFF472B6), // magenta
    c(0xFFFB923C), // tangerine
    c(0xFFC084FC), // violet
    c(0xFFFFFFFF), // diamond sparkle
)
private val TOWER_RGB_COLS = intArrayOf(
    c(0xFF10B981), c(0xFF38BDF8), c(0xFF8B5CF6), c(0xFFEF4444),
)

class RoomEnv {
    var lampOn = true
    var lampOverride: Boolean? = null // null = automatic, true/false = user toggled
    var screen = ScreenMode.IDLE
    var codeScroll = 0f
    var phoneAlert = false
    var mugOnDesk = true
    var shootingStar = -1f
    var isListeningMusic = false
    var weather = "clear"
    var weatherCode: Int? = null
    var windSpeedKmh = 0f
    var windDirDeg = 0
    var agentPhase: String = "idle"
    var sessionMinutes: Float = 0f
    var filmGrain: Boolean = false
    var curtainsClosed: Boolean = false
    var accent = c(0xFF38BDF8)
    var thingBody = c(0xFF4BE8B0)
    var deskClutter = 0
    var chargingLed = false
    var batteryLow = false
    var routerOk = true
    var heatShimmer = false
    var confetti = false

    // Prop interaction visual feedback
    var activePropFlash: RoomProp? = null
    var propFlashTimer = 0f
    var toyBounceTimer = 0f
    var guitarStrumTimer = 0f

    // Background-activity showcase
    var bgKind: String? = null
    var bgIntensity = 0f
    var bgPhase = 0f
    var carrying = false
    var boxPile = 2

    // Telegram-Antigravity-Connector peer mesh nodes
    var connectorAvailable = false
    var connectorNodes: List<ConnectorNode> = emptyList()

    // Hanging LED ticker board below AC
    var ledMode: String = "info"
    var ledText: String = "CHILL"
    var primaryState: String = "idle"
}

/**
 * Pixel room modelled on Mochi's actual room: wooden desk with raised laptop,
 * mech keyboard, phone stand, steel bottle, chai mug, bar lamp, closed Legion,
 * wall-mounted red guitar, pencil mandala, AC unit, navy satin curtains with a
 * balcony gap full of fairy lights, black mesh chair and a beanbag.
 * Virtual resolution: w x 100.
 */
class Room(val w: Int, val h: Int) {
    val actors = ActorManager()
    private var lastDynamicT = -1f
    // ----- Layout (virtual pixels) -----
    val seamY = 79
    val floorY = 89f
    val deskX0 = 18
    val deskX1 = 118
    val deskSurfaceY = 58f
    val chairX = 131f
    val chairSeatY = 75f
    val floorByChairX = 143f
    val deskEdgeX = 112f
    val beanX0 = 158
    val beanCX = 168f
    val beanSeatY = 84f
    val curtainX0 = 146
    val gapX0 = 178
    val gapX1 = 200

    val workX = 67.5f
    val phoneSpotX = 37f
    val bottleSpotX = 32f
    val meshSpotX = 70f
    val chaiX = 131f
    val guitarSpotX = 34f
    val windowSpotX = 189f
    val readX = 137f
    val pileX = 96

    private val lampX = 89f
    private val lampY = 25f

    val scrX = 41; val scrY = 35; val scrW = 19; val scrH = 11
    val monX = 74; val monY = 28; val monW = 28; val monH = 20
    val monScrX = 75; val monScrY = 29; val monScrW = 26; val monScrH = 16
    val phScrX = 25; val phScrY = 49; val phScrW = 4; val phScrH = 7
    val mugX = 95; val mugY = 54
    private val clockX = 54; private val clockY = 15
    private val ledX = 109; private val ledY = 17; private val ledW = 29; private val ledH = 9

    private val stars = listOf(
        3 to 12, 9 to 15, 6 to 21, 12 to 25, 2 to 30, 10 to 33, 5 to 37,
    )

    // ----- Theme & Location-Aware Time-of-Day Evolution -----
    fun currentMinuteOfDay(clock: WorldClock = SystemWorldClock): Int =
        ((clock.localHourFloat() * 60f).toInt() % 1440 + 1440) % 1440

    fun dayPeriodFor(
        minuteOfDay: Int = currentMinuteOfDay(),
        sunriseMin: Int = 390,
        sunsetMin: Int = 1095,
    ): DayPeriod {
        val m = ((minuteOfDay % 1440) + 1440) % 1440
        val rise = sunriseMin.coerceIn(240, 540)
        val set = sunsetMin.coerceIn(900, 1290)
        return when {
            m in (rise - 45) until (rise + 120) -> DayPeriod.MORNING
            m in (rise + 120) until (set - 65) -> DayPeriod.AFTERNOON
            m in (set - 65) until (set + 55) -> DayPeriod.EVENING
            else -> DayPeriod.NIGHT
        }
    }

    fun resolveTheme(
        theme: String,
        minuteOfDay: Int = currentMinuteOfDay(),
        sunriseMin: Int = 390,
        sunsetMin: Int = 1095,
    ): String = when (theme) {
        "lofi_night" -> "night"
        "auto" -> {
            val m = ((minuteOfDay % 1440) + 1440) % 1440
            val rise = sunriseMin.coerceIn(240, 540)
            val set = sunsetMin.coerceIn(900, 1290)
            when {
                m in (rise - 45) until (rise + 35) -> "dawn"
                m in (rise + 35) until (set - 55) -> "day"
                m in (set - 55) until (set + 45) -> "sunset"
                else -> "night"
            }
        }
        else -> theme
    }

    private fun buildKeyframes(sunriseMin: Int, sunsetMin: Int): List<TimeKeyframe> {
        val rise = sunriseMin.coerceIn(240, 540)
        val set = sunsetMin.coerceIn(900, 1290)
        val noon = ((rise + set) / 2).coerceIn(rise + 90, set - 90)
        val lateCut = 1380 // 23:00 local time: room lights off, only desk lamp + fairy lights
        val eveningMid = (set + 45).coerceAtMost(lateCut - 20)
        val preLate = (lateCut - 10).coerceAtLeast(eveningMid + 5)

        return listOf(
            // Late night (00:00 .. pre-dawn): desk lamp only indoors, dark room + stars/fairy lights outside
            TimeKeyframe(0,          c(0xFF312D3B), c(0xFF030614), c(0xFF101738), c(0xFF070A18), 0.28f, 0.18f, 1.45f, c(0xFF6A88D8), 0.00f, 1.00f, true),
            TimeKeyframe(rise - 55,  c(0xFF34303E), c(0xFF05081A), c(0xFF161D42), c(0xFF090D1E), 0.32f, 0.22f, 1.35f, c(0xFF6A88D8), 0.03f, 0.92f, true),
            // Dawn / Sunrise anchored to local sunriseMin
            TimeKeyframe(rise,       c(0xFF5D505C), c(0xFF3D3B73), c(0xFFF2A58C), c(0xFF231F3A), 0.82f, 0.64f, 0.84f, c(0xFFFFB978), 0.16f, 0.30f, true),
            TimeKeyframe(rise + 75,  c(0xFF82796D), c(0xFF5389C8), c(0xFFFBE0B4), c(0xFF7B859A), 0.98f, 0.82f, 0.56f, c(0xFFFFD58A), 0.15f, 0.00f, false),
            // Afternoon / Solar noon
            TimeKeyframe(noon,       c(0xFF8B8377), c(0xFF5D93CF), c(0xFFC2DDF2), c(0xFF8C95A8), 1.02f, 0.88f, 0.36f, c(0xFFDCEBFF), 0.09f, 0.00f, false),
            // Sunset anchored to local sunsetMin: room lights + desk lamp on
            TimeKeyframe(set - 55,   c(0xFF796A60), c(0xFF4F78B8), c(0xFFF6C28E), c(0xFF686E82), 0.94f, 0.78f, 0.68f, c(0xFFFFC17A), 0.13f, 0.05f, false),
            TimeKeyframe(set,        c(0xFF523D46), c(0xFF2E2252), c(0xFFE88754), c(0xFF1D1830), 0.92f, 0.65f, 0.95f, c(0xFFFF9452), 0.14f, 0.35f, true),
            TimeKeyframe(eveningMid, c(0xFF463D4A), c(0xFF070C20), c(0xFF1E244D), c(0xFF0A0E20), 0.92f, 0.52f, 0.98f, c(0xFFFFD9A8), 0.06f, 0.88f, true),
            // Room lights stay on until 22:50, then dim to desk-lamp-only at 23:00
            TimeKeyframe(preLate,    c(0xFF463D4A), c(0xFF050819), c(0xFF161C40), c(0xFF080C1B), 0.90f, 0.44f, 1.02f, c(0xFFFFD9A8), 0.04f, 0.96f, true),
            TimeKeyframe(lateCut,    c(0xFF312D3B), c(0xFF030614), c(0xFF101738), c(0xFF070A18), 0.28f, 0.18f, 1.45f, c(0xFF6A88D8), 0.00f, 1.00f, true),
        ).sortedBy { it.minute }
    }

    private fun computeLighting(
        theme: String,
        minuteOfDay: Int,
        weather: String,
        sunriseMin: Int = 390,
        sunsetMin: Int = 1095,
    ): TimeLighting {
        val m = ((minuteOfDay % 1440) + 1440) % 1440
        val isLateNight = m >= 1380 || m < (sunriseMin.coerceIn(240, 540) - 55)

        val base = if (theme != "auto") {
            when (theme) {
                "day" -> TimeLighting(c(0xFF70685E), c(0xFF5D93CF), c(0xFFB9D7EE), c(0xFF8C95A8), 1.02f, 0.88f, 0.38f, c(0xFFDCEBFF), 0.09f, 0f, 0.12f, false)
                "dawn" -> TimeLighting(c(0xFF62555E), c(0xFF3D3B73), c(0xFFF2A58C), c(0xFF28223E), 0.86f, 0.68f, 0.80f, c(0xFFFFC285), 0.15f, 0.25f, 0.55f, true)
                "sunset" -> TimeLighting(c(0xFF503C46), c(0xFF2E2252), c(0xFFE58A5C), c(0xFF1A162B), 0.80f, 0.60f, 1.08f, c(0xFFFF9452), 0.16f, 0.35f, 0.85f, true)
                "cyber" -> TimeLighting(c(0xFF21253A), c(0xFF080420), c(0xFF3A1460), c(0xFF0A081E), 0.62f, 0.44f, 1.25f, c(0xFFA855F7), 0.08f, 0.85f, 1.0f, true)
                else -> if (isLateNight) {
                    TimeLighting(c(0xFF312D3B), c(0xFF030614), c(0xFF101738), c(0xFF070A18), 0.28f, 0.18f, 1.45f, c(0xFF6A88D8), 0.00f, 1.0f, 1.0f, true)
                } else {
                    TimeLighting(c(0xFF383341), c(0xFF050919), c(0xFF1A2046), c(0xFF0A0E20), 0.58f, 0.40f, 1.24f, c(0xFF6A88D8), 0.08f, 0.95f, 1.0f, true)
                }
            }
        } else {
            val frames = buildKeyframes(sunriseMin, sunsetMin)
            var k0 = frames.last()
            var k1 = frames.first()
            var span = (1440 - k0.minute) + k1.minute
            var elapsed = if (m >= k0.minute) m - k0.minute else (1440 - k0.minute) + m

            for (i in 0 until frames.size - 1) {
                val a = frames[i]
                val b = frames[i + 1]
                if (m in a.minute..b.minute) {
                    k0 = a
                    k1 = b
                    span = (b.minute - a.minute).coerceAtLeast(1)
                    elapsed = m - a.minute
                    break
                }
            }
            val u = (elapsed.toFloat() / span.toFloat()).coerceIn(0f, 1f)
            val s = u * u * (3f - 2f * u)
            val starA = k0.starAlpha + (k1.starAlpha - k0.starAlpha) * s
            val fairy = (0.10f + starA * 0.90f).coerceIn(0.10f, 1.0f)
            TimeLighting(
                wall = lerpColor(k0.wall, k1.wall, s),
                skyTop = lerpColor(k0.skyTop, k1.skyTop, s),
                skyBot = lerpColor(k0.skyBot, k1.skyBot, s),
                building = lerpColor(k0.building, k1.building, s),
                ambientLit = k0.ambientLit + (k1.ambientLit - k0.ambientLit) * s,
                ambientUnlit = k0.ambientUnlit + (k1.ambientUnlit - k0.ambientUnlit) * s,
                lampWeight = k0.lampWeight + (k1.lampWeight - k0.lampWeight) * s,
                balconyCol = lerpColor(k0.balconyCol, k1.balconyCol, s),
                balconyStrength = k0.balconyStrength + (k1.balconyStrength - k0.balconyStrength) * s,
                starAlpha = starA,
                fairyGlow = if (m >= sunsetMin.coerceIn(900, 1290) - 20 || m < sunriseMin.coerceIn(240, 540)) max(0.75f, fairy) else fairy,
                cityLights = if (s < 0.5f) k0.cityLights else k1.cityLights,
            )
        }

        // Subtle overcast/rain atmospheric softening
        val overcast = when (weather) {
            "storm" -> 0.42f
            "rain" -> 0.30f
            "fog", "cloudy" -> 0.18f
            "snow" -> 0.15f
            else -> 0f
        }
        if (overcast <= 0f) return base
        val slate = c(0xFF475569)
        return base.copy(
            wall = lerpColor(base.wall, c(0xFF3F4452), overcast * 0.30f),
            skyTop = lerpColor(base.skyTop, slate, overcast * 0.5f),
            skyBot = lerpColor(base.skyBot, c(0xFF64748B), overcast * 0.45f),
            ambientLit = base.ambientLit * (1f - overcast * 0.10f),
            ambientUnlit = base.ambientUnlit * (1f - overcast * 0.12f),
            balconyStrength = base.balconyStrength * (1f - overcast * 0.45f),
            starAlpha = base.starAlpha * (1f - overcast).coerceAtLeast(0f),
        )
    }

    /** Non-overlapping virtual pixel hit-test for interactive physical props in the room. */
    fun hitTestProp(vx: Float, vy: Float): RoomProp? {
        val x = vx.toInt()
        val y = vy.toInt()
        return when {
            x in 108..138 && y in 16..26 -> RoomProp.LED_BOARD
            x in 73..101 && y in 27..52 -> RoomProp.MESH_MONITOR
            x in 39..62 && y in 32..58 -> RoomProp.LAPTOP
            x in 24..30 && y in 47..59 -> RoomProp.PHONE_STAND
            x in 16..23 && y in 42..59 -> RoomProp.WATER_BOTTLE
            x in 93..101 && y in 53..59 -> RoomProp.CHAI_MUG
            x in 25..38 && y in 4..44 -> RoomProp.GUITAR
            (x in 76..106 && y in 19..26) || (x in 102..107 && y in 27..58) -> RoomProp.DESK_LAMP
            x in 31..36 && y in 52..59 -> RoomProp.DESK_TOY
            else -> null
        }
    }

    fun propCenter(prop: RoomProp): Pair<Float, Float> = when (prop) {
        RoomProp.LED_BOARD -> 123f to 21f
        RoomProp.MESH_MONITOR -> 88f to 37f
        RoomProp.LAPTOP -> 50f to 41f
        RoomProp.PHONE_STAND -> 27f to 52f
        RoomProp.WATER_BOTTLE -> 21f to 50f
        RoomProp.CHAI_MUG -> 96.5f to 55.5f
        RoomProp.GUITAR -> 33f to 28f
        RoomProp.DESK_LAMP -> 90f to 24f
        RoomProp.DESK_TOY -> 33f to 55.5f
    }

    // =========================================================
    // BAKE (static layers)
    // =========================================================
    fun bake(
        lit: Boolean,
        theme: String,
        minuteOfDay: Int = currentMinuteOfDay(),
        weather: String = "clear",
        sunriseMin: Int? = null,
        sunsetMin: Int? = null,
        curtainsClosed: Boolean = false,
    ): PixelBuffer {
        val rise = sunriseMin ?: 390
        val set = sunsetMin ?: 1095
        val b = PixelBuffer(w, h)
        val lt = computeLighting(theme, minuteOfDay, weather, rise, set)
        drawWalls(b, lt.wall)
        drawMandala(b, lt.wall)
        drawWallDressing(b)
        drawClockFace(b)
        drawAC(b)
        drawShelf(b)
        drawGuitar(b)
        drawWindowOutside(b, lt)
        drawCurtains(b, curtainsClosed)
        drawFloor(b, lt.wall)
        drawRug(b)
        drawDesk(b)
        drawUnderDesk(b)
        drawDeskItems(b)
        drawChair(b)
        drawBeanbag(b)
        applyEnvironmentLighting(b, lit, lt, minuteOfDay, rise, set, weather, curtainsClosed)
        // Lamp LED strip drawn after light so it stays crisp
        b.hline(79, 100, 24, if (lit) c(0xFFFFF4D8) else c(0xFF3A3A44))
        if (lit) b.hline(81, 98, 25, c(0xFFFFE2A8))
        return b
    }

    /** Render one complete frame without Android UI dependencies. */
    fun render(
        clock: WorldClock,
        primaryState: String = "idle",
        weather: String = "clear",
        ledMode: String = "info",
        ledText: String = "CHILL",
    ): IntArray {
        val minute = ((clock.localHourFloat() * 60f).toInt() % 1440 + 1440) % 1440
        val theme = resolveTheme("auto", minute)
        val closed = primaryState == "sleeping"
        val env = RoomEnv().apply {
            this.primaryState = primaryState
            this.weather = weather
            this.ledMode = ledMode
            this.ledText = ledText
            this.curtainsClosed = closed
            screen = if (closed) ScreenMode.OFF else ScreenMode.IDLE
            lampOn = !closed
        }
        val frame = bake(
            lit = env.lampOn,
            theme = theme,
            minuteOfDay = minute,
            weather = weather,
            curtainsClosed = closed,
        )
        drawDynamic(frame, clock.nowMs() / 1000f, env, theme, minute)
        return frame.data.copyOf()
    }

    private fun drawWalls(b: PixelBuffer, wall: Int) {
        val wallL = lerpColor(wall, BLACK, 0.25f)
        for (y in 0 until seamY) {
            val g = min(1f, y / (seamY * 0.6f))
            val cw = lerpColor(lerpColor(wall, BLACK, 0.3f), wall, g)
            val cl = lerpColor(lerpColor(wallL, BLACK, 0.3f), wallL, g)
            for (x in 0 until w) b.set(x, y, if (x < 12) cl else cw)
        }
        b.vline(12, 0, seamY, lerpColor(wall, BLACK, 0.5f))
        b.vline(13, 0, seamY, lerpColor(wall, BLACK, 0.2f))
        b.rect(0, 0, w, 2, lerpColor(wall, BLACK, 0.55f))
    }

    private fun drawMandala(b: PixelBuffer, wall: Int) {
        val ink = lerpColor(RoomPalette.shade(wall, 1), RoomPalette.wall[2], 0.30f)
        val cx = 124f; val cy = 30f
        fun ring(r: Float) {
            val n = (r * 7).toInt()
            for (i in 0 until n) {
                val a = i * 2 * PI / n
                b.set((cx + cos(a) * r).roundToInt(), (cy + sin(a) * r).roundToInt(), ink)
            }
        }
        ring(19f); ring(16f); ring(9f); ring(5f); ring(1.5f)
        for (k in 0 until 24) {
            val a0 = k * PI / 12; val a1 = a0 + PI / 24; val a2 = a0 + PI / 12
            b.line((cx + cos(a0) * 16f).roundToInt(), (cy + sin(a0) * 16f).roundToInt(),
                (cx + cos(a1) * 19f).roundToInt(), (cy + sin(a1) * 19f).roundToInt(), ink)
            b.line((cx + cos(a1) * 19f).roundToInt(), (cy + sin(a1) * 19f).roundToInt(),
                (cx + cos(a2) * 16f).roundToInt(), (cy + sin(a2) * 16f).roundToInt(), ink)
        }
        for (k in 0 until 8) {
            val a = k * PI / 4
            b.line((cx + cos(a) * 5f).roundToInt(), (cy + sin(a) * 5f).roundToInt(),
                (cx + cos(a) * 9f).roundToInt(), (cy + sin(a) * 9f).roundToInt(), ink)
            val am = a + PI / 8
            b.set((cx + cos(am) * 13f).roundToInt(), (cy + sin(am) * 13f).roundToInt(), ink)
        }
    }

    private fun drawWallDressing(b: PixelBuffer) {
        // Slim fluorescent tube on the open wall, matching the real room fixture.
        b.rect(5, 9, 34, 2, c(0xFF8B877F))
        b.hline(6, 37, 9, c(0xFFE6E0D4))
        b.hline(6, 37, 10, c(0xFFC4C0B8))
        b.rect(4, 9, 2, 3, c(0xFF4F4B48)); b.rect(38, 9, 2, 3, c(0xFF4F4B48))
        // Four tiny polaroids and a hanging line on the open left wall.
        b.line(2, 16, 22, 19, c(0xFF7A6871))
        val photoXs = intArrayOf(3, 9, 15, 20)
        val photoYs = intArrayOf(19, 22, 23, 26)
        for (i in photoXs.indices) {
            val x = photoXs[i]; val y = photoYs[i]
            b.rect(x, y, 5, 7, c(0xFFE0D7C8))
            b.rect(x + 1, y + 1, 3, 3, intArrayOf(c(0xFF596B7A), c(0xFFB97B54), c(0xFF586B53), c(0xFF6B5478))[i])
            b.set(x + 2, y + 2, c(0xFFF2C57C))
            b.hline(x + 1, x + 3, y + 5, c(0xFF9B8B7C))
        }

        // Narrow pegboard beside the mandala with three tools and a couple of notes.
        b.rect(137, 43, 8, 12, c(0xFF29283A))
        b.rect(138, 44, 6, 10, c(0xFF3A3548))
        b.vline(139, 45, 51, RoomPalette.metal[2]); b.vline(141, 46, 52, RoomPalette.metal[3])
        b.line(143, 45, 143, 51, c(0xFFC98B4E))
        b.rect(138, 53, 2, 2, c(0xFFE3A868)); b.rect(142, 53, 2, 2, c(0xFFD8C687))
    }

    private fun drawClockFace(b: PixelBuffer) {
        b.ellipse(clockX + 0.5f, clockY + 0.5f, 5.6f, 5.6f, c(0xFF24212B))
        b.ellipse(clockX + 0.5f, clockY + 0.5f, 4.6f, 4.6f, c(0xFFE8E0CE))
        b.set(clockX, clockY - 4, c(0xFF6B6370)); b.set(clockX, clockY + 4, c(0xFF6B6370))
        b.set(clockX - 4, clockY, c(0xFF6B6370)); b.set(clockX + 4, clockY, c(0xFF6B6370))
        b.blendRect(clockX - 4, clockY + 6, 10, 1, BLACK, 0.25f)
    }

    private fun drawAC(b: PixelBuffer) {
        b.rect(98, 3, 28, 7, c(0xFFD6D2C9))
        b.hline(98, 125, 3, c(0xFFEAE6DE))
        b.hline(99, 124, 8, c(0xFF8E8A82))
        b.hline(98, 125, 9, c(0xFFA8A49B))
        b.set(101, 5, c(0xFFB94A3A))
        b.blendRect(98, 10, 28, 1, BLACK, 0.3f)
        b.line(124, 10, 126, 16, c(0xFFCFC9BE)) // drain pipe
    }

    private fun drawShelf(b: PixelBuffer) {
        b.hline(112, 128, 52, c(0xFFD9D1C2))
        b.hline(112, 128, 53, c(0xFF8F887C))
        b.set(114, 54, c(0xFF8F887C)); b.set(126, 54, c(0xFF8F887C))
        // sunflower pot
        b.rect(114, 49, 4, 3, c(0xFFEDE7DA)); b.hline(114, 117, 51, c(0xFFC9C1B2))
        b.vline(116, 45, 48, c(0xFF3F7A3A))
        b.set(115, 47, c(0xFF5AA34E)); b.set(117, 46, c(0xFF5AA34E))
        b.ellipse(116.5f, 44f, 1.8f, 1.8f, c(0xFFF2C230))
        b.set(116, 44, c(0xFF6B3B1E))
        // tiny red figurine + mini frame
        b.rect(121, 50, 2, 2, c(0xFFB3202A)); b.set(121, 49, c(0xFFE04C55))
        b.rect(124, 47, 3, 5, c(0xFF2A2630)); b.rect(125, 48, 1, 3, c(0xFF6E8FB8))
    }

    private fun drawGuitar(b: PixelBuffer) {
        val gx = 32f
        val edge = c(0xFF4A0B12); val red = c(0xFFA41E28); val burst = c(0xFFD2443C)
        b.set(32, 4, c(0xFF8E8A84)); b.set(33, 4, c(0xFF8E8A84))           // wall hook
        b.rect(31, 5, 4, 5, c(0xFF2A1810))                                   // headstock
        b.set(30, 6, c(0xFFD8D8D8)); b.set(30, 8, c(0xFFD8D8D8))
        b.set(35, 6, c(0xFFD8D8D8)); b.set(35, 8, c(0xFFD8D8D8))
        b.rect(32, 10, 2, 15, c(0xFF2B1A12))                                 // fretboard
        var f = 12; while (f < 25) { b.hline(32, 33, f, c(0xFF8C7A62)); f += 3 }
        // body: upper + lower bout with sunburst
        b.ellipse(gx + 1f, 29f, 5.2f, 4.6f, edge)
        b.ellipse(gx + 1f, 36.5f, 6.8f, 5.8f, edge)
        b.ellipse(gx + 1f, 29f, 4.3f, 3.8f, red)
        b.ellipse(gx + 1f, 36.5f, 5.9f, 5.0f, red)
        b.ellipse(gx + 1f, 34.5f, 3.4f, 3.6f, burst)
        b.ellipse(gx + 1f, 31f, 1.9f, 1.9f, c(0xFFE8E0D0))                    // rosette
        b.ellipse(gx + 1f, 31f, 1.3f, 1.3f, c(0xFF140A08))                    // soundhole
        b.rect(31, 33, 4, 1, c(0xFF2B1A12)); b.rect(30, 39, 6, 1, c(0xFF2B1A12)) // bridge
        b.rect(35, 30, 2, 3, c(0xFFEDE6D8))                                   // pickguard
        b.rect(31, 40, 4, 2, c(0xFFE8E0D0))                                   // white tail plate
        b.vline(32, 10, 39, c(0xFFB9B2A6)); b.vline(33, 10, 39, c(0xFF9C958A))
        // hanging strap
        b.line(37, 30, 38, 46, c(0xFF141418)); b.line(38, 30, 39, 46, c(0xFF1E1E24))
        b.blendRect(39, 26, 1, 16, BLACK, 0.35f) // wall shadow
    }

    private fun drawWindowOutside(b: PixelBuffer, lt: TimeLighting) {
        for (y in 10 until seamY) {
            val t = ((y - 10) / 50f).coerceIn(0f, 1f)
            for (x in gapX0..gapX1) b.set(x, y, lerpColor(lt.skyTop, lt.skyBot, t))
        }
        // distant buildings
        val heights = intArrayOf(44, 44, 44, 40, 40, 40, 40, 47, 47, 47, 38, 38, 38, 42, 42)
        for (i in 0..(gapX1 - gapX0)) {
            val top0 = heights[i % heights.size]
            for (y in top0 until 62) b.set(gapX0 + i, y, lt.building)
        }
        if (lt.cityLights) {
            for (i in 0..(gapX1 - gapX0)) for (y in 40 until 62 step 3) {
                if ((i * 7 + y * 13) % 5 == 0 && y > heights[i % heights.size] + 1)
                    b.set(gapX0 + i, y, c(0xFFE8B35A))
            }
        }
        // balcony railing + floor
        b.hline(gapX0, gapX1, 62, c(0xFF3A3D4A))
        for (x in gapX0..gapX1 step 3) b.vline(x, 63, 72, c(0xFF2A2D38))
        b.rect(gapX0, 73, gapX1 - gapX0 + 1, seamY - 73, c(0xFF15151E))
        // plant pot
        b.rect(gapX0 + 2, 69, 5, 4, c(0xFF7A3E25)); b.hline(gapX0 + 2, gapX0 + 6, 69, c(0xFF9A5233))
    }

    private fun drawCurtains(b: PixelBuffer, closed: Boolean = false) {
        val deep = RoomPalette.curtain[0]; val light = RoomPalette.curtain[2]; val sheen = RoomPalette.curtain[3]
        val midSeam = (gapX0 + gapX1) / 2
        for (x in curtainX0 until w) {
            if (!closed && x in gapX0..gapX1) continue
            val local = x - curtainX0
            val ph = (local % 7) / 7f
            val s = 0.5f + 0.5f * cos(ph * 2 * PI).toFloat()
            val base = lerpColor(deep, light, s.pow(1.4f))
            val hem = seamY + if (local % 7 in 2..4) 1 else 0
            for (y in 10 until hem) {
                var col = base
                if (s > 0.94f && y in 13 until seamY - 2 && (y + local) % 5 in 0..1) col = sheen
                col = lerpColor(col, deep, (y - 10) / 70f * 0.3f)
                if (y < 13) col = lerpColor(col, deep, 0.35f)
                // Horizontal blind slats gently visible behind the narrow closed seam
                if (closed && x in (midSeam - 1)..(midSeam + 1)) {
                    val slat = y % 3 == 0
                    col = if (slat) lerpColor(deep, c(0xFF3A4352), 0.55f) else lerpColor(col, c(0xFF0A0E18), 0.45f)
                }
                b.set(x, y, col)
            }
        }
        if (closed) {
            b.vline(midSeam, 10, seamY, c(0xFF090C14))
        } else {
            // shadow edges at the open gap
            b.vline(gapX0 - 1, 10, seamY, c(0xFF03060F))
            b.vline(gapX1 + 1, 10, seamY, c(0xFF03060F))
        }
        // rod + finial + rings
        b.rect(curtainX0 - 3, 8, w - curtainX0 + 3, 2, c(0xFFD8CFBF))
        b.hline(curtainX0 - 3, w, 9, c(0xFFA69D8E))
        b.ellipse(curtainX0 - 4.5f, 9f, 1.8f, 1.8f, c(0xFFEFE8DA))
        var rx = curtainX0 + 3
        while (rx < w) {
            if (closed || rx !in gapX0..gapX1) {
                b.set(rx, 10, c(0xFF2B2F3A)); b.set(rx, 7, c(0xFF2B2F3A))
            }
            rx += 7
        }
    }

    private fun drawFloor(b: PixelBuffer, wall: Int) {
        val base = lerpColor(RoomPalette.floor[2], wall, 0.18f)
        for (y in seamY until h) {
            val t = (y - seamY) / (h - seamY).toFloat()
            val col = lerpColor(lerpColor(base, BLACK, 0.35f), base, min(1f, t * 1.5f))
            for (x in 0 until w) b.set(x, y, col)
        }
        val grout = lerpColor(base, BLACK, 0.3f)
        val bevel = lerpColor(base, WHITE, 0.05f)
        for (gy in intArrayOf(83, 89, 97)) if (gy < h) { b.hline(0, w, gy, grout); b.hline(0, w, gy + 1, bevel) }
        val vx = w / 2f; val vy = 25f
        var xs = -60f
        while (xs < w + 60) {
            for (y in seamY until h) {
                val k = (y - vy) / (seamY - vy)
                b.set((vx + (xs - vx) * k).roundToInt(), y, grout)
            }
            xs += 22f
        }
        // baseboard
        b.hline(0, w, seamY - 2, lerpColor(wall, WHITE, 0.1f))
        b.hline(0, w, seamY - 1, lerpColor(wall, BLACK, 0.4f))
        b.blendRect(curtainX0, seamY + 1, w - curtainX0, 1, BLACK, 0.5f)
    }

    private fun drawRug(b: PixelBuffer) {
        b.rect(116, 87, 69, 9, RoomPalette.floor[1])
        b.rect(118, 87, 65, 7, RoomPalette.wall[1])
        b.rect(120, 88, 61, 5, RoomPalette.floor[1])
        b.hline(117, 183, 86, RoomPalette.wall[2])
        for (x in 119..181 step 4) {
            b.vline(x, 95, 96, if (x % 8 == 7) RoomPalette.wall[2] else RoomPalette.wall[1])
        }
        // A low-contrast dithered reflection from the desk lamp.
        for (x in 125..155 step 3) if ((x / 3) % 2 == 0) b.set(x, 89, RoomPalette.lamp[0])
    }

    private fun drawDesk(b: PixelBuffer) {
        val top = RoomPalette.wood[2]; val topBack = RoomPalette.wood[1]
        val edgeHi = RoomPalette.wood[3]; val edge = RoomPalette.wood[2]
        val body = RoomPalette.wood[1]; val bodyDk = RoomPalette.wood[0]; val cavity = RoomPalette.floor[0]
        val wd = deskX1 - deskX0
        b.blendRect(deskX0 + 2, 50, wd, 5, BLACK, 0.18f)
        b.hline(deskX0, deskX1 - 1, 55, topBack)
        b.rect(deskX0, 56, wd, 3, top)
        for (i in 0 until 9) b.hline(deskX0 + 4 + i * 11, deskX0 + 8 + i * 11 + i % 3, 56 + i % 3, lerpColor(top, topBack, 0.55f))
        b.hline(deskX0, deskX1 - 1, 59, edgeHi)
        b.rect(deskX0, 60, wd, 2, edge)
        // cavity under desk
        b.rect(deskX0 + 4, 62, 66, 22, cavity)
        b.hline(deskX0 + 4, deskX0 + 69, 62, BLACK)
        b.hline(deskX0 + 4, deskX0 + 69, 72, lerpColor(cavity, body, 0.45f))
        // left panel
        b.rect(deskX0, 62, 4, 22, body)
        b.vline(deskX0, 62, 83, lerpColor(body, edgeHi, 0.35f))
        // cabinet + drawers
        val cab = deskX0 + 70
        b.rect(cab, 62, deskX1 - cab, 22, body)
        b.vline(cab, 62, 83, bodyDk)
        b.rect(cab + 3, 64, deskX1 - cab - 6, 6, bodyDk)
        b.rect(cab + 4, 65, deskX1 - cab - 8, 4, lerpColor(body, edgeHi, 0.12f))
        b.hline(cab + 11, cab + 18, 67, c(0xFFA9AFB8))
        b.rect(cab + 3, 72, deskX1 - cab - 6, 11, bodyDk)
        b.rect(cab + 4, 73, deskX1 - cab - 8, 9, lerpColor(body, edgeHi, 0.08f))
        b.vline(cab + 6, 75, 79, c(0xFFA9AFB8))
        b.set(cab + 20, 76, c(0xFF8B5A33)); b.set(cab + 25, 80, c(0xFF8B5A33)) // scuffs
        // floor contact shadow
        b.blendRect(deskX0 - 1, 84, wd + 2, 2, BLACK, 0.55f)
        // dangling cable
        b.line(75, 61, 77, 66, c(0xFF1E2027)); b.line(77, 66, 74, 73, c(0xFF1E2027))
    }

    private fun drawUnderDesk(b: PixelBuffer) {
        // PC tower and front panel.
        b.rect(24, 65, 15, 18, RoomPalette.metal[0])
        b.rect(25, 66, 13, 16, c(0xFF171A24))
        b.rect(27, 68, 9, 10, c(0xFF242A38))
        b.hline(28, 35, 69, c(0xFF3A4352)); b.rect(29, 72, 5, 1, c(0xFF11131B))
        b.vline(37, 67, 80, RoomPalette.metal[1])
        // Router with four front LEDs.
        b.rect(42, 65, 19, 7, RoomPalette.metal[1])
        b.rect(43, 66, 17, 5, RoomPalette.metal[0])
        b.hline(45, 57, 67, RoomPalette.metal[2])
        // UPS and bin sit at the right edge of the dark cavity.
        b.rect(65, 74, 14, 9, RoomPalette.metal[1])
        b.rect(66, 75, 12, 7, RoomPalette.metal[0])
        b.hline(68, 76, 76, RoomPalette.metal[1])
        b.rect(81, 74, 7, 10, c(0xFF302B33)); b.hline(81, 87, 74, c(0xFF65535A))
        b.set(83, 77, c(0xFF9A8A80)); b.set(85, 79, c(0xFF74666A))
        // Tiny plushie and the cable bundle.
        b.ellipse(49f, 78f, 4f, 4f, RoomPalette.beanbag[1])
        b.set(47, 76, RoomPalette.beanbag[3]); b.set(51, 76, RoomPalette.beanbag[3])
        b.set(48, 78, c(0xFFE2D4B7)); b.set(50, 78, c(0xFFE2D4B7))
        b.line(39, 67, 41, 77, c(0xFF0C0D13)); b.line(61, 69, 63, 78, c(0xFF0C0D13))
    }

    private fun drawDeskItems(b: PixelBuffer) {
        // full-desk world-map mat anchoring laptop + external monitor
        b.rect(26, 56, 68, 3, c(0xFF1A2030))
        for (i in 0 until 20) b.set(29 + (i * 37) % 62, 56 + (i * 5) % 3, c(0xFF3A4458))
        // steel bottle on far-left corner of desk (clear of guitar & phone)
        b.rect(19, 44, 4, 2, c(0xFF555B66))
        b.rect(19, 46, 4, 12, c(0xFF9AA3AE))
        b.vline(20, 47, 56, c(0xFFE3E8EE))
        b.vline(22, 46, 57, c(0xFF6E7681))
        b.blendRect(23, 50, 1, 7, BLACK, 0.25f)
        // laptop stand
        b.line(44, 50, 42, 57, c(0xFF3A3F4A)); b.line(57, 50, 59, 57, c(0xFF3A3F4A))
        b.hline(43, 58, 53, c(0xFF2C3038))
        b.blendRect(41, 58, 20, 1, BLACK, 0.4f)
        // laptop
        b.rect(39, 33, 23, 15, c(0xFF2A2F3A))
        b.hline(39, 61, 33, c(0xFF454B58))
        b.set(50, 34, c(0xFF11141A))
        b.rect(scrX, scrY, scrW, scrH, c(0xFF0B1220))
        b.hline(38, 62, 48, c(0xFF7A818E))
        b.hline(39, 61, 49, c(0xFF4B5260))
        // mech keyboard
        b.rect(42, 55, 17, 3, c(0xFF8C9199))
        for (x in 43..56) {
            b.set(x, 55, if (x % 4 == 0) c(0xFF8FB89A) else if (x % 5 == 0) c(0xFF7F93B0) else c(0xFFE9E4D6))
            b.set(x, 56, if (x % 6 == 1) c(0xFF8FB89A) else c(0xFFD6D0C2))
        }
        b.set(57, 55, c(0xFF2A2D33))
        // mouse + pen
        b.rect(61, 56, 3, 2, c(0xFF2A2D35)); b.set(61, 56, c(0xFF4A4E58))
        b.hline(63, 68, 58, c(0xFF3B6FD8)); b.set(68, 58, WHITE)
        // phone stand
        b.rect(24, 57, 7, 1, c(0xFF22252C))
        b.rect(24, 48, 6, 9, c(0xFF101319))
        b.rect(phScrX, phScrY, phScrW, phScrH, c(0xFF0E1320))
        // desk toy is drawn dynamically so it can bounce when booped!
        // charger brick + display/power cables bridging laptop and external monitor
        b.rect(69, 57, 4, 2, c(0xFF2A2A30))
        b.line(62, 49, 65, 53, c(0xFF1E2027)); b.line(65, 53, 69, 57, c(0xFF1E2027))
        b.line(62, 48, 68, 51, c(0xFF1A1D24)); b.line(68, 51, 86, 51, c(0xFF1A1D24))
        // 27" widescreen external monitor (mesh operations display) on VESA stand
        b.blendRect(monX + 2, monY + 2, monW, monH, BLACK, 0.28f) // wall drop shadow
        b.rect(82, 55, 12, 2, c(0xFF232730))                      // stand base plate
        b.hline(83, 92, 55, c(0xFF3B414E))
        b.blendRect(82, 57, 12, 1, BLACK, 0.35f)
        b.rect(86, 48, 4, 7, c(0xFF2E333E))                       // stand neck
        b.vline(87, 48, 54, c(0xFF454C5A))
        b.rect(monX, monY, monW, monH, c(0xFF222732))             // outer bezel
        b.hline(monX, monX + monW - 1, monY, c(0xFF4A5160))       // top metallic chamfer
        b.hline(monX, monX + monW - 1, monY + monH - 2, c(0xFF2E3442)) // chin bar
        b.hline(monX, monX + monW - 1, monY + monH - 1, c(0xFF171B22))
        b.hline(87, 88, monY + monH - 2, c(0xFF64748B))           // subtle logo mark
        b.rect(monScrX, monScrY, monScrW, monScrH, c(0xFF080D17)) // OLED panel
        // bar lamp rising beside the monitor and overhanging it cleanly
        b.rect(100, 57, 6, 1, c(0xFF1C1F26)); b.rect(101, 56, 4, 1, c(0xFF2A2E36))
        b.vline(103, 25, 55, c(0xFF2C313B)); b.vline(104, 25, 55, c(0xFF4A505C))
        b.set(103, 24, c(0xFF2C313B)); b.set(102, 23, c(0xFF2C313B))
        b.rect(77, 22, 26, 2, c(0xFF1C2028))
        b.hline(77, 102, 22, c(0xFF343A46))
        // closed Legion on right end of desk
        b.rect(106, 56, 12, 2, c(0xFF1F222A))
        b.hline(106, 117, 56, c(0xFF3A3F4A))
        b.set(111, 56, c(0xFF6C7380))
    }

    private fun drawChair(b: PixelBuffer) {
        val mesh = c(0xFF1C1E25); val mesh2 = c(0xFF2C2F38); val frame = c(0xFF101116)
        b.rect(126, 61, 10, 14, frame)
        for (y in 62 until 74) for (x in 127 until 135) b.set(x, y, if ((x + y) % 2 == 0) mesh2 else mesh)
        b.rect(122, 75, 15, 2, c(0xFF24262E)); b.hline(122, 136, 75, c(0xFF3A3D47))
        b.rect(123, 70, 3, 1, frame); b.vline(124, 71, 74, frame)
        b.rect(129, 77, 2, 7, c(0xFF3A3D45))
        b.hline(123, 137, 84, c(0xFF2A2C33))
        b.set(123, 85, BLACK); b.set(130, 85, BLACK); b.set(137, 85, BLACK)
        b.blendRect(121, 86, 18, 1, BLACK, 0.45f)
    }

    private fun drawBeanbag(b: PixelBuffer) {
        b.ellipse(beanCX, 89f, 12f, 2f, c(0xFF100E14))
        b.ellipse(beanCX, 85f, 10.5f, 5f, c(0xFF3F3480))
        b.ellipse(beanCX - 1f, 84f, 9f, 3.6f, c(0xFF5446A6))
        b.ellipse(beanCX - 3f, 82.5f, 4.5f, 1.4f, c(0xFF7465C8))
        b.hline(beanX0 + 6, beanX0 + 14, 87, c(0xFF2F2766))
    }

    // ----- Lighting -----
    private fun lampIntensity(x: Int, y: Int): Float {
        val dx = x + 0.5f - lampX
        val dy = y + 0.5f - lampY
        var i = 0f
        val d = sqrt(dx * dx + dy * dy * 1.3f)
        i += 0.22f * max(0f, 1f - d / 75f).pow(1.6f)
        if (dy > 0f && y <= 59) {
            val half = 9f + dy * 0.62f
            val e = (1f - ((abs(dx) - (half - 7f)) / 7f)).coerceIn(0f, 1f)
            i += 0.30f * e * (1f - dy / 70f)
        }
        if (y >= seamY) i += 0.10f * max(0f, 1f - abs(dx + 5f) / 55f) * (1f - (y - seamY) / 25f).coerceIn(0f, 1f)
        if (y in 62..84 && x in 22..87) i *= 0.15f
        if (x in curtainX0 until w && y < seamY && x !in gapX0..gapX1) i *= 0.7f
        return i
    }

    private fun applyEnvironmentLighting(
        b: PixelBuffer,
        lit: Boolean,
        lt: TimeLighting,
        minuteOfDay: Int,
        sunriseMin: Int,
        sunsetMin: Int,
        weather: String,
        curtainsClosed: Boolean = false,
    ) {
        val warmLamp = c(0xFFFFD39A)
        val mx = (gapX0 + gapX1) / 2f
        val ambScale = if (lit) lt.ambientLit else lt.ambientUnlit
        val isMorningSun = dayPeriodFor(minuteOfDay, sunriseMin, sunsetMin) == DayPeriod.MORNING
        val sunStartMin = 10 * 60
        val sunEndMin = 14 * 60
        val sunProgress = ((minuteOfDay - sunStartMin).toFloat() / (sunEndMin - sunStartMin))
            .coerceIn(0f, 1f)
        // Full intensity by 10:00 AM, then fade smoothly out across the final 20 minutes to 14:00.
        val sunFadeIn = ((minuteOfDay - (sunStartMin - 30)) / 30f).coerceIn(0f, 1f)
        val sunFadeOut = ((sunEndMin - minuteOfDay) / 20f).coerceIn(0f, 1f)
        val cloudFactor = when (weather) {
            "cloudy" -> 0.72f
            "fog" -> 0.35f
            "rain", "storm", "snow" -> 0f
            else -> 1f
        }
        val floorSunStrength = if (curtainsClosed) 0f else sunFadeIn * sunFadeOut * cloudFactor
        val directSun = c(0xFFFFD670)
        val coreSun = c(0xFFFFEAB0)
        // Keep the beam source anchored inside the gap between the curtains.
        val windowSourceX = mx
        val isSunWindow = !curtainsClosed && (isMorningSun || floorSunStrength > 0.01f)

        for (y in 0 until h) for (x in 0 until w) {
            // Leave outside balcony sky pixels crisp and unscaled (unless curtains are closed)
            val isOutsideSky = !curtainsClosed && x in gapX0..gapX1 && y in 10 until seamY
            var col = if (isOutsideSky) b.data[y * w + x] else scaleColor(b.data[y * w + x], ambScale)

            // Smooth balcony light cast (no Bayer dot-grid quantize across broad walls)
            val inCurtain = x in curtainX0 until w && y < seamY && (curtainsClosed || x !in gapX0..gapX1)
            if (!curtainsClosed && !isOutsideSky && !inCurtain && lt.balconyStrength > 0.005f) {
                val beamCenterX = if (isSunWindow) mx - (y - 35f).coerceAtLeast(0f) * (0.35f + sunProgress * 0.55f) else mx - 6f
                val dxB = (x - beamCenterX)
                val dyB = (y - 48f)
                val distB = sqrt(dxB * dxB * 0.65f + dyB * dyB)
                var balI = lt.balconyStrength * max(0f, 1f - distB / 88f).pow(1.45f)
                if (isSunWindow && y >= 40 && abs(x - (mx - (y - 28f) * (0.30f + sunProgress * 0.58f))) < 14f) {
                    balI += lt.balconyStrength * 0.32f * (1f - abs(x - (mx - (y - 28f) * (0.30f + sunProgress * 0.58f))) / 14f)
                }
                if (balI > 0.005f) col = addColor(col, lt.balconyCol, balI)
            }

            // Atmospheric sunlight strictly inside the exposed gap between the curtains
            // (curtains are opaque, so no direct shaft ever phases onto the curtain face).
            if (floorSunStrength > 0.005f && x in gapX0..gapX1 && y in 44 until seamY) {
                val drop = (y - 44f) / (seamY - 44f).coerceAtLeast(1f)
                val gapHalf = (gapX1 - gapX0) / 2f
                val gapNorm = (abs(x - windowSourceX) / gapHalf).coerceIn(0f, 1f)
                val edgeSoft = (1f - gapNorm * gapNorm * 0.35f).coerceIn(0f, 1f)
                col = addColor(col, coreSun, floorSunStrength * edgeSoft * 0.28f * (0.35f + 0.65f * drop))
            }

            // Physically anchored ray-cast parallelogram on the floor:
            // At y = seamY (depth = 0), rays strictly emerge from [gapX0, gapX1] at all times.
            // As time advances 10:00 -> 14:00, the ray angle skews leftward across the floor.
            if (floorSunStrength > 0.005f && y in seamY until h) {
                val floorDepth = (y - seamY).toFloat()
                // tan(ray angle) in virtual pixels X per pixel Y depth on the floor.
                val skewPerRow = 0.12f + sunProgress * 2.95f
                val xShift = floorDepth * skewPerRow
                val leftEdge = gapX0 - xShift
                val rightEdge = gapX1 - xShift
                if (x >= leftEdge - 1f && x <= rightEdge + 1f) {
                    val distFromInside = min(x - leftEdge, rightEdge - x)
                    val edgeMask = ((distFromInside + 1f) / 1.8f).coerceIn(0f, 1f)
                    val isCore = distFromInside >= 1.5f
                    val patchTint = if (isCore) coreSun else directSun
                    val blendAmt = floorSunStrength * edgeMask * (if (isCore) 0.50f else 0.36f)
                    col = lerpColor(col, patchTint, blendAmt)
                    col = addColor(col, directSun, floorSunStrength * edgeMask * 0.22f)
                }
            }

            // Smooth warm desk bar lamp cone (primary light source at night & post-23:00!)
            if (lit && !isOutsideSky) {
                val lampI = lampIntensity(x, y) * lt.lampWeight
                if (lampI > 0.005f) col = addColor(col, warmLamp, lampI)
            }

            b.data[y * w + x] = col
        }
    }

    // =========================================================
    // DYNAMIC (per frame)
    // =========================================================
    fun drawDynamic(
        f: PixelBuffer,
        t: Float,
        env: RoomEnv,
        theme: String,
        minuteOfDay: Int = currentMinuteOfDay(),
        sunriseMin: Int? = null,
        sunsetMin: Int? = null,
    ) {
        val sr = sunriseMin ?: 390
        val ss = sunsetMin ?: 1095
        val dt = if (lastDynamicT < 0f || t < lastDynamicT) 0.033f else (t - lastDynamicT).coerceIn(0f, 0.25f)
        lastDynamicT = t
        val isDayNow = minuteOfDay in sr..ss
        actors.update(dt, isDayNow, env.lampOn, env.weather, gapX0, gapX1)

        if (!env.curtainsClosed) {
            drawSky(f, t, env, theme, minuteOfDay, sr, ss)
            actors.drawBehindWindow(f, t, gapX0, gapX1)
        }
        val secondOfMin = (t.toInt() % 60 + 60) % 60
        drawClockHands(f, minuteOfDay, secondOfMin)
        drawACLife(f, t, env)
        drawLedBoard(f, t, env)
        drawGuitarStringsLife(f, t, env)
        drawScreen(f, t, env)
        drawNodeMonitor(f, t, env)
        drawUnderDeskLife(f, t, env)
        drawPhone(f, t, env)
        drawDeskToy(f, t, env)
        if (env.mugOnDesk) drawMug(f)
        drawTelemetryEffects(f, t, env)
        drawBackgroundActivity(f, t, env)
        drawPropFeedback(f, t, env)
        actors.drawForeground(f, t, env.lampOn && !actors.lampFlicker)
        if (actors.lampFlicker && env.lampOn) {
            f.blendRect(24, 34, 48, 26, BLACK, 0.22f)
        }
    }

    /** Dithered contact shadow ellipse under the character that shrinks during pops (PRD 9.3). */
    fun drawContactShadow(f: PixelBuffer, rig: CharacterRig) {
        val cx = rig.x.roundToInt()
        val cy = (rig.y + 1f).roundToInt()
        val lift = rig.squash.coerceAtLeast(0f)
        val rx = (6f - lift * 2f).roundToInt().coerceAtLeast(3)
        for (dx in -rx..rx) {
            val px = cx + dx
            if (((px + cy) and 1) == 0 || abs(dx) < rx - 1) {
                f.blend(px, cy, c(0xFF0E0C18), 0.55f)
            }
        }
    }

    /** Apply whole-room state grade, 3-step dithered corner vignette, and optional film grain. */
    fun drawPostGrade(f: PixelBuffer, t: Float, env: RoomEnv) {
        StateGrade.apply(f, StateGrade.forState(env.primaryState), t, filmGrain = env.filmGrain)
    }

    private fun drawUnderDeskLife(f: PixelBuffer, t: Float, env: RoomEnv) {
        val phase = (t / 7f).toInt() % TOWER_RGB_COLS.size
        val pulse = if (sin(t * 1.2f) > -0.25f) 1f else 0.55f
        for (i in 0 until 8) {
            val col = lerpColor(TOWER_RGB_COLS[(i + phase) % TOWER_RGB_COLS.size], c(0xFF18202A), 1f - pulse)
            f.set(28 + i, 79, col)
        }
        val router = if (env.routerOk) c(0xFF4FA05F) else c(0xFFF59E0B)
        for (i in 0 until 4) f.set(45 + i * 4, 69, if (i == 3 && (t % 1.2f) < 0.5f) c(0xFF6B7280) else router)
        f.set(72, 80, if (env.batteryLow) c(0xFFE03C4B) else c(0xFF4FA05F))

        // Paper count follows daemon desk clutter, with a hard cap to protect the bin silhouette.
        val papers = env.deskClutter.coerceIn(0, 5)
        for (i in 0 until papers) {
            val x = 82 + (i % 3) * 2
            val y = 77 + (i / 3) * 2
            f.set(x, y, c(0xFFB9B1A5)); f.set(x + 1, y, c(0xFF74666A))
        }
    }

    // ----- Background-activity showcase (idle + user away) -----
    private val BOLT_GLYPH = arrayOf(
        ".#",
        "#.",
        "##",
        ".#",
        "#.",
    )

    private fun drawBox(f: PixelBuffer, x: Int, y: Int) {
        f.rect(x, y, 6, 4, c(0xFF9C6B3C))
        f.hline(x, x + 5, y, c(0xFFC28E58))
        f.vline(x + 2, y, y + 3, c(0xFFE3C07A)) // tape
        f.set(x + 5, y + 3, c(0xFF6E4726))
    }

    private fun drawBackgroundActivity(f: PixelBuffer, t: Float, env: RoomEnv) {
        val kind = env.bgKind ?: return
        val inten = env.bgIntensity.coerceIn(0f, 1f)
        when (kind) {
            "download", "upload" -> {
                for (i in 0 until env.boxPile) drawBox(f, pileX, floorY.toInt() - 4 * (i + 1))
                // Data packets streaming in from (or out to) the balcony
                val col = if (kind == "download") c(0xFF38BDF8) else c(0xFFFB923C)
                val n = 3 + (inten * 5).toInt()
                for (i in 0 until n) {
                    val p = ((env.bgPhase * 0.5f + i / n.toFloat()) % 1f)
                    val prog = if (kind == "download") p else 1f - p
                    val x = (gapX0 + 4 - prog * 30f).roundToInt()
                    val y = 30 + (hash(i * 31) % 26)
                    f.blend(x, y, col, 1f - prog * 0.7f)
                    f.blend(x + 1, y, col, 0.4f * (1f - prog))
                }
            }
            "cpu", "updating" -> {
                // Fan spinning on the closed Legion; faster with load
                val fx = 112; val fy = 53
                val frame = ((t * (4f + inten * 14f)).toInt()) % 2
                val fan = c(0xFF94A3B8)
                f.set(fx, fy, c(0xFF475569))
                if (frame == 0) { f.set(fx - 1, fy, fan); f.set(fx + 1, fy, fan); f.set(fx, fy - 1, fan); f.set(fx, fy + 1, fan) }
                else { f.set(fx - 1, fy - 1, fan); f.set(fx + 1, fy + 1, fan); f.set(fx + 1, fy - 1, fan); f.set(fx - 1, fy + 1, fan) }
                if (inten > 0.5f) {
                    for (k in 0..2) {
                        val wy = fy - 3 - ((t * 5f + k * 2f) % 6f).toInt()
                        f.blend(fx - 2 + k * 2 + (sin(t * 4f + k) * 1f).roundToInt(), wy, c(0xFFFB923C), 0.45f)
                    }
                }
            }
            "disk" -> {
                // Activity LED flickering on the laptop base
                val on = hash((t * (10f + inten * 20f)).toInt()) % 3 != 0
                f.set(59, 48, if (on) c(0xFFFBBF24) else c(0xFF5A4508))
            }
            "charging" -> {
                val rise = (t * 4f) % 10f
                f.glyph(70, 50 - rise.toInt(), BOLT_GLYPH, c(0xFFFACC15), 1f - rise / 10f)
                f.set(72, 57, if ((t % 1.2f) < 0.8f) c(0xFF4ADE80) else c(0xFF166534))
            }
        }
    }

    /** Props held by The Thing; drawn after the character so they sit on top. */
    fun drawCarry(f: PixelBuffer, rig: CharacterRig, env: RoomEnv) {
        if (!env.carrying || env.bgKind == null) return
        drawBox(f, (rig.x - 3f).roundToInt(), (rig.y - 26f).roundToInt())
    }

    private fun drawDeskToy(f: PixelBuffer, t: Float, env: RoomEnv) {
        val bounce = if (env.toyBounceTimer > 0f) {
            (abs(sin(t * 16f)) * 2.2f * (env.toyBounceTimer / 1.6f).coerceIn(0f, 1f)).roundToInt()
        } else 0
        val tx = 32
        val ty = 55 - bounce
        // Cute mini cream cat/duck desk buddy
        f.rect(tx, ty + 1, 3, 2, c(0xFFF2EEE6))
        f.set(tx, ty, c(0xFFF2EEE6)); f.set(tx + 2, ty, c(0xFFF2EEE6)) // tiny ears
        f.set(tx + 1, ty, c(0xFFFFFBF2))
        f.set(tx, ty + 1, c(0xFF1E293B)); f.set(tx + 2, ty + 1, c(0xFF1E293B)) // dot eyes
        f.set(tx + 1, ty + 2, c(0xFFE7A0A8)) // pink nose/blush
        if (env.toyBounceTimer > 0f) {
            val spY = ty - 2 - ((1.6f - env.toyBounceTimer) * 3f).toInt()
            f.blend(tx + 1, spY, c(0xFFF472B6), (env.toyBounceTimer / 1.6f).coerceIn(0f, 1f))
        }
    }

    private fun drawGuitarStringsLife(f: PixelBuffer, t: Float, env: RoomEnv) {
        if (env.guitarStrumTimer <= 0f) return
        val vib = if ((t * 20f).toInt() % 2 == 0) 0 else 1
        f.vline(32 + vib, 12, 38, c(0xFFFDE047))
        val ny = 24 - ((t * 5f) % 8f).toInt()
        f.blend(39, ny, c(0xFFFACC15), 0.75f)
        f.blend(40, ny - 1, c(0xFFFACC15), 0.65f)
    }

    private fun drawPropFeedback(f: PixelBuffer, t: Float, env: RoomEnv) {
        val prop = env.activePropFlash ?: return
        if (env.propFlashTimer <= 0f) return
        val alpha = (env.propFlashTimer / 0.55f).coerceIn(0f, 1f)
        val col = lerpColor(env.accent, WHITE, 0.35f)
        val (x0, y0, x1, y1) = when (prop) {
            RoomProp.MESH_MONITOR -> intArrayOf(monX - 1, monY - 1, monX + monW, monY + monH)
            RoomProp.LAPTOP -> intArrayOf(38, 32, 62, 57)
            RoomProp.PHONE_STAND -> intArrayOf(23, 47, 30, 58)
            RoomProp.WATER_BOTTLE -> intArrayOf(18, 43, 23, 58)
            RoomProp.CHAI_MUG -> intArrayOf(mugX - 1, mugY - 1, mugX + 4, mugY + 4)
            RoomProp.GUITAR -> intArrayOf(26, 4, 39, 42)
            RoomProp.DESK_LAMP -> intArrayOf(76, 21, 105, 26)
            RoomProp.DESK_TOY -> intArrayOf(31, 53, 35, 58)
            RoomProp.LED_BOARD -> intArrayOf(ledX - 1, ledY - 1, ledX + ledW, ledY + ledH)
        }
        // Crisp pixel corner brackets pulsing around the tapped object
        for (dx in 0..2) {
            f.blend(x0 + dx, y0, col, alpha); f.blend(x1 - dx, y0, col, alpha)
            f.blend(x0 + dx, y1, col, alpha); f.blend(x1 - dx, y1, col, alpha)
        }
        for (dy in 1..2) {
            f.blend(x0, y0 + dy, col, alpha); f.blend(x1, y0 + dy, col, alpha)
            f.blend(x0, y1 - dy, col, alpha); f.blend(x1, y1 - dy, col, alpha)
        }
        val (cx, cy) = propCenter(prop)
        if ((t * 18f).toInt() % 2 == 0) {
            f.blend(cx.roundToInt(), (cy - 3f).roundToInt(), WHITE, alpha * 0.8f)
        }
    }

    private fun drawTelemetryEffects(f: PixelBuffer, t: Float, env: RoomEnv) {
        // Charging / Battery LED near phone stand
        if (env.batteryLow) {
            val blink = ((t * 3f).toInt() % 2) == 0
            f.set(phScrX + 1, phScrY + phScrH + 1, if (blink) c(0xFFEF4444) else c(0xFF7F1D1D))
        } else if (env.chargingLed) {
            f.set(phScrX + 1, phScrY + phScrH + 1, c(0xFF4ADE80))
        }

        // Desk paper clutter when RAM pressure or git dirty
        if (env.deskClutter >= 1) {
            f.rect(65, 57, 5, 1, c(0xFFE2E8F0))
            if (env.deskClutter >= 2) {
                f.rect(67, 56, 4, 1, c(0xFFCBD5E1))
                f.rect(74, 57, 4, 1, c(0xFFFDE68A))
            }
        }

        // Subtle heat shimmer pixels above laptop when thermal warning active
        if (env.heatShimmer) {
            for (i in 0..3) {
                val hx = scrX + 3 + i * 4 + (sin(t * 5f + i) * 1.2f).roundToInt()
                val hy = scrY - 2 - ((t * 6f + i * 2f) % 5f).toInt()
                f.blend(hx, hy, c(0xFFFB923C), 0.55f)
            }
        }

        // Sparkling cyan highlight on the steel water bottle during water reminders
        if (env.screen == ScreenMode.WATER) {
            val pulse = 0.5f + 0.5f * sin(t * 7f)
            f.blend(20, 44, c(0xFF38BDF8), pulse)
            f.blend(21, 44, c(0xFF7DD3FC), pulse)
            val bubbleY = 42 - ((t * 5f) % 5f).toInt()
            f.blend(20 + ((t * 3f).toInt() % 2), bubbleY, c(0xFF38BDF8), 0.8f)
        }

        // Pompous festival confetti burst on build/test pass or agent completion!
        if (env.confetti) {
            drawPompousConfetti(f, t)
        }
    }

    private fun drawPompousConfetti(f: PixelBuffer, t: Float) {
        // 1. Tumbling multi-pixel ribbons & streamers drifting across the room
        for (i in 0 until 36) {
            val h1 = hash(i * 17 + 5)
            val h2 = hash(i * 31 + 11)
            val speed = 16f + (h1 % 15)
            val flutter = sin(t * (3.2f + (i % 5) * 0.55f) + i * 1.1f) * (3.5f + (i % 3) * 1.4f)
            val cx = 10 + ((h1 % 192) + flutter.roundToInt() + 192) % 192
            val cy = 4 + (((h2 % 76) + (t * speed).toInt()) % 78)
            val col = CONFETTI_COLS[i % CONFETTI_COLS.size]
            val spin = ((t * 8.5f + i * 0.7f).toInt()) and 3
            when (spin) {
                0 -> { f.set(cx, cy, col); f.set(cx + 1, cy, col) }           // horizontal 2px ribbon
                1 -> { f.set(cx, cy, col); f.set(cx + 1, cy + 1, col) }       // diagonal streamer
                2 -> { f.set(cx, cy, col); f.set(cx, cy + 1, col) }           // vertical 2px ribbon
                else -> { f.set(cx, cy, col); f.blend(cx - 1, cy + 1, col, 0.75f) }
            }
        }
        // 2. Dual side party-cannon arcs launching gold/magenta/cyan sparks over the desk!
        for (i in 0 until 14) {
            val leftSide = i % 2 == 0
            val p = ((t * 1.45f + i * 0.13f) % 1f)
            val startX = if (leftSide) 18f else 156f
            val dir = if (leftSide) 1f else -1f
            val vx = 24f + (hash(i * 19) % 34)
            val peak = 26f + (hash(i * 23) % 18)
            val px = (startX + dir * vx * p).roundToInt()
            val py = (58f - sin(p * PI).toFloat() * peak + p * 8f).roundToInt()
            val col = CONFETTI_COLS[(i + 2) % CONFETTI_COLS.size]
            val fade = (1f - p * 0.45f).coerceIn(0.3f, 1f)
            f.blend(px, py, col, fade)
            f.blend(px + dir.toInt(), py, WHITE, fade * 0.45f)
        }
        // 3. Twinkling 4-point diamond star glints in the upper air
        for (s in 0 until 7) {
            val phase = (t * 3.0f + s * 0.85f) % 1.6f
            if (phase < 0.75f) {
                val sx = 24 + (hash(s * 43 + 7) % 154)
                val sy = 10 + (hash(s * 29 + 3) % 34)
                val a = sin((phase / 0.75f) * PI).toFloat()
                val starCol = if (s % 2 == 0) c(0xFFFDE047) else WHITE
                f.blend(sx, sy, starCol, a)
                f.blend(sx - 1, sy, starCol, a * 0.6f); f.blend(sx + 1, sy, starCol, a * 0.6f)
                f.blend(sx, sy - 1, starCol, a * 0.6f); f.blend(sx, sy + 1, starCol, a * 0.6f)
            }
        }
    }

    private fun drawSky(
        f: PixelBuffer,
        t: Float,
        env: RoomEnv,
        theme: String,
        minuteOfDay: Int,
        sunriseMin: Int,
        sunsetMin: Int,
    ) {
        val wx = env.weather
        val lt = computeLighting(theme, minuteOfDay, wx, sunriseMin, sunsetMin)
        if (lt.starAlpha > 0.05f && wx == "clear") {
            stars.forEachIndexed { i, (sx, sy) ->
                val tw = (0.5f + 0.5f * sin(t * 1.7f + i * 2.3f)) * lt.starAlpha
                if (tw > 0.18f) f.blend(gapX0 + sx, sy, WHITE, tw * 0.92f)
            }
        }
        // Dynamic weather outside balcony!
        when (wx) {
            "cloudy", "fog" -> {
                val drift = ((t * 1.5f) % 16f).toInt()
                val cloudCol = if (theme == "day") c(0xFFDCE6F2) else c(0xFF39425E)
                for (k in 0..1) {
                    val cx = gapX0 + ((k * 7 + drift) % (gapX1 - gapX0 - 3))
                    val cy = 14 + k * 9
                    f.rect(cx, cy, 5, 2, cloudCol)
                    f.rect(cx + 1, cy - 1, 3, 1, cloudCol)
                }
                if (wx == "fog") {
                    for (y in 45..61 step 3) f.blendRect(gapX0, y, gapX1 - gapX0 + 1, 1, WHITE, 0.14f)
                }
            }
            "rain", "storm" -> {
                val wmo = env.weatherCode
                val isThunder = wx == "storm" || wmo in setOf(95, 96, 99)
                // 2-frame lightning flash for thunderstorms
                val stormCycle = t % 7.5f
                if (isThunder && stormCycle < 0.07f) {
                    f.blendRect(gapX0, 10, gapX1 - gapX0 + 1, 52, WHITE, 0.45f)
                }
                val drops = when {
                    wmo in setOf(51, 53, 56, 61, 80) -> 9
                    wmo in setOf(65, 82, 95, 96, 99) || wx == "storm" -> 20
                    else -> 14
                }
                val rainCol = c(0xFF7DD3FC)
                for (i in 0 until drops) {
                    val rx = gapX0 + (hash(i * 13) + (t * 8f).toInt()) % (gapX1 - gapX0 + 1)
                    val ry = 10 + ((hash(i * 29) + (t * 36f).toInt()) % 51)
                    f.set(rx, ry, rainCol)
                    if (ry + 1 < 62) f.blend(rx - 1, ry + 1, rainCol, 0.55f)
                }
            }
            "snow" -> {
                val wmo = env.weatherCode
                val flakes = if (wmo in setOf(75, 86)) 18 else 12
                for (i in 0 until flakes) {
                    val sx = gapX0 + ((i * 7 + (sin(t + i) * 2f).toInt() + 20) % (gapX1 - gapX0 + 1))
                    val sy = 10 + ((i * 9 + (t * 10f).toInt()) % 52)
                    f.set(sx, sy, WHITE)
                }
            }
        }
        // fairy light strings (catenary) - shine brightly after sunset & post-23:00!
        val bulbCols = intArrayOf(c(0xFFFFD166), c(0xFFFFA94D), c(0xFFFF8FA3), c(0xFFFFE8A3))
        val fairyGain = lt.fairyGlow
        for ((sIdx, baseY) in intArrayOf(18, 33).withIndex()) {
            val mid = (gapX0 + gapX1) / 2f
            val half = (gapX1 - gapX0) / 2f
            for (x in gapX0..gapX1) {
                val k = (x - mid) / half
                val y = (baseY + 4f * (1f - k * k)).roundToInt()
                f.set(x, y, c(0xFF2A2420))
                if ((x + sIdx) % 3 == 0) {
                    val idx = x + sIdx * 5
                    val bulbFreq = 1.2f + (hash(idx * 7) % 19) * 0.11f
                    val bulbPhase = (hash(idx * 17) % 100) * 0.0628f
                    val dropout = ((t * 0.35f + bulbPhase).toInt() + hash(idx * 23)) % 17 == 0
                    val on = !dropout && sin(t * bulbFreq + bulbPhase) > -0.30f
                    val col = bulbCols[idx % bulbCols.size]
                    if (on && fairyGain > 0.2f) {
                        f.set(x, y + 1, lerpColor(c(0xFF5A4A38), col, fairyGain))
                        val halo = 0.28f * fairyGain
                        f.blend(x - 1, y + 1, col, halo); f.blend(x + 1, y + 1, col, halo)
                        f.blend(x, y + 2, col, halo * 1.2f)
                    } else f.set(x, y + 1, lerpColor(col, BLACK, 0.7f))
                }
            }
        }
        // shooting star
        val p = env.shootingStar
        if (p in 0f..1f) {
            val hx = gapX1 + 2 - p * (gapX1 - gapX0 + 8)
            val hy = 11f + p * 12f
            for (k in 0..5) {
                val x = (hx + k * 1.4f).roundToInt(); val y = (hy - k * 0.55f).roundToInt()
                if (x in gapX0..gapX1) f.blend(x, y, WHITE, 1f - k / 6f)
            }
        }
        // balcony plant leaves sway
        val sway = if (sin(t * 1.3f) > 0.3f) 1 else 0
        val leaf = if (env.lampOn) c(0xFF2E6B45) else c(0xFF1C3F2A)
        f.set(gapX0 + 3 + sway, 66, leaf); f.set(gapX0 + 4 + sway, 65, leaf)
        f.set(gapX0 + 5 + sway, 67, leaf); f.set(gapX0 + 2, 67, leaf)
        f.set(gapX0 + 6 + sway, 64, leaf); f.set(gapX0 + 4, 68, leaf)
    }

    private fun drawClockHands(f: PixelBuffer, minuteOfDay: Int, secondOfMinute: Int = 0) {
        val min = minuteOfDay % 60
        val hr = (minuteOfDay / 60) % 12 + min / 60f
        val ma = (min / 60f) * 2 * PI - PI / 2
        val ha = (hr / 12f) * 2 * PI - PI / 2
        val sa = (secondOfMinute / 60f) * 2 * PI - PI / 2
        val cx = clockX; val cy = clockY
        f.line(cx, cy, (cx + cos(ma) * 3.6).roundToInt(), (cy + sin(ma) * 3.6).roundToInt(), c(0xFF2A2630))
        f.line(cx, cy, (cx + cos(ha) * 2.3).roundToInt(), (cy + sin(ha) * 2.3).roundToInt(), c(0xFFB3202A))
        // Hard 1 Hz seconds hand tick
        f.set((cx + cos(sa) * 3.8).roundToInt(), (cy + sin(sa) * 3.8).roundToInt(), RoomPalette.red[2])
    }

    private fun ledGlyph(ch: Char): Array<String> = PixelFont.glyph(ch)

    private fun drawLedBoard(f: PixelBuffer, t: Float, env: RoomEnv) {
        val isAlert = env.ledMode == "alert"
        val sleeping = env.primaryState == "sleeping"
        val isOff = (env.ledMode == "off" && !sleeping) ||
            (env.screen == ScreenMode.OFF && !isAlert && !sleeping)

        if (!isOff) {
            val pulse = if (isAlert) (0.55f + 0.45f * sin(t * 9f)) else 1f
            val glowCol = if (isAlert) c(0xFFEF4444) else c(0xFFFF5A1F)
            val maxA = if (isAlert) 0.30f * pulse else 0.12f
            for (y in ledY - 3..ledY + ledH + 2) for (x in ledX - 4..ledX + ledW + 3) {
                if (x in ledX until ledX + ledW && y in ledY until ledY + ledH) continue
                val dx = max(0, max(ledX - x, x - (ledX + ledW - 1)))
                val dy = max(0, max(ledY - y, y - (ledY + ledH - 1)))
                val d = sqrt((dx * dx + dy * dy).toFloat())
                val a = maxA * max(0f, 1f - d / 4.5f)
                if (a > 0.005f) f.add(x, y, glowCol, a)
            }
        }

        // Clean frameless/bezel LED screen (no top metal hanging parts)
        f.rect(ledX, ledY, ledW, ledH, c(0xFF181A22))
        f.hline(ledX, ledX + ledW - 1, ledY, c(0xFF3E4556))
        f.hline(ledX, ledX + ledW - 1, ledY + ledH - 1, c(0xFF0E0F14))
        val innerX = ledX + 1; val innerY = ledY + 1
        val innerW = ledW - 2; val innerH = ledH - 2
        f.rect(innerX, innerY, innerW, innerH, c(0xFF0A0608))

        if (isOff) return

        val dimDot = if (isAlert) c(0xFF2E1012) else c(0xFF24110E)
        for (ry in innerY until innerY + innerH) {
            for (rx in innerX until innerX + innerW) {
                f.set(rx, ry, dimDot)
            }
        }

        val idleQuip = when {
            env.sessionMinutes >= 180f -> "3 HRS DEEP"
            env.primaryState == "idle" && ((t / 90f).toInt() % 3 == 1) -> {
                val h = currentMinuteOfDay() / 60
                when {
                    h in 22..23 || h in 0..4 -> "NIGHT SHIFT"
                    h in 5..10 -> "GM"
                    else -> "HYDRATE?"
                }
            }
            else -> env.ledText.ifBlank { "CHILL" }
        }
        val stateLabel = when (env.primaryState) {
            "on_call" -> "ON CALL"
            "approval_needed" -> "APPROVE"
            "teams_notif" -> "TEAMS"
            "water_reminder" -> "WATER"
            "overheated" -> "HOT"
            "working" -> "CODING"
            "media" -> "MUSIC"
            "sleeping" -> "ZZZ"
            else -> idleQuip
        }
        val text = (if (isAlert) env.ledText.ifBlank { "ALERT!" } else stateLabel).uppercase()
        val blinkOff = (isAlert && (t % 0.7f) > 0.52f) || (!isAlert && !sleeping && (t % 25f) > 24.94f)
        if (blinkOff) return

        val ledCol = when {
            isAlert -> c(0xFFFF4438)
            sleeping -> c(0xFF725E83)
            else -> c(0xFFFF732D)
        }
        val totalW = text.length * 4 - 1
        val startX = if (totalW <= innerW) {
            innerX + (innerW - totalW) / 2
        } else {
            val span = totalW + innerW + 4
            innerX + innerW - ((t * 11f).toInt() % span)
        }
        val textY = innerY + 1

        for (i in text.indices) {
            val gx = startX + i * 4
            if (gx + 3 <= innerX || gx >= innerX + innerW) continue
            val glyph = ledGlyph(text[i])
            for (r in glyph.indices) {
                val row = glyph[r]
                for (colIdx in row.indices) {
                    if (row[colIdx] != '#') continue
                    val px = gx + colIdx
                    val py = textY + r
                    if (px in innerX until innerX + innerW && py in innerY until innerY + innerH) {
                        f.set(px, py, ledCol)
                    }
                }
            }
        }
    }

    private fun drawACLife(f: PixelBuffer, t: Float, env: RoomEnv) {
        f.set(123, 6, if ((t % 4f) < 3.6f) c(0xFF4ADE80) else c(0xFF1E5A34))
        if (!env.lampOn) return
        val cyc = t % 9f
        if (cyc < 3f) {
            val a = (if (cyc < 0.5f) cyc / 0.5f else if (cyc > 2.5f) (3f - cyc) / 0.5f else 1f) * 0.22f
            for (k in 0..2) {
                val y = 11 + ((t * 5f + k * 3f) % 8f).toInt()
                for (x in 101 + k * 7..104 + k * 7) if (dither(x, y, a * 2.5f)) f.blend(x, y, WHITE, a)
            }
        }
    }

    private fun hash(i: Int): Int {
        var x = i * 374761393 + 668265263
        x = (x xor (x ushr 13)) * 1274126177
        return (x xor (x ushr 16)) and 0x7fffffff
    }

    private fun drawScreen(f: PixelBuffer, t: Float, env: RoomEnv) {
        val x0 = scrX; val y0 = scrY; val sw = scrW; val sh = scrH
        var glow = c(0xFF4F7BD8)
        var glowA = 0.16f
        when (env.screen) {
            ScreenMode.OFF -> {
                f.rect(x0, y0, sw, sh, c(0xFF07090E))
                f.line(x0 + 12, y0 + 1, x0 + 16, y0 + 5, c(0xFF141922))
                glowA = 0f
            }
            ScreenMode.IDLE -> {
                for (y in 0 until sh) f.hline(x0, x0 + sw - 1, y0 + y, lerpColor(c(0xFF1E3A6E), c(0xFF6A3E8E), y / sh.toFloat()))
                f.rect(x0 + 2, y0 + 2, 10, 6, c(0xFF0E1424)); f.hline(x0 + 2, x0 + 11, y0 + 2, c(0xFF9AA8C4))
                f.hline(x0 + 3, x0 + 7, y0 + 4, c(0xFF4ADE80)); f.hline(x0 + 3, x0 + 9, y0 + 6, c(0xFF7FA6E8))
                if ((t % 1f) < 0.55f) f.set(x0 + 10, y0 + 6, WHITE)
                f.hline(x0, x0 + sw - 1, y0 + sh - 1, c(0xFF0E1424))
                f.set(x0 + 2, y0 + sh - 1, env.accent); f.set(x0 + 4, y0 + sh - 1, c(0xFFF59E0B))
                glow = c(0xFF6A5ED8)
            }
            ScreenMode.CODE, ScreenMode.APPROVAL -> {
                f.rect(x0, y0, sw, sh, c(0xFF0B111C))
                val cols = intArrayOf(c(0xFF4ADE80), c(0xFF7FB2FF), c(0xFFE2E8F0), c(0xFFC792EA), c(0xFFFBBF24))
                val first = env.codeScroll.toInt()
                val frac = env.codeScroll - first
                for (i in 0..6) {
                    val idx = first + i
                    val yy = y0 + 1 + i * 2 - (frac * 2f).toInt()
                    if (yy < y0 || yy >= y0 + sh) continue
                    val len = 3 + hash(idx) % 12
                    val indent = (hash(idx / 3 + 77) % 3) * 2
                    val col = cols[hash(idx * 7 + 3) % cols.size]
                    val xs = x0 + 1 + indent
                    val screenRight = x0 + sw - 2
                    f.hline(xs, min(screenRight, xs + len), yy, col)
                    val accentStart = xs + len + 2
                    if (hash(idx * 13) % 3 == 0 && accentStart <= screenRight) {
                        f.hline(accentStart, min(screenRight, accentStart + 2), yy, cols[(hash(idx) + 1) % cols.size])
                    }
                }
                if ((t % 0.8f) < 0.45f) f.set(x0 + 2, y0 + sh - 1, WHITE)
                if (env.isListeningMusic) {
                    // Mini equalizer on laptop corner when coding + listening to music
                    for (b in 0..2) {
                        val bh = 1 + (abs(sin(t * 5f + b * 1.2f)) * 3f).toInt()
                        f.vline(x0 + sw - 5 + b, y0 + sh - 1 - bh, y0 + sh - 1, env.accent)
                    }
                }
                glow = c(0xFF3E9E6E)
                if (env.screen == ScreenMode.APPROVAL) {
                    val on = (t % 0.9f) < 0.6f
                    val amber = c(0xFFF59E0B)
                    f.rect(x0 + 3, y0 + 2, 13, 7, if (on) amber else c(0xFF8A5A08))
                    f.rect(x0 + 4, y0 + 3, 11, 5, c(0xFF1A1206))
                    f.vline(x0 + 9, y0 + 3, y0 + 5, amber); f.set(x0 + 9, y0 + 7, amber)
                    f.rect(x0 + 5, y0 + 6, 2, 1, c(0xFF4ADE80)); f.rect(x0 + 12, y0 + 6, 2, 1, c(0xFFEF4444))
                    glow = amber; glowA = if (on) 0.26f else 0.14f
                }
            }
            ScreenMode.CALL -> {
                f.rect(x0, y0, sw, sh, c(0xFF111827))
                f.rect(x0 + 1, y0 + 1, 8, 8, c(0xFF2E3A4F))
                f.ellipse(x0 + 5f, y0 + 5f, 2.6f, 2.8f, c(0xFFE0B48C))
                f.set(x0 + 4, y0 + 4, BLACK); f.set(x0 + 6, y0 + 4, BLACK)
                f.hline(x0 + 2, x0 + 7, y0 + 2, c(0xFF2A1A12))
                f.rect(x0 + 10, y0 + 1, 8, 8, c(0xFF22314A))
                f.ellipse(x0 + 14f, y0 + 5.5f, 2.8f, 2.4f, env.thingBody)
                f.set(x0 + 13, y0 + 5, BLACK); f.set(x0 + 15, y0 + 5, BLACK)
                f.set(x0 + 12, y0 + 2, env.thingBody); f.set(x0 + 16, y0 + 2, env.thingBody)
                if ((t % 1.2f) < 0.8f) f.set(x0 + 9, y0 + sh - 1, c(0xFFEF4444))
                f.hline(x0 + 7, x0 + 8, y0 + sh - 1, c(0xFF374151))
                glow = c(0xFF5B7BD8)
            }
            ScreenMode.MUSIC -> {
                f.rect(x0, y0, sw, sh, c(0xFF140F24))
                for (i in 0 until 9) {
                    val hg = (abs(sin(t * 3.1f + i * 0.9f)) * 6f + abs(sin(t * 5.3f + i)) * 2f + 1f).toInt()
                    for (k in 0 until hg) f.set(x0 + 1 + i * 2, y0 + sh - 2 - k, lerpColor(env.accent, c(0xFFFF7AA2), k / 8f))
                }
                glow = c(0xFFB06AE0)
            }
            ScreenMode.HOT -> {
                val on = (t % 0.5f) < 0.3f
                f.rect(x0, y0, sw, sh, if (on) c(0xFF3A0E0E) else c(0xFF240909))
                f.rect(x0 + 2, y0 + 3, sw - 4, 2, c(0xFF4A1A1A)); f.rect(x0 + 2, y0 + 3, sw - 5, 2, c(0xFFEF4444))
                f.vline(x0 + 9, y0 + 6, y0 + 8, c(0xFFFBBF24)); f.set(x0 + 9, y0 + 9, c(0xFFFBBF24))
                glow = c(0xFFEF4444); glowA = 0.2f
            }
            ScreenMode.WATER -> {
                f.rect(x0, y0, sw, sh, c(0xFF071526))
                // Pixel water tumbler in center of laptop screen filling with animated wave
                val gx = x0 + 6; val gy = y0 + 2; val gw = 7; val gh = 7
                f.rect(gx, gy, gw, gh, c(0xFFBAE6FD))
                f.rect(gx + 1, gy, gw - 2, gh - 1, c(0xFF0C223B))
                val fillH = 3 + ((sin(t * 2.4f) * 0.5f + 0.5f) * 2.5f).roundToInt()
                f.rect(gx + 1, gy + gh - 1 - fillH, gw - 2, fillH, c(0xFF0284C7))
                val waveX = gx + 1 + ((t * 6f).toInt() % (gw - 2))
                f.hline(gx + 1, gx + gw - 2, gy + gh - 1 - fillH, c(0xFF38BDF8))
                f.set(waveX, gy + gh - 1 - fillH, c(0xFFE0F2FE))
                glow = c(0xFF38BDF8); glowA = 0.24f
            }
            ScreenMode.BG_CPU -> {
                // Live-ish per-core load bars
                f.rect(x0, y0, sw, sh, c(0xFF0B111C))
                val inten = env.bgIntensity.coerceIn(0.15f, 1f)
                for (i in 0 until 9) {
                    val hg = ((sh - 2) * inten * (0.55f + 0.45f * abs(sin(t * 3.3f + i * 1.7f)))).toInt().coerceAtLeast(1)
                    val col = lerpColor(c(0xFF4ADE80), c(0xFFEF4444), hg / (sh - 2f))
                    f.vline(x0 + 1 + i * 2, y0 + sh - 1 - hg, y0 + sh - 2, col)
                }
                glow = c(0xFF3E9E6E)
            }
            ScreenMode.BG_DISK -> {
                // Blocks being written, defrag style
                f.rect(x0, y0, sw, sh, c(0xFF0B111C))
                val filled = ((env.bgPhase * 6f) % 33f).toInt()
                for (k in 0 until 32) {
                    val bx = x0 + 1 + (k % 8) * 2 + (k % 8) / 4
                    val by = y0 + 2 + (k / 8) * 2
                    val col = when {
                        k == filled -> WHITE
                        k < filled -> c(0xFF38BDF8)
                        else -> c(0xFF1E293B)
                    }
                    f.set(bx, by, col)
                }
                glow = c(0xFF3B82F6)
            }
            ScreenMode.BG_UPDATE -> {
                f.rect(x0, y0, sw, sh, c(0xFF101626))
                // Spinning gear (rotating dot ring)
                val gx = x0 + 4; val gy = y0 + 4
                for (k in 0 until 6) {
                    val a = k * PI / 3 + env.bgPhase * 2.0
                    f.set((gx + cos(a) * 2.2).roundToInt(), (gy + sin(a) * 2.2).roundToInt(), if (k == 0) WHITE else c(0xFF94A3B8))
                }
                f.hline(x0 + 9, x0 + 16, y0 + 3, c(0xFFCBD5E1)); f.hline(x0 + 9, x0 + 13, y0 + 5, c(0xFF64748B))
                val p = (env.bgPhase * 0.15f) % 1f
                f.rect(x0 + 2, y0 + 8, sw - 4, 2, c(0xFF1E293B))
                f.rect(x0 + 2, y0 + 8, ((sw - 4) * p).toInt().coerceAtLeast(1), 2, c(0xFFF59E0B))
                glow = c(0xFFF59E0B); glowA = 0.14f
            }
            ScreenMode.BG_NET -> {
                val down = env.bgKind != "upload"
                val col = if (down) c(0xFF38BDF8) else c(0xFFFB923C)
                f.rect(x0, y0, sw, sh, c(0xFF0B111C))
                // Animated arrow
                val off = ((env.bgPhase * 3f) % 4f).toInt() * (if (down) 1 else -1)
                val ax = x0 + 4; val ay = y0 + 4 + off
                f.vline(ax, ay - 2, ay + 2, col)
                if (down) { f.set(ax - 1, ay + 1, col); f.set(ax + 1, ay + 1, col) }
                else { f.set(ax - 1, ay - 1, col); f.set(ax + 1, ay - 1, col) }
                val p = (env.bgPhase * 0.12f) % 1f
                f.rect(x0 + 8, y0 + 4, 9, 2, c(0xFF1E293B))
                f.rect(x0 + 8, y0 + 4, (9 * p).toInt().coerceAtLeast(1), 2, col)
                f.hline(x0 + 8, x0 + 14, y0 + 8, c(0xFF475569))
                glow = col; glowA = 0.15f
            }
        }
        if (glowA > 0f) {
            for (y in y0 - 6 until y0 + sh + 12) for (x in x0 - 9 until x0 + sw + 9) {
                if (x in x0 until x0 + sw && y in y0 until y0 + sh) continue
                if (x in 39..61 && y in 33..49) continue
                val dx = max(0, max(x0 - x, x - (x0 + sw - 1)))
                val dy = max(0, max(y0 - y, y - (y0 + sh - 1)))
                val d = sqrt((dx * dx + dy * dy).toFloat())
                val g = glowA * max(0f, 1f - d / 11f)
                if (g > 0.005f) f.add(x, y, glow, g)
            }
        }
    }

    private fun drawNodeCard(
        f: PixelBuffer,
        cx0: Int,
        cy0: Int,
        node: ConnectorNode,
        pulse: Float,
        t: Float,
    ) {
        // 10x9 node card
        val cw = 10; val ch = 9
        val borderCol = if (node.online) {
            lerpColor(c(0xFF15803D), c(0xFF4ADE80), pulse)
        } else {
            if ((t % 1.0f) < 0.55f) c(0xFFEF4444) else c(0xFF7F1D1D)
        }
        f.rect(cx0, cy0, cw, ch, c(0xFF0E1626))
        f.hline(cx0, cx0 + cw - 1, cy0, borderCol) // crisp colored status header strip

        // 2x2 glowing active LED dot
        val ledCol = if (node.online) lerpColor(c(0xFF22C55E), c(0xFF86EFAC), pulse) else borderCol
        f.rect(cx0 + 1, cy0 + 2, 2, 2, ledCol)
        if (node.online) {
            f.blend(cx0 + 3, cy0 + 2, c(0xFF4ADE80), 0.35f)
            f.blend(cx0 + 1, cy0 + 4, c(0xFF4ADE80), 0.35f)
        }

        // OS micro-glyph: Windows 2x2 pane grid vs Linux terminal prompt `>_`
        val isWin = node.os.contains("win") || node.name.contains("win")
        val osCol = if (node.online) (if (isWin) c(0xFF38BDF8) else c(0xFFE2E8F0)) else c(0xFF475569)
        if (isWin) {
            f.set(cx0 + 5, cy0 + 2, osCol); f.set(cx0 + 6, cy0 + 2, osCol)
            f.set(cx0 + 5, cy0 + 3, osCol); f.set(cx0 + 6, cy0 + 3, osCol)
        } else {
            f.set(cx0 + 4, cy0 + 2, osCol); f.set(cx0 + 5, cy0 + 3, osCol); f.set(cx0 + 6, cy0 + 3, c(0xFF4ADE80))
        }

        // Gold crown pixel on Telegram Main active node
        if (node.isMain && node.online) {
            f.set(cx0 + 8, cy0 + 2, c(0xFFFACC15))
            f.set(cx0 + 8, cy0 + 3, c(0xFFF59E0B))
        }

        // CPU load bar (width 8px across card)
        f.hline(cx0 + 1, cx0 + 8, cy0 + 5, c(0xFF1E293B))
        if (node.online) {
            val cpu = ((node.cpuPercent ?: 0f) / 100f).coerceIn(0f, 1f)
            val bw = (cpu * 8f).roundToInt().coerceAtLeast(1)
            val cpuCol = if (cpu > 0.75f) c(0xFFFB923C) else c(0xFF38BDF8)
            f.hline(cx0 + 1, cx0 + bw, cy0 + 5, cpuCol)
        }

        // Battery / health bar + sync indicator pixel at bottom-right
        f.hline(cx0 + 1, cx0 + 6, cy0 + 7, c(0xFF1E293B))
        if (node.online) {
            val batt = ((node.battery ?: 100) / 100f).coerceIn(0.15f, 1f)
            val bbw = (batt * 6f).roundToInt().coerceAtLeast(1)
            f.hline(cx0 + 1, cx0 + bbw, cy0 + 7, c(0xFF22C55E))
            f.set(cx0 + 8, cy0 + 7, if (node.inSync) c(0xFF4ADE80) else c(0xFFF59E0B))
        }
    }

    private fun drawNodeMonitor(f: PixelBuffer, t: Float, env: RoomEnv) {
        val x0 = monScrX; val y0 = monScrY; val mw = monScrW; val mh = monScrH
        // Monitor sleeps when laptop/room sleeps
        if (env.screen == ScreenMode.OFF) {
            f.rect(x0, y0, mw, mh, c(0xFF06080D))
            f.line(x0 + 17, y0 + 2, x0 + 23, y0 + 8, c(0xFF111620))
            f.set(monX + monW - 3, monY + monH - 2, c(0xFF334155)) // standby power LED
            return
        }

        f.rect(x0, y0, mw, mh, c(0xFF080D17))
        // Power LED on monitor chin
        f.set(monX + monW - 3, monY + monH - 2, c(0xFF4ADE80))

        // Top dashboard title bar (2px)
        f.rect(x0, y0, mw, 2, c(0xFF111B2E))
        f.set(x0 + 1, y0, c(0xFF38BDF8)); f.set(x0 + 3, y0, c(0xFF4ADE80)); f.set(x0 + 5, y0, c(0xFF38BDF8))

        val nodes = env.connectorNodes
        val anyOffline = env.connectorAvailable && nodes.any { !it.online }
        val allSynced = !env.connectorAvailable || nodes.all { !it.online || it.inSync }
        val hdrLed = when {
            anyOffline -> if ((t % 0.9f) < 0.5f) c(0xFFEF4444) else c(0xFF7F1D1D)
            !allSynced -> c(0xFFF59E0B)
            else -> c(0xFF22C55E)
        }
        f.set(x0 + mw - 2, y0, hdrLed)

        // PRD B3: Right monitor body reflects live agent_phase while preserving mesh header & LED.
        val phase = env.agentPhase.lowercase()
        if (phase != "idle") {
            drawAgentPhasePane(f, x0, y0 + 3, mw, mh - 4, t, phase)
            val phaseGlow = when (phase) {
                "editing", "running" -> c(0xFF22C55E)
                "waiting" -> c(0xFFF59E0B)
                else -> c(0xFF38BDF8)
            }
            val phaseGlowA = if (phase == "waiting") 0.16f else 0.13f
            for (y in y0 - 8 until y0 + mh + 10) for (x in x0 - 9 until x0 + mw + 9) {
                if (x in monX until monX + monW && y in monY until monY + monH) continue
                if (x in 39..61 && y in 33..49) continue
                if (x in 77..104 && y in 22..24) continue
                if (x in 103..104 && y in 25..55) continue
                val dx = max(0, max(x0 - x, x - (x0 + mw - 1)))
                val dy = max(0, max(y0 - y, y - (y0 + mh - 1)))
                val d = sqrt((dx * dx + dy * dy).toFloat())
                val g = phaseGlowA * max(0f, 1f - d / 9f)
                if (g > 0.005f) f.add(x, y, phaseGlow, g)
            }
            return
        }

        if (!env.connectorAvailable || nodes.isEmpty()) {
            // Idle slow starfield when no mesh nodes are shown
            for (i in 0 until 7) {
                val sx = x0 + 1 + ((hash(i * 19) + (t * 0.6f).toInt()) % (mw - 2))
                val sy = y0 + 3 + (hash(i * 31) % (mh - 5))
                val tw = 0.25f + 0.65f * (0.5f + 0.5f * sin(t * 1.1f + i * 1.7f))
                f.blend(sx, sy, RoomPalette.screenCyan[2], tw)
            }
            return
        }

        val pulse = 0.55f + 0.45f * sin(t * 3.4f)

        // Side-by-side node topology cards + live mesh link bridge in between
        if (nodes.size >= 2) {
            drawNodeCard(f, x0 + 1, y0 + 3, nodes[0], pulse, t)
            drawNodeCard(f, x0 + 15, y0 + 3, nodes[1], pulse, t)

            // Center 4px mesh bridge (x0+11 .. x0+14) at y0+6..y0+8
            val bothUp = nodes[0].online && nodes[1].online
            if (bothUp) {
                f.hline(x0 + 11, x0 + 14, y0 + 7, c(0xFF164E63))
                // Traveling packet bouncing across the Tailscale mesh link
                val cyc = (t * 4.5f) % 6f
                val px = if (cyc < 3f) cyc.toInt() else (5 - cyc.toInt()).coerceIn(0, 3)
                f.set(x0 + 11 + px, y0 + 7, c(0xFF4ADE80))
            } else {
                // Broken link indicator
                f.set(x0 + 12, y0 + 6, c(0xFFEF4444)); f.set(x0 + 13, y0 + 8, c(0xFFEF4444))
                f.set(x0 + 13, y0 + 6, c(0xFFEF4444)); f.set(x0 + 12, y0 + 8, c(0xFFEF4444))
            }
        } else {
            drawNodeCard(f, x0 + 8, y0 + 3, nodes[0], pulse, t)
        }

        // Bottom live ECG / mesh heartbeat waveform strip (y0 + 13..14)
        val waveY = y0 + 14
        val sweep = ((t * 14f).toInt()) % (mw - 2)
        for (ix in 0 until mw - 2) {
            val dist = (sweep - ix + (mw - 2)) % (mw - 2)
            val wy = when {
                !anyOffline && dist == 0 -> waveY - 1
                !anyOffline && dist == 1 -> waveY - 2
                !anyOffline && dist == 2 -> waveY
                else -> waveY
            }
            val wc = when {
                anyOffline -> if ((ix + (t * 4f).toInt()) % 3 == 0) c(0xFFEF4444) else c(0xFF450A0A)
                dist in 0..3 -> lerpColor(c(0xFF4ADE80), c(0xFF166534), dist / 4f)
                else -> c(0xFF143326)
            }
            f.set(x0 + 1 + ix, wy, wc)
        }

        // Smooth ambient monitor glow onto surrounding wall & desk
        val glowCol = if (anyOffline) c(0xFFEF4444) else c(0xFF22C55E)
        val glowA = if (anyOffline) 0.16f else 0.10f
        for (y in y0 - 8 until y0 + mh + 10) for (x in x0 - 9 until x0 + mw + 9) {
            if (x in monX until monX + monW && y in monY until monY + monH) continue
            if (x in 39..61 && y in 33..49) continue
            if (x in 77..104 && y in 22..24) continue
            if (x in 103..104 && y in 25..55) continue
            val dx = max(0, max(x0 - x, x - (x0 + mw - 1)))
            val dy = max(0, max(y0 - y, y - (y0 + mh - 1)))
            val d = sqrt((dx * dx + dy * dy).toFloat())
            val g = glowA * max(0f, 1f - d / 9f)
            if (g > 0.005f) f.add(x, y, glowCol, g)
        }
    }

    private fun drawAgentPhasePane(
        f: PixelBuffer,
        x0: Int,
        y0: Int,
        mw: Int,
        mh: Int,
        t: Float,
        phase: String,
    ) {
        val innerX = x0 + 2
        val innerW = (mw - 4).coerceAtLeast(4)
        when (phase) {
            "reading" -> {
                val scroll = (t * 4f).toInt()
                for (row in 0 until mh step 2) {
                    val len = 6 + (hash((row + scroll) * 17) % (innerW - 6).coerceAtLeast(1))
                    val col = if ((row + scroll) % 4 == 0) RoomPalette.screenCyan[1] else RoomPalette.metal[1]
                    f.hline(innerX, innerX + len.coerceAtMost(innerW - 1), y0 + row, col)
                }
            }
            "editing" -> {
                val scroll = (t * 3f).toInt()
                for (row in 0 until mh step 2) {
                    val kind = (row + scroll) % 5
                    val col = when (kind) {
                        1 -> RoomPalette.screenGreen[1]
                        2 -> RoomPalette.red[2]
                        else -> RoomPalette.metal[1]
                    }
                    val len = 7 + (hash((row + scroll) * 23) % (innerW - 7).coerceAtLeast(1))
                    f.set(innerX, y0 + row, if (kind == 1) RoomPalette.screenGreen[2] else if (kind == 2) RoomPalette.red[3] else col)
                    f.hline(innerX + 2, (innerX + 2 + len).coerceAtMost(x0 + mw - 3), y0 + row, col)
                }
            }
            "running" -> {
                val scroll = (t * 10f).toInt()
                for (row in 0 until mh step 2) {
                    val len = 4 + (hash((row + scroll) * 31) % (innerW - 4).coerceAtLeast(1))
                    val col = if (row + 2 >= mh) RoomPalette.screenGreen[2] else RoomPalette.screenGreen[0]
                    f.hline(innerX, (innerX + len).coerceAtMost(x0 + mw - 3), y0 + row, col)
                }
            }
            "thinking" -> {
                val midY = y0 + mh / 2
                val activeDot = (t * 4f).toInt() % 3
                for (i in 0..2) {
                    val col = if (i == activeDot) RoomPalette.screenCyan[2] else RoomPalette.metal[1]
                    f.rect(x0 + mw / 2 - 5 + i * 4, midY, 2, 2, col)
                }
                if ((t * 3f).toInt() % 2 == 0) {
                    f.vline(x0 + mw - 5, midY - 1, midY + 2, RoomPalette.screenCyan[1])
                }
            }
            "waiting" -> {
                val blink = (t * 3.5f).toInt() % 2 == 0
                val midY = y0 + mh / 2
                f.hline(innerX, x0 + mw - 4, midY - 2, RoomPalette.screenAmber[0])
                f.rect(innerX, midY, 2, 3, if (blink) RoomPalette.screenAmber[2] else RoomPalette.screenAmber[0])
                f.hline(innerX + 4, innerX + 12, midY + 1, RoomPalette.screenAmber[1])
            }
        }
    }

    private fun drawPhone(f: PixelBuffer, t: Float, env: RoomEnv) {
        val x0 = phScrX; val y0 = phScrY
        if (env.phoneAlert) {
            val pulse = 0.55f + 0.45f * sin(t * 9f)
            f.rect(x0, y0, phScrW, phScrH, lerpColor(c(0xFF2A2C6A), c(0xFF7C83F2), pulse))
            f.hline(x0, x0 + 3, y0 + 2, WHITE); f.hline(x0, x0 + 2, y0 + 4, c(0xFFD6D8FF))
            if ((t * 12f).toInt() % 2 == 0) {
                f.set(x0 - 2, y0 + 1, c(0xFFB9BCF8)); f.set(x0 - 2, y0 + 3, c(0xFFB9BCF8))
                f.set(x0 + 5, y0 + 1, c(0xFFB9BCF8)); f.set(x0 + 5, y0 + 3, c(0xFFB9BCF8))
            }
            for (y in y0 - 3..y0 + phScrH + 2) for (x in x0 - 4..x0 + phScrW + 3) {
                val g = 0.18f * pulse * max(0f, 1f - (abs(x - x0 - 1.5f) + abs(y - y0 - 3f)) / 8f)
                if (g > 0.005f && !(x in 24..29 && y in 48..56)) f.add(x, y, c(0xFF7C83F2), g)
            }
        } else {
            f.rect(x0, y0, phScrW, phScrH, if (env.lampOn) c(0xFF162038) else c(0xFF080B12))
            if (env.lampOn) {
                f.ellipse(x0 + 2f, y0 + 3.5f, 1.4f, 1.3f, env.thingBody) // mini Thing wallpaper
                f.set(x0 + 1, y0 + 3, BLACK); f.set(x0 + 2, y0 + 3, BLACK)
            }
        }
    }

    private fun drawMug(f: PixelBuffer) {
        f.rect(mugX, mugY, 3, 4, c(0xFFEDE8DE))
        f.hline(mugX, mugX + 2, mugY, c(0xFF8A5A2B))
        f.vline(mugX + 3, mugY + 1, mugY + 2, c(0xFFCFC8BA))
        f.hline(mugX, mugX + 2, mugY + 3, c(0xFFC9C2B4))
        f.blend(mugX + 4, mugY + 3, BLACK, 0.3f)
    }
}
