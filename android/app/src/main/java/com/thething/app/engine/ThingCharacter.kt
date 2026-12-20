package com.thething.app.engine

import androidx.compose.ui.graphics.toArgb
import com.thething.app.ui.CharacterPalette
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
    GUITAR,
    CHAI,
    STRETCH,
    WINDOW,
    SLEEP,
    HOT,
    HAPPY,
    NOTIF,
    WATER,
}

class CharacterRig {
    var x = 143f
    var y = 89f
    var facing = 1 // 1 = right, -1 = left
    var pose = Pose.IDLE
    var walkPhase = 0f
    var blinkTimer = 0f
    var isBlinking = false
    var pendingSecondBlink = false
    var lookOffset = 0 // legacy fallback (-1, 0, 1)
    var gazeX = 0f     // smooth horizontal gaze (-1.6..1.6)
    var gazeY = 0f     // smooth vertical gaze (-1.1..1.1)
    var headTilt = 0f  // subtle curious lean (-1..1)
    var squash = 0f    // negative = crouch/squash, positive = pop/stretch
    var sitAmount = 0f // 0..1 seated posture interpolation
    var sleepCurl = 0f // 0..1 sleeping curl interpolation
    var moodTone = 0   // 1 = delighted, 0 = neutral, -1 = worried/failed
    var headphonesOn = false
}

