package com.thething.app.engine

import kotlin.math.abs
import kotlin.math.roundToInt

/** Whole-room color grade applied after dynamic props for each primary state (PRD 9.4). */
data class StateGrade(val tint: Int, val strength: Float, val dim: Float = 0f) {
    companion object {
        private val BAYER_4X4 = intArrayOf(
            0, 8, 2, 10,
            12, 4, 14, 6,
            3, 11, 1, 9,
            15, 7, 13, 5,
        )

        val NEUTRAL = StateGrade(0xFF000000.toInt(), 0f, 0f)

        fun forState(state: String): StateGrade = when (state) {
            "on_call" -> StateGrade(0xFF281628.toInt(), 0.22f, 0.14f)
            "approval_needed" -> StateGrade(0xFFF59E0B.toInt(), 0.20f, 0.06f)
            "teams_notif" -> StateGrade(0xFF4F46E5.toInt(), 0.12f, 0f)
            "sleeping" -> StateGrade(0xFF181A24.toInt(), 0.0f, 0.14f)
            "water_reminder" -> StateGrade(0xFF38BDF8.toInt(), 0.18f, 0f)
            "overheated" -> StateGrade(0xFFDC2626.toInt(), 0.18f, 0f)
            "media" -> StateGrade(0xFFFFA94D.toInt(), 0.08f, 0f)
            else -> NEUTRAL
        }

        /** Apply state grade using a 4x4 Bayer threshold mask so transitions stay pixel-crisp. */
        fun apply(buf: PixelBuffer, grade: StateGrade, t: Float, filmGrain: Boolean = false) {
            val w = buf.w
            val h = buf.h
            val data = buf.data
            val hasGrade = grade.strength > 0.01f || grade.dim > 0.01f
            val tr = (grade.tint ushr 16) and 255
            val tg = (grade.tint ushr 8) and 255
            val tb = grade.tint and 255
            val grainTick = if (filmGrain) (t * 8f).toInt() else 0

            for (y in 0 until h) {
                val bRow = (y and 3) shl 2
                val rowOff = y * w
                val dy = if (y < 14) 14 - y else if (y >= h - 14) y - (h - 15) else 0
                for (x in 0 until w) {
                    val idx = rowOff + x
                    var col = data[idx]
                    val bayer = BAYER_4X4[bRow + (x and 3)] / 16f

                    if (hasGrade) {
                        var r = (col ushr 16) and 255
                        var g = (col ushr 8) and 255
                        var b = col and 255
                        if (grade.strength > 0.01f && bayer < grade.strength * 2.2f) {
                            val amt = (grade.strength * 0.65f).coerceIn(0f, 0.45f)
                            r = (r + (tr - r) * amt).roundToInt()
                            g = (g + (tg - g) * amt).roundToInt()
                            b = (b + (tb - b) * amt).roundToInt()
                        }
                        if (grade.dim > 0.01f) {
                            val keep = (1f - grade.dim).coerceIn(0.45f, 1f)
                            r = (r * keep).roundToInt()
                            g = (g * keep).roundToInt()
                            b = (b * keep).roundToInt()
                        }
                        col = (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
                    }

                    // 3-step dithered corner vignette (PRD 10.3)
                    val dx = if (x < 18) 18 - x else if (x >= w - 18) x - (w - 19) else 0
                    if (dx > 0 && dy > 0) {
                        val v = (dx / 18f) * (dy / 14f)
                        val step = when {
                            v > 0.62f -> 0.55f
                            v > 0.34f -> 0.32f
                            v > 0.14f -> 0.16f
                            else -> 0f
                        }
                        if (step > 0f && bayer < step * 1.3f) {
                            val r = (((col ushr 16) and 255) * (1f - step * 0.48f)).roundToInt()
                            val g = (((col ushr 8) and 255) * (1f - step * 0.48f)).roundToInt()
                            val b = ((col and 255) * (1f - step * 0.48f)).roundToInt()
                            col = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        }
                    }

                    // Optional 8 fps 1px film grain at ~4% density (PRD 10.3)
                    if (filmGrain) {
                        val n = abs((x * 374761393 + y * 668265263 + grainTick * 1274126177) xor (x * 13)) % 25
                        if (n == 0) {
                            val delta = if (((x + y + grainTick) and 1) == 0) 9 else -9
                            val r = (((col ushr 16) and 255) + delta).coerceIn(0, 255)
                            val g = (((col ushr 8) and 255) + delta).coerceIn(0, 255)
                            val b = ((col and 255) + delta).coerceIn(0, 255)
                            col = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        }
                    }

                    data[idx] = col
                }
            }
        }
    }
}
