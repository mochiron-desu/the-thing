package com.thething.app.world

import com.thething.app.engine.PixelBuffer
import com.thething.app.engine.Rng
import com.thething.app.engine.RoomPalette
import kotlin.math.PI
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sin

data class GazeTarget(val x: Float, val y: Float, val salience: Float, val id: String)

private class DynamicActor(
    val kind: String, // bird | moth | plane | paper_plane
    var x: Float,
    var y: Float,
    var age: Float = 0f,
    var duration: Float = 10f,
    var aux: Int = 0,
)

/**
 * Deterministic ambient world actor manager (PRD WS-D).
 * Caps visible dynamic actors at 4, uses Poisson inter-arrival timers driven by [Rng],
 * and exposes optional gaze targets for the character.
 */
class ActorManager(seed: Long = 20261220L) {
    private var rng = Rng(seed)
    private val maxDynamicActors = 4
    private val active = ArrayList<DynamicActor>(maxDynamicActors)

    private var birdTimer = expSample(240f)
    private var mothTimer = expSample(360f)
    private var planeTimer = expSample(420f)
    private var lampFlickerTimer = expSample(480f)
    private var lampFlickerFrames = 0

    var lampFlicker: Boolean = false
        private set

    var gazeTarget: GazeTarget? = null
        private set

    val activeCount: Int
        get() = active.size

    fun reset(seed: Long) {
        rng = Rng(seed)
        active.clear()
        birdTimer = expSample(240f)
        mothTimer = expSample(360f)
        planeTimer = expSample(420f)
        lampFlickerTimer = expSample(480f)
        lampFlickerFrames = 0
        lampFlicker = false
        gazeTarget = null
    }

    fun spawn(kind: String, gapX0: Int, gapX1: Int) {
        if (active.size >= maxDynamicActors) return
        val k = kind.lowercase()
        when (k) {
            "bird" -> if (active.none { it.kind == "bird" }) {
                active.add(DynamicActor("bird", gapX1 + 2f, 52f, duration = 12f + rng.nextFloat() * 6f, aux = 2 + rng.nextInt(5)))
            }
            "moth" -> if (active.none { it.kind == "moth" }) {
                active.add(DynamicActor("moth", 48f, 38f, duration = 20f + rng.nextFloat() * 20f))
            }
            "plane" -> if (active.none { it.kind == "plane" }) {
                active.add(DynamicActor("plane", gapX0 - 3f, 13f + rng.nextFloat() * 14f, duration = 10f))
            }
            "paper_plane" -> if (active.none { it.kind == "paper_plane" }) {
                active.add(DynamicActor("paper_plane", 18f, 22f + rng.nextFloat() * 12f, duration = 6.5f))
            }
        }
    }

    fun update(
        dt: Float,
        isDay: Boolean,
        lampOn: Boolean,
        weather: String,
        gapX0: Int,
        gapX1: Int,
    ) {
        val safeDt = dt.coerceIn(0f, 0.25f)

        // Rare lamp flicker (3-frame dip)
        if (lampOn) {
            lampFlickerTimer -= safeDt
            if (lampFlickerTimer <= 0f) {
                lampFlickerFrames = 3
                lampFlickerTimer = expSample(480f)
            }
        }
        if (lampFlickerFrames > 0) {
            lampFlicker = true
            lampFlickerFrames--
        } else {
            lampFlicker = false
        }

        // Poisson spawning
        val heavyRain = weather == "rain" || weather == "storm"
        if (isDay && !heavyRain) {
            birdTimer -= safeDt
            if (birdTimer <= 0f) {
                spawn("bird", gapX0, gapX1)
                birdTimer = expSample(240f)
            }
        }
        if (!isDay && lampOn) {
            mothTimer -= safeDt
            if (mothTimer <= 0f) {
                spawn("moth", gapX0, gapX1)
                mothTimer = expSample(360f)
            }
            planeTimer -= safeDt
            if (planeTimer <= 0f) {
                spawn("plane", gapX0, gapX1)
                planeTimer = expSample(420f)
            }
        }

        // Update active actors and pick highest-salience gaze target
        var topGaze: GazeTarget? = null
        var idx = active.size - 1
        while (idx >= 0) {
            val a = active[idx]
            a.age += safeDt
            val p = (a.age / a.duration).coerceIn(0f, 1f)
            when (a.kind) {
                "bird" -> {
                    val perchX = gapX0 + (gapX1 - gapX0) * 0.55f
                    when {
                        p < 0.2f -> {
                            val k = p / 0.2f
                            a.x = gapX1 + 2f + (perchX - (gapX1 + 2f)) * k
                            a.y = 50f + (61f - 50f) * k - sin(k * PI).toFloat() * 4f
                        }
                        p < 0.82f -> {
                            val hopPhase = (a.age * 2.2f)
                            val hop = (hopPhase % 1f)
                            val step = (hopPhase.toInt() % a.aux) - (a.aux / 2)
                            a.x = (perchX + step * 1.5f).coerceIn((gapX0 + 2).toFloat(), (gapX1 - 4).toFloat())
                            a.y = 61f - if (hop < 0.35f) 1f else 0f
                        }
                        else -> {
                            val k = (p - 0.82f) / 0.18f
                            a.x = perchX + k * (gapX1 - perchX + 6f)
                            a.y = 61f - k * 14f
                        }
                    }
                    val g = GazeTarget(a.x, a.y, 0.7f, "bird")
                    if (topGaze == null || g.salience > topGaze.salience) topGaze = g
                }
                "moth" -> {
                    a.x = 48f + sin(a.age * 2.3f) * 9f
                    a.y = 38f + sin(a.age * 4.6f) * 3.5f
                    val g = GazeTarget(a.x, a.y, 0.4f, "moth")
                    if (topGaze == null || g.salience > topGaze.salience) topGaze = g
                }
                "plane" -> {
                    a.x = gapX0 - 3f + p * (gapX1 - gapX0 + 8f)
                }
                "paper_plane" -> {
                    a.x = 18f + p * 182f
                    a.y = 22f + sin(p * PI * 3.0).toFloat() * 5f + p * 18f
                    val g = GazeTarget(a.x, a.y, 0.65f, "paper_plane")
                    if (topGaze == null || g.salience > topGaze.salience) topGaze = g
                }
            }
            if (a.age >= a.duration) {
                active.removeAt(idx)
            }
            idx--
        }
        if (lampFlicker && topGaze == null) {
            topGaze = GazeTarget(48f, 38f, 0.5f, "lamp")
        }
        gazeTarget = topGaze
    }

