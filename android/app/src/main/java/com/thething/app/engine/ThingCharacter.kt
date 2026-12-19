package com.thething.app.engine

import androidx.compose.ui.graphics.toArgb
import com.thething.app.ui.CharacterPalette
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

enum class Pose {
    IDLE,
    WALK,
    HOP,
    WORK,
    APPROVAL,
    CALL,
    MUSIC,
    CHAI,
    STRETCH,
    WINDOW,
    SLEEP,
    HOT,
    HAPPY,
    NOTIF,
}

class CharacterRig {
    var x = 143f
    var y = 89f
    var facing = 1 // 1 = right, -1 = left
    var pose = Pose.IDLE
    var walkPhase = 0f
    var blinkTimer = 0f
    var isBlinking = false
    var lookOffset = 0 // -1, 0, 1
    var headphonesOn = false
}

private val NOTE_GLYPH = arrayOf(
    "..##",
    "..#.",
    ".##.",
    "##..",
    "#...",
)

private val Z_GLYPH = arrayOf(
    "###",
    "..#",
    ".#.",
    "#..",
    "###",
)

private val HEART_GLYPH = arrayOf(
    ".#.#.",
    "#####",
    "#####",
    ".###.",
    "..#..",
)

private fun Int.toArgbInt(): Int = this

/**
 * Draws the rigged pixel character directly into PixelBuffer with sub-pixel
 * breathing, blinking, squash/stretch, directional walk cycle, and props.
 */
