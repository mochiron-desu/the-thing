package com.thething.app.engine

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.abs

fun c(v: Long): Int = v.toInt()

val BLACK = c(0xFF000000)
val WHITE = c(0xFFFFFFFF)

fun lerpColor(a: Int, b: Int, t: Float): Int {
    val tt = if (t < 0f) 0f else if (t > 1f) 1f else t
    val ar = (a ushr 16) and 255
    val ag = (a ushr 8) and 255
    val ab = a and 255
    val br = (b ushr 16) and 255
    val bg = (b ushr 8) and 255
    val bb = b and 255
    val r = (ar + (br - ar) * tt).toInt()
    val g = (ag + (bg - ag) * tt).toInt()
    val bl = (ab + (bb - ab) * tt).toInt()
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
}

fun addColor(a: Int, b: Int, t: Float): Int {
    val r = min(255, ((a ushr 16) and 255) + (((b ushr 16) and 255) * t).toInt())
    val g = min(255, ((a ushr 8) and 255) + (((b ushr 8) and 255) * t).toInt())
    val bl = min(255, (a and 255) + ((b and 255) * t).toInt())
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
}

fun scaleColor(a: Int, f: Float): Int {
    val r = min(255, (((a ushr 16) and 255) * f).toInt())
    val g = min(255, (((a ushr 8) and 255) * f).toInt())
    val bl = min(255, ((a and 255) * f).toInt())
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
}

private val BAYER = intArrayOf(0, 8, 2, 10, 12, 4, 14, 6, 3, 11, 1, 9, 15, 7, 13, 5)

/** 4x4 ordered-dither threshold in 0..1 */
fun bayer(x: Int, y: Int): Float = (BAYER[((y and 3) shl 2) or (x and 3)] + 0.5f) / 16f

fun dither(x: Int, y: Int, a: Float): Boolean = a > bayer(x, y)

/** Quantize a light intensity into dithered bands for a pixel-art look. */
fun quantize(i: Float, x: Int, y: Int, steps: Float = 12f): Float =
    floor(i * steps + bayer(x, y)) / steps

class PixelBuffer(val w: Int, val h: Int) {
    val data = IntArray(w * h)

    fun clear(col: Int = 0) = data.fill(col)

    fun inside(x: Int, y: Int) = x >= 0 && y >= 0 && x < w && y < h

    fun set(x: Int, y: Int, col: Int) {
        if (x >= 0 && y >= 0 && x < w && y < h) data[y * w + x] = col
    }

    fun get(x: Int, y: Int): Int = if (inside(x, y)) data[y * w + x] else 0

    fun blend(x: Int, y: Int, col: Int, a: Float) {
        if (!inside(x, y) || a <= 0f) return
        val i = y * w + x
        data[i] = lerpColor(data[i], col, a)
    }

    fun add(x: Int, y: Int, col: Int, a: Float) {
        if (!inside(x, y) || a <= 0f) return
        val i = y * w + x
        data[i] = addColor(data[i], col, a)
    }

    fun rect(x: Int, y: Int, rw: Int, rh: Int, col: Int) {
        val x0 = max(0, x); val y0 = max(0, y)
        val x1 = min(w, x + rw); val y1 = min(h, y + rh)
        for (yy in y0 until y1) {
            val row = yy * w
            for (xx in x0 until x1) data[row + xx] = col
        }
    }

    fun blendRect(x: Int, y: Int, rw: Int, rh: Int, col: Int, a: Float) {
        for (yy in y until y + rh) for (xx in x until x + rw) blend(xx, yy, col, a)
    }

    fun hline(x0: Int, x1: Int, y: Int, col: Int) {
        for (x in min(x0, x1)..max(x0, x1)) set(x, y, col)
    }

    fun vline(x: Int, y0: Int, y1: Int, col: Int) {
        for (y in min(y0, y1)..max(y0, y1)) set(x, y, col)
    }

    /** Filled ellipse sampled at pixel centers. onlyOpaque = paint only over existing pixels. */
    fun ellipse(cx: Float, cy: Float, rx: Float, ry: Float, col: Int, onlyOpaque: Boolean = false) {
        if (rx <= 0f || ry <= 0f) return
        val x0 = floor(cx - rx).toInt(); val x1 = ceil(cx + rx).toInt()
        val y0 = floor(cy - ry).toInt(); val y1 = ceil(cy + ry).toInt()
        for (y in y0..y1) {
            val dy = (y + 0.5f - cy) / ry
            val dy2 = dy * dy
            if (dy2 > 1f) continue
            for (x in x0..x1) {
                val dx = (x + 0.5f - cx) / rx
                if (dx * dx + dy2 <= 1f) {
                    if (onlyOpaque && get(x, y) == 0) continue
                    set(x, y, col)
                }
            }
        }
    }

    fun line(x0: Int, y0: Int, x1: Int, y1: Int, col: Int) {
        var x = x0; var y = y0
        val dx = abs(x1 - x0); val dy = -abs(y1 - y0)
        val sx = if (x0 < x1) 1 else -1
        val sy = if (y0 < y1) 1 else -1
        var err = dx + dy
        while (true) {
            set(x, y, col)
            if (x == x1 && y == y1) break
            val e2 = 2 * err
            if (e2 >= dy) { err += dy; x += sx }
            if (e2 <= dx) { err += dx; y += sy }
        }
    }

    fun tri(ax: Float, ay: Float, bx: Float, by: Float, cx: Float, cy: Float, col: Int) {
        val minX = floor(min(ax, min(bx, cx))).toInt(); val maxX = ceil(max(ax, max(bx, cx))).toInt()
        val minY = floor(min(ay, min(by, cy))).toInt(); val maxY = ceil(max(ay, max(by, cy))).toInt()
        for (y in minY..maxY) for (x in minX..maxX) {
            val px = x + 0.5f; val py = y + 0.5f
            val d1 = (px - bx) * (ay - by) - (ax - bx) * (py - by)
            val d2 = (px - cx) * (by - cy) - (bx - cx) * (py - cy)
            val d3 = (px - ax) * (cy - ay) - (cx - ax) * (py - ay)
            val neg = d1 < 0f || d2 < 0f || d3 < 0f
            val pos = d1 > 0f || d2 > 0f || d3 > 0f
            if (!(neg && pos)) set(x, y, col)
        }
    }

    /** Draw a string-matrix glyph ('#' = pixel). alpha < 1 uses ordered dither. */
    fun glyph(x: Int, y: Int, rows: Array<String>, col: Int, alpha: Float = 1f, shadow: Int = 0) {
        for (r in rows.indices) {
            val row = rows[r]
            for (k in row.indices) {
                if (row[k] != '#') continue
                val px = x + k; val py = y + r
                if (alpha < 1f && !dither(px, py, alpha)) continue
                if (shadow != 0) set(px + 1, py + 1, shadow)
            }
        }
        for (r in rows.indices) {
            val row = rows[r]
            for (k in row.indices) {
                if (row[k] != '#') continue
                val px = x + k; val py = y + r
                if (alpha < 1f && !dither(px, py, alpha)) continue
                set(px, py, col)
            }
        }
    }

    fun copyFrom(src: PixelBuffer) = System.arraycopy(src.data, 0, data, 0, data.size)
}