    fun drawBehindWindow(f: PixelBuffer, t: Float, gapX0: Int, gapX1: Int) {
        for (i in active.indices) {
            val a = active[i]
            if (a.kind == "plane") {
                val px = a.x.roundToInt()
                val py = a.y.roundToInt()
                if (px in gapX0..gapX1) {
                    f.set(px, py, RoomPalette.metal[4])
                    val blink = ((t * 4f).toInt() % 2) == 0
                    if (blink) f.set(px - 1, py, RoomPalette.red[2])
                }
            } else if (a.kind == "bird") {
                drawBird(f, a.x.roundToInt(), a.y.roundToInt(), a.age, gapX0, gapX1)
            }
        }
    }

    fun drawForeground(f: PixelBuffer, t: Float, lampOn: Boolean) {
        for (i in active.indices) {
            val a = active[i]
            when (a.kind) {
                "moth" -> {
                    val mx = a.x.roundToInt()
                    val my = a.y.roundToInt()
                    val flap = ((t * 18f).toInt() % 2) == 0
                    f.set(mx, my, RoomPalette.lamp[3])
                    if (flap) {
                        f.set(mx - 1, my - 1, RoomPalette.lamp[2])
                        f.set(mx + 1, my - 1, RoomPalette.lamp[2])
                    } else {
                        f.set(mx - 1, my, RoomPalette.lamp[1])
                        f.set(mx + 1, my, RoomPalette.lamp[1])
                    }
                }
                "paper_plane" -> {
                    val px = a.x.roundToInt()
                    val py = a.y.roundToInt()
                    val body = RoomPalette.metal[4]
                    val shade = RoomPalette.metal[2]
                    f.hline(px - 2, px + 1, py, body)
                    f.set(px - 1, py - 1, body)
                    f.set(px, py + 1, shade)
                }
            }
        }
    }

    private fun drawBird(f: PixelBuffer, x: Int, y: Int, age: Float, gapX0: Int, gapX1: Int) {
        if (x < gapX0 - 2 || x > gapX1 + 2) return
        val body = RoomPalette.wall[4]
        val wing = RoomPalette.metal[1]
        val beak = RoomPalette.lamp[2]
        val flap = ((age * 10f).toInt() % 2) == 0
        // 5x4 songbird sprite
        if (x in gapX0..gapX1) {
            f.set(x, y, beak)
            f.set(x + 1, y, body)
            f.set(x + 2, y, body)
            f.set(x + 1, y + 1, if (flap) wing else body)
            f.set(x + 2, y + 1, body)
            f.set(x + 3, y + 1, wing)
            f.set(x + 1, y + 2, body)
            f.set(x + 2, y + 2, RoomPalette.metal[3])
            f.set(x + 1, y + 3, wing)
            f.set(x + 2, y + 3, wing)
        }
    }

    private fun expSample(meanSec: Float): Float {
        val u = rng.nextFloat().coerceIn(0.0001f, 0.9999f)
        return (-ln(1f - u) * meanSec).coerceIn(2f, meanSec * 4f)
    }
}
