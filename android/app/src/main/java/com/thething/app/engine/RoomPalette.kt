package com.thething.app.engine

/** Named material ramps for the room. Colors stay in the pixel-art palette before lighting. */
object RoomPalette {
    val wall = intArrayOf(0xFF1E1B2E.toInt(), 0xFF2E2A45.toInt(), 0xFF453F5E.toInt(), 0xFF6B6382.toInt(), 0xFFA39BB0.toInt())
    val floor = intArrayOf(0xFF14121F.toInt(), 0xFF221E30.toInt(), 0xFF342E46.toInt(), 0xFF4B4462.toInt())
    val wood = intArrayOf(0xFF2B1A1E.toInt(), 0xFF4A2C2A.toInt(), 0xFF7A4A33.toInt(), 0xFFB0714A.toInt(), 0xFFE0A56E.toInt())
    val curtain = intArrayOf(0xFF0F1424.toInt(), 0xFF1A2340.toInt(), 0xFF27365E.toInt(), 0xFF3C5088.toInt())
    val metal = intArrayOf(0xFF1F2430.toInt(), 0xFF3A4352.toInt(), 0xFF66738A.toInt(), 0xFFA5B1C4.toInt(), 0xFFDDE6F2.toInt())
    val red = intArrayOf(0xFF5C1A2B.toInt(), 0xFF9E2A3C.toInt(), 0xFFE03C4B.toInt(), 0xFFFF8A8A.toInt())
    val lamp = intArrayOf(0xFF7A4B2A.toInt(), 0xFFC98B4E.toInt(), 0xFFF2C57C.toInt(), 0xFFFFF1C9.toInt())
    val plant = intArrayOf(0xFF1F3B2D.toInt(), 0xFF2F6B45.toInt(), 0xFF4FA05F.toInt(), 0xFF8AD28A.toInt())
    val beanbag = intArrayOf(0xFF2A1F4D.toInt(), 0xFF44347A.toInt(), 0xFF6A55B5.toInt(), 0xFF9A86E6.toInt())
    val orange = intArrayOf(0xFF7A2B0F.toInt(), 0xFFC94A14.toInt(), 0xFFFF6A1F.toInt(), 0xFFFFB27A.toInt())
    val screenCyan = intArrayOf(0xFF0B3A4A.toInt(), 0xFF38BDF8.toInt(), 0xFF7DD3FC.toInt())
    val screenGreen = intArrayOf(0xFF0F3D2A.toInt(), 0xFF10B981.toInt(), 0xFF6EE7B7.toInt())
    val screenAmber = intArrayOf(0xFF4A2F05.toInt(), 0xFFF59E0B.toInt(), 0xFFFCD34D.toInt())

    val allBaseColors: IntArray by lazy {
        listOf(wall, floor, wood, curtain, metal, red, lamp, plant, beanbag, orange, screenCyan, screenGreen, screenAmber)
            .flatMap { it.asIterable() }.toIntArray()
    }

    /** Shift shadows toward violet and highlights toward warm yellow, one small step at a time. */
    fun shade(color: Int, step: Int): Int {
        if (step == 0) return color
        val hsv = rgbToHsv(color)
        val targetHue = if (step < 0) 270f else 44f
        val amount = (kotlin.math.abs(step) * 0.035f).coerceAtMost(0.18f)
        val delta = (targetHue - hsv[0] + 540f) % 360f - 180f
        hsv[0] = (hsv[0] + delta * amount + 360f) % 360f
        hsv[1] = (hsv[1] + if (step < 0) 0.05f * kotlin.math.abs(step) else 0f).coerceIn(0f, 1f)
        hsv[2] = (hsv[2] + step * 0.09f).coerceIn(0.04f, 0.98f)
        return hsvToArgb((color ushr 24) and 255, hsv)
    }

    private fun rgbToHsv(color: Int): FloatArray {
        val r = ((color ushr 16) and 255) / 255f
        val g = ((color ushr 8) and 255) / 255f
        val b = (color and 255) / 255f
        val hi = maxOf(r, g, b); val lo = minOf(r, g, b); val d = hi - lo
        val h = when {
            d == 0f -> 0f
            hi == r -> 60f * (((g - b) / d) % 6f)
            hi == g -> 60f * ((b - r) / d + 2f)
            else -> 60f * ((r - g) / d + 4f)
        }.let { if (it < 0f) it + 360f else it }
        return floatArrayOf(h, if (hi == 0f) 0f else d / hi, hi)
    }

    private fun hsvToArgb(alpha: Int, hsv: FloatArray): Int {
        val h = hsv[0] / 60f; val s = hsv[1]; val v = hsv[2]
        val chroma = v * s; val x = chroma * (1f - kotlin.math.abs(h % 2f - 1f)); val m = v - chroma
        val (r0, g0, b0) = when (h.toInt()) {
            0 -> Triple(chroma, x, 0f); 1 -> Triple(x, chroma, 0f); 2 -> Triple(0f, chroma, x)
            3 -> Triple(0f, x, chroma); 4 -> Triple(x, 0f, chroma); else -> Triple(chroma, 0f, x)
        }
        val r = ((r0 + m) * 255f).toInt().coerceIn(0, 255)
        val g = ((g0 + m) * 255f).toInt().coerceIn(0, 255)
        val b = ((b0 + m) * 255f).toInt().coerceIn(0, 255)
        return (alpha shl 24) or (r shl 16) or (g shl 8) or b
    }
}
