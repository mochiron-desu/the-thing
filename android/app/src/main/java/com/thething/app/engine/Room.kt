package com.thething.app.engine

import java.util.Calendar
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

enum class ScreenMode { OFF, IDLE, CODE, APPROVAL, CALL, MUSIC, HOT, BG_CPU, BG_DISK, BG_UPDATE, BG_NET }

class RoomEnv {
    var lampOn = true
    var screen = ScreenMode.IDLE
    var codeScroll = 0f
    var phoneAlert = false
    var mugOnDesk = true
    var shootingStar = -1f
    var isListeningMusic = false
    var weather = "clear"
    var accent = c(0xFF38BDF8)
    var thingBody = c(0xFF4BE8B0)
    var deskClutter = 0
    var chargingLed = false
    var batteryLow = false
    var routerOk = true
    var heatShimmer = false
    var confetti = false

    // Background-activity showcase
    var bgKind: String? = null
    var bgIntensity = 0f
    var bgPhase = 0f
    var carrying = false
    var boxPile = 2
}

/**
 * Pixel room modelled on Mochi's actual room: wooden desk with raised laptop,
 * mech keyboard, phone stand, steel bottle, chai mug, bar lamp, closed Legion,
 * wall-mounted red guitar, pencil mandala, AC unit, navy satin curtains with a
 * balcony gap full of fairy lights, black mesh chair and a beanbag.
 * Virtual resolution: w x 100.
 */
class Room(val w: Int, val h: Int) {
    // ----- Layout (virtual pixels) -----
    val seamY = 79
    val floorY = 89f
    val deskX0 = 18
    val deskX1 = 118
    val deskSurfaceY = 58f
    val chairX = 130f
    val chairSeatY = 75f
    val floorByChairX = 143f
    val deskEdgeX = 112f
    val beanX0 = 158
    val beanCX = 168f
    val beanSeatY = 84f
    val curtainX0 = 146
    val gapX0 = 182
    val gapX1 = 196

    val workX = 68f
    val phoneSpotX = 38f
    val chaiX = 94f
    val guitarSpotX = 34f
    val windowSpotX = 189f
    val readX = 136f
    val pileX = 96

    private val lampX = 90f
    private val lampY = 27f

    val scrX = 41; val scrY = 35; val scrW = 19; val scrH = 11
    val phScrX = 25; val phScrY = 49; val phScrW = 4; val phScrH = 7
    val mugX = 86; val mugY = 54
    private val clockX = 54; private val clockY = 15

    private val stars = listOf(
        3 to 12, 9 to 15, 6 to 21, 12 to 25, 2 to 30, 10 to 33, 5 to 37,
    )

    // ----- Theme -----
    fun resolveTheme(theme: String): String = if (theme == "auto") {
        val hr = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        when (hr) {
            in 5..7 -> "dawn"
            in 8..16 -> "day"
            in 17..19 -> "sunset"
            else -> "night"
        }
    } else theme

    private fun wallColor(theme: String) = when (theme) {
        "day" -> c(0xFF6E665C)
        "dawn" -> c(0xFF5D505C)
        "sunset" -> c(0xFF4C3B45)
        "cyber" -> c(0xFF21253A)
        else -> c(0xFF3A3542)
    }