private val SPARKLE_GLYPH = arrayOf(
    "..#..",
    "..#..",
    "#####",
    "..#..",
    "..#..",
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

private val DROP_GLYPH = arrayOf(
    ".#.",
    ".#.",
    "###",
    "###",
    ".#.",
)

/**
 * Draws the rigged pixel character (~18% larger for crisp visual prominence)
 * directly onto the integer PixelBuffer grid with nearest-neighbor sharpness,
 * 2D directional gaze, squash/stretch anticipation, seated/sleep transitions, and props.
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

    // Contact shadow on surface (~18% wider)
    buf.blendRect((cx - 6.5f).roundToInt(), groundY.roundToInt(), 13, 1, BLACK, 0.46f)

    if (rig.pose == Pose.SLEEP && rig.sleepCurl > 0.86f) {
        // Curled-up sleeping blob on the beanbag/floor (~18% scaled)
        val breathe = sin(t * 2.0f) * 0.5f
        val sy = groundY - 4.2f + breathe * 0.4f
        buf.ellipse(cx, sy, 7.4f, 4.5f, outline)
        buf.ellipse(cx, sy, 6.3f, 3.5f, body)
        buf.ellipse(cx, sy + 1.4f, 5.2f, 1.5f, shade, onlyOpaque = true)
        buf.ellipse(cx - 1.8f, sy - 1.2f, 3.0f, 1.3f, hi, onlyOpaque = true)
        // Little ears
        buf.tri(cx - 4.8f, sy - 2.4f, cx - 6.5f, sy - 6.0f, cx - 2.3f, sy - 3.6f, outline)
        buf.tri(cx - 4.5f, sy - 2.6f, cx - 5.7f, sy - 5.1f, cx - 2.9f, sy - 3.5f, body)
        buf.tri(cx + 2.3f, sy - 3.0f, cx + 5.4f, sy - 6.0f, cx + 5.4f, sy - 2.4f, outline)
        buf.tri(cx + 2.9f, sy - 3.0f, cx + 4.8f, sy - 5.1f, cx + 4.8f, sy - 2.6f, body)
        // Closed happy eyes & blush
        buf.hline((cx - 3.5f).roundToInt(), (cx - 1.2f).roundToInt(), sy.roundToInt(), eye)
        buf.hline((cx + 1.2f).roundToInt(), (cx + 3.5f).roundToInt(), sy.roundToInt(), eye)
        buf.set((cx - 4.8f).roundToInt(), (sy + 1.2f).roundToInt(), blush)
        buf.set((cx + 4.8f).roundToInt(), (sy + 1.2f).roundToInt(), blush)
        // Floating Zzz
        val zOff = (t * 2.4f) % 6.5f
        val zAlpha = 1f - zOff / 6.5f
        buf.glyph((cx + 7f).roundToInt(), (sy - 6f - zOff).roundToInt(), Z_GLYPH, accent, zAlpha)
        return
    }

    // Smooth inhale -> hold -> relax cycle for Pose.STRETCH
    val stretchAmt = if (rig.pose == Pose.STRETCH) {
        (sin(t * 1.8f) * 0.7f + 0.55f).coerceIn(0f, 1f)
    } else {
        0f
    }

    // Procedural vertical bob
    val bob = when (rig.pose) {
        Pose.WALK -> -abs(sin(rig.walkPhase)) * 1.6f
        Pose.HOP -> -1.6f
        Pose.WORK -> sin(t * 14f) * 0.4f
        Pose.MUSIC -> -abs(sin(t * 5.2f)) * 1.5f
        Pose.GUITAR -> -abs(sin(t * 6.8f)) * 1.6f
        Pose.APPROVAL -> -abs(sin(t * 7.5f)) * 2.2f
        Pose.WATER -> -abs(sin(t * 6.2f)) * 1.8f
        Pose.HAPPY -> -abs(sin(t * 9f)) * 2.7f
        Pose.STRETCH -> -stretchAmt * 0.8f
        else -> sin(t * 2.5f) * 0.5f
    }

    // Volume-preserving squash & stretch (hop crouch/launch, reaction pop, stretch pose)
    val totalStretchY = stretchAmt * 1.9f + rig.squash * 1.5f - rig.sleepCurl * 1.4f
    val totalStretchX = -stretchAmt * 0.65f - rig.squash * 1.1f + rig.sleepCurl * 1.0f
    val postureDrop = rig.sitAmount * 1.6f + rig.sleepCurl * 3.4f

    val bodyY = groundY - 6.5f + bob + postureDrop - totalStretchY * 0.45f
    val headY = bodyY - 6.8f - totalStretchY * 0.55f + rig.sleepCurl * 1.1f

    // --- LEGS ---
    val stride = if (rig.pose == Pose.WALK) sin(rig.walkPhase) * 2.8f else 0f
    val liftL = if (rig.pose == Pose.WALK) maxOf(0f, cos(rig.walkPhase)) * 1.4f else 0f
    val liftR = if (rig.pose == Pose.WALK) maxOf(0f, -cos(rig.walkPhase)) * 1.4f else 0f

    val legSpread = 2.7f + rig.sitAmount * 0.4f
    val lx = (cx - legSpread + stride).roundToInt()
    val rx = (cx + legSpread - stride).roundToInt()
    val ly = (groundY - 1f - liftL).roundToInt()
    val ry = (groundY - 1f - liftR).roundToInt()
    val legH = if (rig.sitAmount > 0.55f || rig.sleepCurl > 0.45f) 2 else 3

    buf.rect(lx - 1, ly - legH + 1, 3, legH, outline)
    buf.rect(lx - 1, ly - legH + 1, 2, (legH - 1).coerceAtLeast(1), shade)
    buf.rect(rx - 1, ry - legH + 1, 3, legH, outline)
    buf.rect(rx - 1, ry - legH + 1, 2, (legH - 1).coerceAtLeast(1), shade)

    // --- TAIL ---
    val wagFreq = if (rig.pose == Pose.HAPPY || rig.pose == Pose.MUSIC || rig.pose == Pose.GUITAR || rig.moodTone > 0) 10f else 3f
    val tailWag = sin(t * wagFreq) * 1.7f
    val tx = cx - f * 6.2f
    val ty = bodyY + 1.2f + tailWag * 0.55f
    buf.line(cx.roundToInt(), (bodyY + 1.2f).roundToInt(), tx.roundToInt(), (ty - 2.3f).roundToInt(), outline)
    buf.rect(tx.roundToInt(), (ty - 2.3f).roundToInt(), 2, 2, outline)
    buf.set(tx.roundToInt(), (ty - 2.3f).roundToInt(), body)

    // --- TORSO ---
    val rxBody = (5.9f + totalStretchX).coerceAtLeast(4.2f)
    val ryBody = (5.0f + totalStretchY * 0.45f - rig.sitAmount * 0.35f).coerceAtLeast(3.4f)
    buf.ellipse(cx, bodyY, rxBody + 1.0f, ryBody + 1.0f, outline)
    buf.ellipse(cx, bodyY, rxBody, ryBody, body)
    buf.ellipse(cx, bodyY + 1.8f, rxBody - 0.9f, ryBody * 0.5f, shade, onlyOpaque = true)

    // --- ARMS & HELD PROPS ---
    val armSwing = if (rig.pose == Pose.WALK) -stride * 0.9f else 0f
    when (rig.pose) {
        Pose.WORK -> {
            val typL = if ((t * 12f).toInt() % 2 == 0) 0 else -1
            val typR = if ((t * 12f).toInt() % 2 == 1) 0 else -1
            buf.rect((cx - 7.0f).roundToInt(), (bodyY - 1.2f + typL).roundToInt(), 2, 4, outline)
            buf.vline((cx - 6.0f).roundToInt(), (bodyY - 1.2f + typL).roundToInt(), (bodyY + 0.8f + typL).roundToInt(), body)
            buf.rect((cx + 5.0f).roundToInt(), (bodyY - 1.2f + typR).roundToInt(), 2, 4, outline)
            buf.vline((cx + 5.0f).roundToInt(), (bodyY - 1.2f + typR).roundToInt(), (bodyY + 0.8f + typR).roundToInt(), body)
        }
        Pose.STRETCH -> {
            val reach = stretchAmt
            val wiggle = if (reach > 0.7f) sin(t * 12f) * 0.5f else 0f
            val shY = (bodyY - 1.4f).roundToInt()
            val handX = (7.8f + reach * 1.9f + wiggle).roundToInt()
            val handY = (bodyY - 1.8f - reach * 10.0f).roundToInt()

            val lx0 = (cx - 5.6f).roundToInt()
            val lx1 = (cx - handX).roundToInt()
            buf.line(lx0, shY, lx1, handY, outline)
            buf.line(lx0, shY - 1, lx1, handY - 1, outline)
            buf.line(lx0, shY, lx1, handY - 1, body)
            buf.rect(lx1 - 1, handY - 1, 2, 2, outline)
            buf.set(lx1, handY - 1, body)

            val rx0 = (cx + 5.6f).roundToInt()
            val rx1 = (cx + handX).roundToInt()
            buf.line(rx0, shY, rx1, handY, outline)
            buf.line(rx0, shY - 1, rx1, handY - 1, outline)
            buf.line(rx0, shY, rx1, handY - 1, body)
            buf.rect(rx1, handY - 1, 2, 2, outline)
            buf.set(rx1, handY - 1, body)
        }
        Pose.APPROVAL -> {
            val wave = sin(t * 10f) * 1.7f
            buf.line((cx + 5f).roundToInt(), (bodyY - 1f).roundToInt(), (cx + 8.5f).roundToInt(), (headY - 2f + wave).roundToInt(), outline)
            val fy = (headY - 7f + wave).roundToInt()
            val fx = (cx + 9.5f).roundToInt()
            buf.vline(fx, fy, fy + 3, c(0xFFF59E0B))
            buf.set(fx, fy + 5, c(0xFFF59E0B))
            buf.rect((cx - 7f).roundToInt(), (bodyY - 1f).roundToInt(), 2, 4, outline)
            buf.set((cx - 6f).roundToInt(), bodyY.roundToInt(), body)
        }
        Pose.CHAI -> {
            val mx = (cx + f * 6f).roundToInt()
            val my = (bodyY - 1.5f).roundToInt()
            buf.rect(mx, my, 3, 4, WHITE)
            buf.hline(mx, mx + 2, my, c(0xFF9C6B3E))
            val sy = (t * 3f) % 4.5f
            buf.blend(mx + 1, (my - 2 - sy).roundToInt(), WHITE, 1f - sy / 4.5f)
            buf.rect((cx - f * 7f).roundToInt(), bodyY.roundToInt(), 2, 3, outline)
        }
        Pose.WATER -> {
            val lift = (sin(t * 6.2f) * 1.3f).roundToInt()
            val gx = (cx + 6f).roundToInt()
            val gy = (bodyY - 3.5f + lift).roundToInt()
            buf.line((cx + 5f).roundToInt(), (bodyY - 1f).roundToInt(), gx, gy + 2, outline)
            buf.rect(gx, gy, 3, 5, c(0xFFE0F2FE))
            buf.rect(gx, gy + 1, 3, 4, c(0xFF38BDF8))
            buf.hline(gx, gx + 2, gy + 1, c(0xFF7DD3FC))
            val dy = (t * 3.8f) % 6.5f
            buf.glyph((cx + 6f).roundToInt(), (headY - 10f - dy).roundToInt(), DROP_GLYPH, c(0xFF38BDF8), 1f - dy / 6.5f)
            buf.rect((cx - 7f).roundToInt(), (bodyY - 1f).roundToInt(), 2, 4, outline)
        }
        Pose.GUITAR -> {
            // Mini sunburst acoustic guitar held across torso + strumming hand!
            val gx = cx.roundToInt()
            val gy = bodyY.roundToInt()
            buf.ellipse(gx - f * 1.5f, gy + 0.5f, 3.6f, 2.6f, c(0xFF4A0B12))
            buf.ellipse(gx - f * 1.5f, gy + 0.5f, 2.8f, 1.9f, c(0xFFD2443C))
            buf.set(gx - f, gy + 1, c(0xFF140A08)) // soundhole
            // Guitar neck
            buf.line(gx + f * 1, gy, gx + f * 7, gy - 3, c(0xFF2B1A12))
            buf.set(gx + f * 7, gy - 3, c(0xFFD8D8D8))
            // Fret hand & strumming hand
            buf.rect(gx + f * 5, gy - 3, 2, 2, outline)
            val strum = if ((t * 11f).toInt() % 2 == 0) -1 else 1
            buf.rect(gx - f * 2, gy - 1 + strum, 2, 2, outline)
            buf.set(gx - f * 2, gy - 1 + strum, body)
            val ny = (t * 4.2f) % 6.5f
            val sx = (cx + 7f).roundToInt()
            val sy = (headY - 10f - ny).roundToInt()
            val alpha = 1f - ny / 6.5f
            buf.glyph(sx, sy, SPARKLE_GLYPH, c(0xFFFDE047), alpha)
            buf.blend(sx + 2, sy + 2, WHITE, alpha)
            if ((t * 6f).toInt() % 2 == 0) {
                buf.blend(sx - 2, sy - 1, c(0xFFFFF6E0), alpha * 0.9f)
            }
        }
        else -> {
            buf.rect((cx - 6.6f + armSwing).roundToInt(), (bodyY - 1.2f).roundToInt(), 2, 4, outline)
            buf.vline((cx - 5.6f + armSwing).roundToInt(), (bodyY - 0.5f).roundToInt(), (bodyY + 1.0f).roundToInt(), body)
            buf.rect((cx + 4.8f - armSwing).roundToInt(), (bodyY - 1.2f).roundToInt(), 2, 4, outline)
            buf.vline((cx + 4.8f - armSwing).roundToInt(), (bodyY - 0.5f).roundToInt(), (bodyY + 1.0f).roundToInt(), body)
        }
    }

    // --- HEAD & EARS (~18% larger, crisp pixel contours) ---
    val hx = cx + f * 0.5f + rig.headTilt * 0.7f
    // Left & right ears
    buf.tri(hx - 6.5f, headY - 2.3f, hx - 7.4f, headY - 8.8f, hx - 1.8f, headY - 4.7f, outline)
    buf.tri(hx - 5.9f, headY - 2.9f, hx - 6.6f, headY - 7.3f, hx - 2.6f, headY - 4.5f, body)
    buf.tri(hx + 1.8f, headY - 4.7f, hx + 7.4f, headY - 8.8f, hx + 6.5f, headY - 2.3f, outline)
    buf.tri(hx + 2.6f, headY - 4.5f, hx + 6.6f, headY - 7.3f, hx + 5.9f, headY - 2.9f, body)

    // Head ellipse + subtle lower shading + forehead highlight
    buf.ellipse(hx, headY, 7.5f, 6.1f, outline)
    buf.ellipse(hx, headY, 6.5f, 5.1f, body)
    buf.ellipse(hx, headY + 2.8f, 5.0f, 1.6f, shade, onlyOpaque = true)
    buf.ellipse(hx - 1.5f, headY - 2.8f, 3.3f, 1.3f, hi, onlyOpaque = true)

    // --- FACE & CONTEXTUAL 2D GAZE ---
    val gxOff = rig.gazeX.coerceIn(-1.6f, 1.6f)
    val gyOff = rig.gazeY.coerceIn(-1.1f, 1.1f)
    val exL = (hx - 3.2f + gxOff).roundToInt()
    val exR = (hx + 1.4f + gxOff).roundToInt()
    val ey = (headY + 0.2f + gyOff).roundToInt()

    when {
        rig.pose == Pose.HAPPY || rig.moodTone > 0 -> {
            // Delighted ^ ^ eyes
            buf.set(exL, ey, eye); buf.set(exL + 1, ey - 1, eye); buf.set(exL + 2, ey, eye)
            buf.set(exR, ey, eye); buf.set(exR + 1, ey - 1, eye); buf.set(exR + 2, ey, eye)
            if (rig.pose == Pose.HAPPY) {
                val hy = (t * 4f) % 5.5f
                buf.glyph((hx - 2f).roundToInt(), (headY - 13f - hy).roundToInt(), HEART_GLYPH, c(0xFFFF4D6D), 1f - hy / 5.5f)
            }
        }
        rig.pose == Pose.STRETCH && stretchAmt > 0.35f -> {
            buf.set(exL, ey, eye); buf.set(exL + 1, ey - 1, eye); buf.set(exL + 2, ey, eye)
            buf.set(exR, ey, eye); buf.set(exR + 1, ey - 1, eye); buf.set(exR + 2, ey, eye)
        }
        rig.sleepCurl > 0.22f -> {
            // Drowsy half-lidded eyes during sleep/wake transition
            buf.hline(exL, exL + 2, ey, eye)
            buf.hline(exR, exR + 2, ey, eye)
            buf.set(exL + 1, ey + 1, eye)
            buf.set(exR + 1, ey + 1, eye)
        }
        rig.isBlinking -> {
            buf.hline(exL, exL + 2, ey, eye)
            buf.hline(exR, exR + 2, ey, eye)
        }
        rig.pose == Pose.HOT -> {
            buf.rect(exL, ey - 1, 2, 3, c(0xFFEF4444))
            buf.rect(exR, ey - 1, 2, 3, c(0xFFEF4444))
            val swY = (t * 5f) % 4.5f
            buf.set((hx + 7f).roundToInt(), (headY - 2f + swY).roundToInt(), c(0xFF38BDF8))
        }
        rig.moodTone < 0 -> {
            // Worried / failed reaction: angled brows + wide eyes + tiny sweat drop
            buf.rect(exL, ey - 1, 2, 2, eye)
            buf.rect(exR, ey - 1, 2, 2, eye)
            buf.set(exL, ey - 2, outline); buf.set(exL + 1, ey - 1, WHITE)
            buf.set(exR + 1, ey - 2, outline); buf.set(exR, ey - 1, WHITE)
            val swY = (t * 4f) % 4f
            buf.set((hx + 6.5f).roundToInt(), (headY - 2f + swY).roundToInt(), c(0xFF38BDF8))
        }
        else -> {
            // Crisp 2x3 pixel eyes with gaze-aligned white catchlight!
            buf.rect(exL, ey - 1, 2, 3, eye)
            buf.rect(exR, ey - 1, 2, 3, eye)
            val spX = if (gxOff > 0.35f) 1 else 0
            val spY = if (gyOff > 0.45f) 0 else -1
            buf.set(exL + spX, ey + spY, WHITE)
            buf.set(exR + spX, ey + spY, WHITE)
        }
    }

    // Cheek blush & expressive tiny mouth
    buf.rect((hx - 4.8f).roundToInt(), (headY + 2.1f).roundToInt(), 2, 1, blush)
    buf.rect((hx + 3.4f).roundToInt(), (headY + 2.1f).roundToInt(), 2, 1, blush)
    val mx = (hx + gxOff * 0.35f).roundToInt()
    val my = (headY + 2.4f).roundToInt()
    when {
        rig.pose == Pose.HAPPY || rig.moodTone > 0 || rig.pose == Pose.GUITAR -> {
            buf.hline(mx - 1, mx + 1, my, outline)
            buf.set(mx, my + 1, c(0xFFFF7AA2))
        }
        rig.moodTone < 0 -> {
            buf.set(mx - 1, my + 1, outline); buf.set(mx, my, outline); buf.set(mx + 1, my + 1, outline)
        }
        else -> {
            buf.hline(mx, mx + 1, my, outline)
        }
    }

    // --- STATE HEADGEAR (Headphones / Headset) ---
    if (rig.headphonesOn || rig.pose == Pose.MUSIC || rig.pose == Pose.CALL) {
        for (dx in -6..6) {
            val ay = (headY - 5.6f + (dx * dx) * 0.07f).roundToInt()
            buf.set((hx + dx).roundToInt(), ay, accent)
        }
        buf.rect((hx - 7.8f).roundToInt(), (headY - 1.8f).roundToInt(), 2, 5, accent)
        buf.rect((hx + 6.0f).roundToInt(), (headY - 1.8f).roundToInt(), 2, 5, accent)

        if (rig.pose == Pose.CALL) {
            buf.line((hx + 6f).roundToInt(), (headY + 2.2f).roundToInt(), (hx + 1.2f).roundToInt(), (headY + 3.4f).roundToInt(), c(0xFF94A3B8))
            if ((t % 1.0f) < 0.6f) {
                buf.rect((hx - 9.5f).roundToInt(), (headY - 9.2f).roundToInt(), 2, 2, c(0xFFEF4444))
            }
        } else if (rig.pose != Pose.GUITAR) {
            val ny = (t * 3.5f) % 6.5f
            val sx = (hx + 7f).roundToInt()
            val sy = (headY - 10f - ny).roundToInt()
            val alpha = 1f - ny / 6.5f
            buf.glyph(sx, sy, SPARKLE_GLYPH, c(0xFFFDE047), alpha)
            buf.blend(sx + 2, sy + 2, WHITE, alpha)
            if ((t * 6f).toInt() % 2 == 0) {
                buf.blend(sx - 2, sy - 1, c(0xFFFFF6E0), alpha * 0.9f)
            }
        }
    }

    // --- CUSTOM ACCESSORIES (~18% scaled) ---
    when (accessory) {
        "sprout" -> {
            val sx = hx.roundToInt()
            val sy = (headY - 5.8f).roundToInt()
            buf.vline(sx, sy - 3, sy, c(0xFF4ADE80))
            buf.hline(sx - 2, sx - 1, sy - 4, c(0xFF4ADE80))
            buf.hline(sx + 1, sx + 2, sy - 4, c(0xFF4ADE80))
        }
        "beanie" -> {
            buf.ellipse(hx, headY - 4.3f, 6.3f, 2.5f, c(0xFFEF4444))
            buf.hline((hx - 6f).roundToInt(), (hx + 6f).roundToInt(), (headY - 3.0f).roundToInt(), c(0xFF991B1B))
            buf.ellipse(hx, headY - 6.8f, 1.5f, 1.5f, WHITE)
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
            val cyI = (headY - 5.8f).roundToInt()
            buf.hline(cxI - 4, cxI + 4, cyI, c(0xFFFBBF24))
            buf.hline(cxI - 4, cxI + 4, cyI - 1, c(0xFFFDE047))
            buf.set(cxI - 4, cyI - 2, c(0xFFFDE047))
            buf.set(cxI, cyI - 3, c(0xFFFDE047))
            buf.set(cxI + 4, cyI - 2, c(0xFFFDE047))
            buf.set(cxI, cyI - 1, c(0xFFEF4444))
        }
    }
}