fun drawCharacter(
    buf: PixelBuffer,
    rig: CharacterRig,
    pal: CharacterPalette,
    accessory: String,
    t: Float,
) {
    val outline = pal.outline.toArgb()
    val body = pal.body.toArgb()
    val shade = pal.shade.toArgb()
    val hi = pal.highlight.toArgb()
    val eye = pal.eye.toArgb()
    val blush = pal.blush.toArgb()
    val accent = pal.accent.toArgb()

    val cx = rig.x
    val groundY = rig.y
    val f = rig.facing

    // Contact shadow on surface
    buf.blendRect((cx - 5).roundToInt(), groundY.roundToInt(), 11, 1, BLACK, 0.45f)

    if (rig.pose == Pose.SLEEP) {
        // Curled-up sleeping blob on the beanbag/floor
        val breathe = sin(t * 2.1f) * 0.45f
        val sy = groundY - 3.5f + breathe * 0.4f
        buf.ellipse(cx, sy, 6.2f, 3.8f, outline)
        buf.ellipse(cx, sy, 5.2f, 2.9f, body)
        buf.ellipse(cx - 1.5f, sy - 1f, 2.5f, 1.1f, hi)
        // Little ears
        buf.tri(cx - 4f, sy - 2f, cx - 5.5f, sy - 5f, cx - 2f, sy - 3f, outline)
        buf.tri(cx - 3.8f, sy - 2.2f, cx - 4.8f, sy - 4.2f, cx - 2.5f, sy - 3f, body)
        buf.tri(cx + 2f, sy - 2.5f, cx + 4.5f, sy - 5f, cx + 4.5f, sy - 2f, outline)
        buf.tri(cx + 2.5f, sy - 2.5f, cx + 4f, sy - 4.2f, cx + 4f, sy - 2.2f, body)
        // Closed happy eyes & blush
        buf.hline((cx - 3).roundToInt(), (cx - 1).roundToInt(), sy.roundToInt(), eye)
        buf.hline((cx + 1).roundToInt(), (cx + 3).roundToInt(), sy.roundToInt(), eye)
        buf.set((cx - 4).roundToInt(), (sy + 1).roundToInt(), blush)
        buf.set((cx + 4).roundToInt(), (sy + 1).roundToInt(), blush)
        // Floating Zzz
        val zOff = (t * 2.5f) % 6f
        val zAlpha = 1f - zOff / 6f
        buf.glyph((cx + 6).roundToInt(), (sy - 5 - zOff).roundToInt(), Z_GLYPH, accent, zAlpha)
        return
    }

    // Smooth inhale -> hold -> relax cycle for Pose.STRETCH
    val stretchAmt = if (rig.pose == Pose.STRETCH) {
        (sin(t * 1.8f) * 0.7f + 0.55f).coerceIn(0f, 1f)
    } else {
        0f
    }

    // Procedural vertical bob, squash & stretch
    val bob = when (rig.pose) {
        Pose.WALK -> -abs(sin(rig.walkPhase)) * 1.4f
        Pose.HOP -> -1.5f
        Pose.WORK -> sin(t * 14f) * 0.35f
        Pose.MUSIC -> -abs(sin(t * 5.2f)) * 1.3f
        Pose.APPROVAL -> -abs(sin(t * 7.5f)) * 2.0f
        Pose.HAPPY -> -abs(sin(t * 9f)) * 2.5f
        Pose.STRETCH -> -stretchAmt * 0.7f
        else -> sin(t * 2.6f) * 0.45f
    }

    // Preserve volume: taller & slightly narrower when stretching, never bloated both ways
    val stretchX = -stretchAmt * 0.55f
    val stretchY = stretchAmt * 1.6f

    val bodyY = groundY - 5.5f + bob - stretchY * 0.45f
    val headY = bodyY - 5.8f - stretchY * 0.55f

    // --- LEGS ---
    val stride = if (rig.pose == Pose.WALK) sin(rig.walkPhase) * 2.4f else 0f
    val liftL = if (rig.pose == Pose.WALK) maxOf(0f, cos(rig.walkPhase)) * 1.2f else 0f
    val liftR = if (rig.pose == Pose.WALK) maxOf(0f, -cos(rig.walkPhase)) * 1.2f else 0f

    val lx = (cx - 2.3f + stride).roundToInt()
    val rx = (cx + 2.3f - stride).roundToInt()
    val ly = (groundY - 1f - liftL).roundToInt()
    val ry = (groundY - 1f - liftR).roundToInt()

    buf.rect(lx - 1, ly - 2, 3, 3, outline)
    buf.rect(lx - 1, ly - 2, 2, 2, shade)
    buf.rect(rx - 1, ry - 2, 3, 3, outline)
    buf.rect(rx - 1, ry - 2, 2, 2, shade)

    // --- TAIL ---
    val tailWag = sin(t * if (rig.pose == Pose.HAPPY || rig.pose == Pose.MUSIC) 10f else 3f) * 1.5f
    val tx = cx - f * 5.2f
    val ty = bodyY + 1f + tailWag * 0.5f
    buf.line(cx.roundToInt(), (bodyY + 1f).roundToInt(), tx.roundToInt(), (ty - 2f).roundToInt(), outline)
    buf.set(tx.roundToInt(), (ty - 2f).roundToInt(), body)

    // --- TORSO ---
    val rxBody = 5.0f + stretchX
    val ryBody = 4.2f + stretchY * 0.5f
    buf.ellipse(cx, bodyY, rxBody + 0.9f, ryBody + 0.9f, outline)
    buf.ellipse(cx, bodyY, rxBody, ryBody, body)
    buf.ellipse(cx, bodyY + 1.5f, rxBody - 0.8f, ryBody * 0.5f, shade, onlyOpaque = true)

    // --- ARMS ---
    val armSwing = if (rig.pose == Pose.WALK) -stride * 0.9f else 0f
    when (rig.pose) {
        Pose.WORK -> {
            // Typing arms reaching toward keyboard
            val typL = if ((t * 12f).toInt() % 2 == 0) 0 else -1
            val typR = if ((t * 12f).toInt() % 2 == 1) 0 else -1
            buf.rect((cx - 6f).roundToInt(), (bodyY - 1 + typL).roundToInt(), 2, 3, outline)
            buf.set((cx - 5f).roundToInt(), (bodyY - 1 + typL).roundToInt(), body)
            buf.rect((cx + 4f).roundToInt(), (bodyY - 1 + typR).roundToInt(), 2, 3, outline)
            buf.set((cx + 4f).roundToInt(), (bodyY - 1 + typR).roundToInt(), body)
        }
        Pose.STRETCH -> {
            // Chunky stubby arms smoothly reaching up & outward outside the head/ears
            val reach = stretchAmt
            val wiggle = if (reach > 0.7f) sin(t * 12f) * 0.5f else 0f
            val shY = (bodyY - 1.2f).roundToInt()
            val handX = (6.6f + reach * 1.6f + wiggle).roundToInt()
            val handY = (bodyY - 1.5f - reach * 8.5f).roundToInt()

            // Left arm (2px chunky rounded capsule + body fill)
            val lx0 = (cx - 4.8f).roundToInt()
            val lx1 = (cx - handX).roundToInt()
            buf.line(lx0, shY, lx1, handY, outline)
            buf.line(lx0, shY - 1, lx1, handY - 1, outline)
            buf.line(lx0, shY, lx1, handY - 1, body)
            buf.rect(lx1 - 1, handY - 1, 2, 2, outline)
            buf.set(lx1, handY - 1, body)

            // Right arm
            val rx0 = (cx + 4.8f).roundToInt()
            val rx1 = (cx + handX).roundToInt()
            buf.line(rx0, shY, rx1, handY, outline)
            buf.line(rx0, shY - 1, rx1, handY - 1, outline)
            buf.line(rx0, shY, rx1, handY - 1, body)
            buf.rect(rx1, handY - 1, 2, 2, outline)
            buf.set(rx1, handY - 1, body)
        }
        Pose.APPROVAL -> {
            // Right arm waving an alert flag!
            val wave = sin(t * 10f) * 1.5f
            buf.line((cx + 4).roundToInt(), (bodyY - 1).roundToInt(), (cx + 7).roundToInt(), (headY - 2 + wave).roundToInt(), outline)
            // Tiny ! sign
            val fy = (headY - 6 + wave).roundToInt()
            val fx = (cx + 8).roundToInt()
            buf.vline(fx, fy, fy + 2, c(0xFFF59E0B))
            buf.set(fx, fy + 4, c(0xFFF59E0B))
            buf.rect((cx - 6).roundToInt(), (bodyY - 1).roundToInt(), 2, 3, outline)
        }
        Pose.CHAI -> {
            // Holding warm chai mug with steam
            buf.rect((cx + f * 5).roundToInt(), (bodyY - 1).roundToInt(), 3, 3, WHITE)
            buf.hline((cx + f * 5).roundToInt(), (cx + f * 7).roundToInt(), (bodyY - 1).roundToInt(), c(0xFF9C6B3E))
            val sy = (t * 3f) % 4f
            buf.blend((cx + f * 6).roundToInt(), (bodyY - 3 - sy).roundToInt(), WHITE, 1f - sy / 4f)
            buf.rect((cx - f * 6).roundToInt(), bodyY.roundToInt(), 2, 3, outline)
        }
        else -> {
            buf.rect((cx - 5.5f + armSwing).roundToInt(), (bodyY - 1).roundToInt(), 2, 3, outline)
            buf.set((cx - 5.0f + armSwing).roundToInt(), bodyY.roundToInt(), body)
            buf.rect((cx + 4.0f - armSwing).roundToInt(), (bodyY - 1).roundToInt(), 2, 3, outline)
            buf.set((cx + 4.5f - armSwing).roundToInt(), bodyY.roundToInt(), body)
        }
    }

    // --- HEAD & EARS ---
    val hx = cx + f * 0.4f
    // Ears
    buf.tri(hx - 5.5f, headY - 2f, hx - 6.2f, headY - 7.5f, hx - 1.5f, headY - 4f, outline)
    buf.tri(hx - 5.0f, headY - 2.5f, hx - 5.6f, headY - 6.2f, hx - 2.2f, headY - 3.8f, body)
    buf.tri(hx + 1.5f, headY - 4f, hx + 6.2f, headY - 7.5f, hx + 5.5f, headY - 2f, outline)
    buf.tri(hx + 2.2f, headY - 3.8f, hx + 5.6f, headY - 6.2f, hx + 5.0f, headY - 2.5f, body)

    // Head ellipse + shading + forehead highlight
    buf.ellipse(hx, headY, 6.4f, 5.2f, outline)
    buf.ellipse(hx, headY, 5.5f, 4.3f, body)
    buf.ellipse(hx - 1.2f, headY - 2.3f, 2.8f, 1.1f, hi, onlyOpaque = true)

    // --- FACE (Crisp, expressive eyes!) ---
    val eyeShift = if (rig.pose == Pose.WALK) f else rig.lookOffset
    val exL = (hx - 2.2f + eyeShift * 0.7f).roundToInt()
    val exR = (hx + 2.2f + eyeShift * 0.7f).roundToInt()
    val ey = (headY + 0.3f).roundToInt()

    when {
        rig.pose == Pose.HAPPY -> {
            // Happy ^ ^ eyes
            buf.set(exL - 1, ey, eye); buf.set(exL, ey - 1, eye); buf.set(exL + 1, ey, eye)
            buf.set(exR - 1, ey, eye); buf.set(exR, ey - 1, eye); buf.set(exR + 1, ey, eye)
            val hy = (t * 4f) % 5f
            buf.glyph((hx - 2).roundToInt(), (headY - 11 - hy).roundToInt(), HEART_GLYPH, c(0xFFFF4D6D), 1f - hy / 5f)
        }
        rig.pose == Pose.STRETCH && stretchAmt > 0.35f -> {
            // Satisfied squinted ^ ^ eyes while stretching
            buf.set(exL - 1, ey, eye); buf.set(exL, ey - 1, eye); buf.set(exL + 1, ey, eye)
            buf.set(exR - 1, ey, eye); buf.set(exR, ey - 1, eye); buf.set(exR + 1, ey, eye)
        }
        rig.isBlinking -> {
            buf.hline(exL - 1, exL + 1, ey, eye)
            buf.hline(exR - 1, exR + 1, ey, eye)
        }
        rig.pose == Pose.HOT -> {
            // Dizzy X / wide eyes + sweat drop
            buf.rect(exL, ey - 1, 2, 2, c(0xFFEF4444))
            buf.rect(exR, ey - 1, 2, 2, c(0xFFEF4444))
            val swY = (t * 5f) % 4f
            buf.set((hx + 6).roundToInt(), (headY - 2 + swY).roundToInt(), c(0xFF38BDF8))
        }
        else -> {
            // Crisp 2x2 eyes with 1px white sparkle!
            buf.rect(exL, ey - 1, 2, 2, eye)
            buf.rect(exR, ey - 1, 2, 2, eye)
            buf.set(exL, ey - 1, WHITE)
            buf.set(exR, ey - 1, WHITE)
        }
    }

    // Cheek blush & tiny mouth
    buf.set((hx - 3.6f).roundToInt(), (headY + 1.8f).roundToInt(), blush)
    buf.set((hx + 3.6f).roundToInt(), (headY + 1.8f).roundToInt(), blush)
    buf.set(hx.roundToInt(), (headY + 1.8f).roundToInt(), outline)

    // --- STATE HEADGEAR (Headphones / Headset - supports overlapping states!) ---
    if (rig.headphonesOn || rig.pose == Pose.MUSIC || rig.pose == Pose.CALL) {
        // Headband arch
        for (dx in -5..5) {
            val ay = (headY - 4.8f + (dx * dx) * 0.08f).roundToInt()
            buf.set((hx + dx).roundToInt(), ay, accent)
        }
        // Ear cups
        buf.rect((hx - 6.8f).roundToInt(), (headY - 1.5f).roundToInt(), 2, 4, accent)
        buf.rect((hx + 5.2f).roundToInt(), (headY - 1.5f).roundToInt(), 2, 4, accent)

        if (rig.pose == Pose.CALL) {
            // Mic boom + blinking red ON AIR pixel
            buf.line((hx + 5).roundToInt(), (headY + 2).roundToInt(), (hx + 1).roundToInt(), (headY + 3).roundToInt(), c(0xFF94A3B8))
            if ((t % 1.0f) < 0.6f) {
                buf.rect((hx - 8).roundToInt(), (headY - 8).roundToInt(), 2, 2, c(0xFFEF4444))
            }
        } else {
            // Floating music note
            val ny = (t * 3.5f) % 6f
            buf.glyph((hx + 6).roundToInt(), (headY - 9 - ny).roundToInt(), NOTE_GLYPH, accent, 1f - ny / 6f)
        }
    }

    // --- CUSTOM ACCESSORIES ---
    when (accessory) {
        "sprout" -> {
            val sx = hx.roundToInt()
            val sy = (headY - 5).roundToInt()
            buf.vline(sx, sy - 2, sy, c(0xFF4ADE80))
            buf.hline(sx - 2, sx - 1, sy - 3, c(0xFF4ADE80))
            buf.hline(sx + 1, sx + 2, sy - 3, c(0xFF4ADE80))
        }
        "beanie" -> {
            buf.ellipse(hx, headY - 3.6f, 5.4f, 2.2f, c(0xFFEF4444))
            buf.hline((hx - 5).roundToInt(), (hx + 5).roundToInt(), (headY - 2.5f).roundToInt(), c(0xFF991B1B))
            buf.ellipse(hx, headY - 5.8f, 1.3f, 1.3f, WHITE)
        }
        "glasses" -> {
            buf.rect(exL - 1, ey - 2, 4, 4, outline)
            buf.rect(exL, ey - 1, 2, 2, eye)
            buf.set(exL, ey - 1, WHITE)
            buf.rect(exR - 1, ey - 2, 4, 4, outline)
            buf.rect(exR, ey - 1, 2, 2, eye)
            buf.set(exR, ey - 1, WHITE)
            buf.hline(exL + 3, exR - 2, ey - 1, outline)
        }
        "crown" -> {
            val cxI = hx.roundToInt()
            val cyI = (headY - 5).roundToInt()
            buf.hline(cxI - 3, cxI + 3, cyI, c(0xFFFBBF24))
            buf.hline(cxI - 3, cxI + 3, cyI - 1, c(0xFFFDE047))
            buf.set(cxI - 3, cyI - 2, c(0xFFFDE047))
            buf.set(cxI, cyI - 2, c(0xFFFDE047))
            buf.set(cxI + 3, cyI - 2, c(0xFFFDE047))
            buf.set(cxI, cyI - 1, c(0xFFEF4444))
        }
    }
}