    // =========================================================
    // BAKE (static layers)
    // =========================================================
    fun bake(lit: Boolean, theme: String): PixelBuffer {
        val b = PixelBuffer(w, h)
        val wall = wallColor(theme)
        drawWalls(b, wall)
        drawMandala(b, wall)
        drawClockFace(b)
        drawAC(b)
        drawShelf(b)
        drawGuitar(b)
        drawWindowOutside(b, theme)
        drawCurtains(b)
        drawFloor(b, wall)
        drawDesk(b)
        drawDeskItems(b)
        drawChair(b)
        drawBeanbag(b)
        if (lit) applyLamp(b) else applyNight(b)
        // Lamp LED strip drawn after light so it stays crisp
        b.hline(82, 98, 26, if (lit) c(0xFFFFF4D8) else c(0xFF3A3A44))
        if (lit) b.hline(84, 96, 27, c(0xFFFFE2A8))
        return b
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
        val ink = lerpColor(wall, c(0xFF15131A), 0.38f)
        val cx = 124f; val cy = 30f
        fun ring(r: Float) {
            val n = (r * 7).toInt()
            for (i in 0 until n) {
                val a = i * 2 * PI / n
                b.set((cx + cos(a) * r).roundToInt(), (cy + sin(a) * r).roundToInt(), ink)
            }
        }
        ring(14f); ring(11.5f); ring(7f); ring(4f); ring(1.5f)
        for (k in 0 until 24) {
            val a0 = k * PI / 12; val a1 = a0 + PI / 24; val a2 = a0 + PI / 12
            b.line((cx + cos(a0) * 11.5f).roundToInt(), (cy + sin(a0) * 11.5f).roundToInt(),
                (cx + cos(a1) * 14f).roundToInt(), (cy + sin(a1) * 14f).roundToInt(), ink)
            b.line((cx + cos(a1) * 14f).roundToInt(), (cy + sin(a1) * 14f).roundToInt(),
                (cx + cos(a2) * 11.5f).roundToInt(), (cy + sin(a2) * 11.5f).roundToInt(), ink)
        }
        for (k in 0 until 8) {
            val a = k * PI / 4
            b.line((cx + cos(a) * 4f).roundToInt(), (cy + sin(a) * 4f).roundToInt(),
                (cx + cos(a) * 7f).roundToInt(), (cy + sin(a) * 7f).roundToInt(), ink)
            val am = a + PI / 8
            b.set((cx + cos(am) * 9.3f).roundToInt(), (cy + sin(am) * 9.3f).roundToInt(), ink)
        }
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

    private fun drawWindowOutside(b: PixelBuffer, theme: String) {
        val (top, bottom) = when (theme) {
            "day" -> c(0xFF5D93CF) to c(0xFFB9D7EE)
            "dawn" -> c(0xFF3D3B73) to c(0xFFF2A58C)
            "sunset" -> c(0xFF2E2252) to c(0xFFE58A5C)
            "cyber" -> c(0xFF080420) to c(0xFF3A1460)
            else -> c(0xFF050919) to c(0xFF1A2046)
        }
        for (y in 10 until seamY) {
            val t = ((y - 10) / 50f).coerceIn(0f, 1f)
            for (x in gapX0..gapX1) b.set(x, y, lerpColor(top, bottom, t))
        }
        // distant buildings
        val bld = if (theme == "day") c(0xFF8C95A8) else c(0xFF0A0E20)
        val heights = intArrayOf(44, 44, 44, 40, 40, 40, 40, 47, 47, 47, 38, 38, 38, 42, 42)
        for (i in 0..(gapX1 - gapX0)) {
            val top0 = heights[i % heights.size]
            for (y in top0 until 62) b.set(gapX0 + i, y, bld)
        }
        if (theme != "day") {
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

    private fun drawCurtains(b: PixelBuffer) {
        val deep = c(0xFF050B1E); val light = c(0xFF2B4D9C); val sheen = c(0xFF5A80D0)
        for (x in curtainX0 until w) {
            if (x in gapX0..gapX1) continue
            val local = x - curtainX0
            val ph = (local % 7) / 7f
            val s = 0.5f + 0.5f * cos(ph * 2 * PI).toFloat()
            val base = lerpColor(deep, light, s.pow(1.4f))
            val hem = seamY + if (local % 7 in 2..4) 1 else 0
            for (y in 10 until hem) {
                var col = base
                if (s > 0.94f && y in 13 until seamY - 2 && (y + local) % 5 != 0) col = sheen
                col = lerpColor(col, deep, (y - 10) / 70f * 0.3f)
                if (y < 13) col = lerpColor(col, deep, 0.35f)
                b.set(x, y, col)
            }
        }
        // shadow edges at the gap
        b.vline(gapX0 - 1, 10, seamY, c(0xFF03060F))
        b.vline(gapX1 + 1, 10, seamY, c(0xFF03060F))
        // rod + finial + rings
        b.rect(curtainX0 - 3, 8, w - curtainX0 + 3, 2, c(0xFFD8CFBF))
        b.hline(curtainX0 - 3, w, 9, c(0xFFA69D8E))
        b.ellipse(curtainX0 - 4.5f, 9f, 1.8f, 1.8f, c(0xFFEFE8DA))
        var rx = curtainX0 + 3
        while (rx < w) { if (rx !in gapX0..gapX1) { b.set(rx, 10, c(0xFF2B2F3A)); b.set(rx, 7, c(0xFF2B2F3A)) }; rx += 7 }
    }

    private fun drawFloor(b: PixelBuffer, wall: Int) {
        val base = lerpColor(wall, c(0xFF1B1920), 0.4f)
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

    private fun drawDesk(b: PixelBuffer) {
        val top = c(0xFFA06A3C); val topBack = c(0xFF835530)
        val edgeHi = c(0xFFC48A52); val edge = c(0xFF7A4A27)
        val body = c(0xFF5E3A20); val bodyDk = c(0xFF46291A); val cavity = c(0xFF16121A)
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

    private fun drawDeskItems(b: PixelBuffer) {
        // world-map mat
        b.rect(26, 56, 50, 3, c(0xFF1A2030))
        for (i in 0 until 14) b.set(29 + (i * 37) % 44, 56 + (i * 5) % 3, c(0xFF3A4458))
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
        b.hline(63, 69, 58, c(0xFF3B6FD8)); b.set(69, 58, WHITE)
        // phone stand
        b.rect(23, 57, 8, 1, c(0xFF22252C))
        b.rect(24, 48, 6, 9, c(0xFF101319))
        b.rect(phScrX, phScrY, phScrW, phScrH, c(0xFF0E1320))
        b.rect(31, 56, 2, 2, c(0xFFF2EEE6)); b.set(31, 55, c(0xFFF2EEE6)); b.set(32, 56, c(0xFFE7A0A8)) // toy
        // charger brick + cables
        b.rect(70, 57, 4, 2, c(0xFF2A2A30))
        b.line(62, 49, 65, 53, c(0xFF1E2027)); b.line(65, 53, 70, 57, c(0xFF1E2027))
        // steel bottle
        b.rect(79, 44, 4, 2, c(0xFF555B66))
        b.rect(79, 46, 4, 12, c(0xFF9AA3AE))
        b.vline(80, 47, 56, c(0xFFE3E8EE))
        b.vline(82, 46, 57, c(0xFF6E7681))
        b.blendRect(83, 50, 1, 8, BLACK, 0.3f)
        // bar lamp
        b.rect(98, 57, 7, 1, c(0xFF1C1F26)); b.rect(99, 56, 5, 1, c(0xFF2A2E36))
        b.vline(101, 28, 55, c(0xFF2C313B)); b.vline(102, 28, 55, c(0xFF4A505C))
        b.set(101, 27, c(0xFF2C313B)); b.set(100, 26, c(0xFF2C313B))
        b.rect(80, 24, 21, 2, c(0xFF1C2028))
        b.hline(80, 100, 24, c(0xFF343A46))
        // closed Legion
        b.rect(105, 56, 12, 2, c(0xFF1F222A))
        b.hline(105, 116, 56, c(0xFF3A3F4A))
        b.set(110, 56, c(0xFF6C7380))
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

    private fun applyLamp(b: PixelBuffer) {
        val warm = c(0xFFFFD39A)
        for (y in 0 until h) for (x in 0 until w) {
            val q = quantize(lampIntensity(x, y), x, y, 14f)
            if (q > 0f) b.data[y * w + x] = addColor(b.data[y * w + x], warm, q)
        }
    }

    private fun applyNight(b: PixelBuffer) {
        val moon = c(0xFF6A88D8)
        val mx = (gapX0 + gapX1) / 2f
        for (y in 0 until h) for (x in 0 until w) {
            var col = scaleColor(b.data[y * w + x], 0.62f)
            val d = sqrt((x - mx) * (x - mx) + (y - 45f) * (y - 45f))
            val q = quantize(0.14f * max(0f, 1f - d / 85f), x, y, 10f)
            if (q > 0f) col = addColor(col, moon, q)
            b.data[y * w + x] = col
        }
    }

    // =========================================================
    // DYNAMIC (per frame)
    // =========================================================
    fun drawDynamic(f: PixelBuffer, t: Float, env: RoomEnv, theme: String) {
        drawSky(f, t, env, theme)
        drawClockHands(f)
        drawACLife(f, t, env)
        drawScreen(f, t, env)
        drawPhone(f, t, env)
        if (env.mugOnDesk) drawMug(f)
        drawTelemetryEffects(f, t, env)
        drawBackgroundActivity(f, t, env)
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
                val fx = 111; val fy = 53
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
                f.glyph(71, 50 - rise.toInt(), BOLT_GLYPH, c(0xFFFACC15), 1f - rise / 10f)
                f.set(73, 57, if ((t % 1.2f) < 0.8f) c(0xFF4ADE80) else c(0xFF166534))
            }
        }
    }

    /** Props held by The Thing; drawn after the character so they sit on top. */
    fun drawCarry(f: PixelBuffer, rig: CharacterRig, env: RoomEnv) {
        if (!env.carrying || env.bgKind == null) return
        drawBox(f, (rig.x - 3f).roundToInt(), (rig.y - 22f).roundToInt())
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
            f.rect(74, 57, 5, 1, c(0xFFE2E8F0))
            if (env.deskClutter >= 2) {
                f.rect(76, 56, 4, 1, c(0xFFCBD5E1))
                f.rect(81, 57, 3, 1, c(0xFFFDE68A))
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

        // Confetti burst on build/test pass or agent completion
        if (env.confetti) {
            val cols = intArrayOf(c(0xFF4ADE80), c(0xFF38BDF8), c(0xFFFACC15), c(0xFFF472B6))
            for (i in 0..11) {
                val cx = 24 + ((i * 15 + (sin(t * 2.5f + i) * 4f).toInt() + 100) % 140)
                val cy = 14 + ((i * 9 + (t * 24f).toInt()) % 56)
                f.set(cx, cy, cols[i % cols.size])
            }
        }
    }

    private fun drawSky(f: PixelBuffer, t: Float, env: RoomEnv, theme: String) {
        val wx = env.weather
        if (theme != "day" && wx == "clear") {
            stars.forEachIndexed { i, (sx, sy) ->
                val tw = 0.5f + 0.5f * sin(t * 1.7f + i * 2.3f)
                if (tw > 0.25f) f.blend(gapX0 + sx, sy, WHITE, tw * 0.9f)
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
                // Storm flash
                if (wx == "storm" && (t % 7.5f) < 0.12f) {
                    f.blendRect(gapX0, 10, gapX1 - gapX0 + 1, 52, WHITE, 0.35f)
                }
                val rainCol = c(0xFF7DD3FC)
                for (i in 0 until 14) {
                    val rx = gapX0 + (i * 5 + (t * 8f).toInt()) % (gapX1 - gapX0 + 1)
                    val ry = 10 + ((i * 11 + (t * 36f).toInt()) % 51)
                    f.set(rx, ry, rainCol)
                    if (ry + 1 < 62) f.blend(rx - 1, ry + 1, rainCol, 0.55f)
                }
            }
            "snow" -> {
                for (i in 0 until 12) {
                    val sx = gapX0 + ((i * 7 + (sin(t + i) * 2f).toInt() + 20) % (gapX1 - gapX0 + 1))
                    val sy = 10 + ((i * 9 + (t * 10f).toInt()) % 52)
                    f.set(sx, sy, WHITE)
                }
            }
        }
        // fairy light strings (catenary)
        val bulbCols = intArrayOf(c(0xFFFFD166), c(0xFFFFA94D), c(0xFFFF8FA3), c(0xFFFFE8A3))
        for ((sIdx, baseY) in intArrayOf(18, 33).withIndex()) {
            val mid = (gapX0 + gapX1) / 2f
            val half = (gapX1 - gapX0) / 2f
            for (x in gapX0..gapX1) {
                val k = (x - mid) / half
                val y = (baseY + 4f * (1f - k * k)).roundToInt()
                f.set(x, y, c(0xFF2A2420))
                if ((x + sIdx) % 3 == 0) {
                    val idx = x + sIdx * 5
                    val on = sin(t * 2.1f + idx * 1.37f) > -0.35f
                    val col = bulbCols[idx % bulbCols.size]
                    if (on) {
                        f.set(x, y + 1, col)
                        f.blend(x - 1, y + 1, col, 0.25f); f.blend(x + 1, y + 1, col, 0.25f)
                        f.blend(x, y + 2, col, 0.3f)
                    } else f.set(x, y + 1, lerpColor(col, BLACK, 0.6f))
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

    private fun drawClockHands(f: PixelBuffer) {
        val cal = Calendar.getInstance()
        val min = cal.get(Calendar.MINUTE)
        val hr = cal.get(Calendar.HOUR) + min / 60f
        val ma = (min / 60f) * 2 * PI - PI / 2
        val ha = (hr / 12f) * 2 * PI - PI / 2
        val cx = clockX; val cy = clockY
        f.line(cx, cy, (cx + cos(ma) * 3.6).roundToInt(), (cy + sin(ma) * 3.6).roundToInt(), c(0xFF2A2630))
        f.line(cx, cy, (cx + cos(ha) * 2.3).roundToInt(), (cy + sin(ha) * 2.3).roundToInt(), c(0xFFB3202A))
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
                    f.hline(xs, min(x0 + sw - 2, xs + len), yy, col)
                    if (hash(idx * 13) % 3 == 0) f.hline(xs + len + 2, min(x0 + sw - 2, xs + len + 4), yy, cols[(hash(idx) + 1) % cols.size])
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
                val q = quantize(glowA * max(0f, 1f - d / 11f), x, y, 10f)
                if (q > 0f) f.add(x, y, glow, q)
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
                val q = quantize(0.18f * pulse * max(0f, 1f - (abs(x - x0 - 1.5f) + abs(y - y0 - 3f)) / 8f), x, y, 8f)
                if (q > 0f && !(x in 24..29 && y in 48..56)) f.add(x, y, c(0xFF7C83F2), q)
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
