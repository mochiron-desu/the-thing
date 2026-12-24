package com.thething.app.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * User-supplied character animation packs.
 *
 * Put one folder per character under:
 *   Android/data/com.thething.app/files/character_packs/<name>/
 * with PNG frames named `<animation>_<n>.png` counted from 0 (idle_0.png, thinking_0.png, ...).
 * Only `idle` is required; other states fall back along a fixed chain to `idle`.
 * An optional `pet.json` sets { "fps": 6, "anchor": "bottom", "anims": {"working":{"fps":8}},
 * "transitions": {"idle>listening":"headphones-on"} }.
 */
object CharacterPackLoader {
    const val MAX_ANIMS = 32
    const val MAX_FRAMES = 64
    const val MAX_FRAME_BYTES = 4 * 1024 * 1024L
    const val MAX_SIDE = 2048
    private val NAME_RE = Regex("^[a-z0-9][a-z0-9_-]{0,39}$")
    private val FRAME_RE = Regex("^([a-z0-9][a-z0-9_-]*)_(\\d+)\\.png$", RegexOption.IGNORE_CASE)

    fun validName(name: String): Boolean = NAME_RE.matches(name)

    fun listPacks(root: File): List<String> {
        val dirs = try {
            root.listFiles()?.filter { it.isDirectory } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        return dirs.map { it.name }.filter { validName(it) }.sorted()
    }

    /** Animation names that exist in the folder as `<anim>_0.png`, capped and sorted for determinism. */
    fun discoverAnimations(dir: File): Map<String, Int> {
        if (!dir.isDirectory) return emptyMap()
        val counts = LinkedHashMap<String, Int>()
        val names = try {
            dir.listFiles()?.map { it.name } ?: emptyList()
        } catch (_: Exception) {
            return emptyMap()
        }
        val buckets = LinkedHashMap<String, MutableSet<Int>>()
        for (file in names) {
            val m = FRAME_RE.matchEntire(file) ?: continue
            val anim = m.groupValues[1].lowercase()
            val idx = m.groupValues[2].toIntOrNull() ?: continue
            if (idx < 0 || idx >= MAX_FRAMES) continue
            buckets.getOrPut(anim) { sortedSetOf() }.add(idx)
        }
        for (anim in buckets.keys.sorted()) {
            val set = buckets[anim] ?: continue
            var n = 0
            while (n < MAX_FRAMES && set.contains(n)) n++
            if (n > 0 && counts.size < MAX_ANIMS) counts[anim] = n
        }
        return counts
    }

    fun load(root: File, name: String): CharacterPack? {
        if (!validName(name)) return null
        val dir = File(root, name)
        if (!dir.isDirectory) return null
        val discovered = discoverAnimations(dir)
        if (discovered.isEmpty()) return null

        val options = parsePetJson(dir)
        val defaultFps = options.fps
        val anims = LinkedHashMap<String, List<Bitmap>>()
        val fps = HashMap<String, Float>()
        for ((anim, count) in discovered) {
            val frames = ArrayList<Bitmap>(count)
            for (i in 0 until count) {
                val frame = loadFrame(File(dir, "${anim}_$i.png")) ?: break
                frames.add(frame)
            }
            if (frames.isEmpty()) continue
            anims[anim] = frames
            fps[anim] = options.anims[anim] ?: defaultFps
        }
        if (anims.isEmpty()) return null
        val transitions = options.transitions.filterKeys { it.length <= 90 }.filterValues { anims.containsKey(it) }
        return CharacterPack(name, anims, fps, options.anchor, transitions)
    }

    private fun loadFrame(file: File): Bitmap? {
        try {
            if (!file.isFile || file.length() > MAX_FRAME_BYTES) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            if (bounds.outWidth > MAX_SIDE || bounds.outHeight > MAX_SIDE) return null
            return BitmapFactory.decodeFile(file.absolutePath)
        } catch (_: Exception) {
            return null
        }
    }

    data class PetOptions(
        val fps: Float = 6f,
        val anchor: String = "bottom",
        val anims: Map<String, Float> = emptyMap(),
        val transitions: Map<String, String> = emptyMap(),
    )

    fun parsePetJson(dir: File): PetOptions {
        val file = File(dir, "pet.json")
        if (!file.isFile || file.length() > 64 * 1024) return PetOptions()
        return try {
            parsePetJson(file.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            PetOptions()
        }
    }

    /** Parses pet.json text without touching Android classes, so unit tests can check it. */
    fun parsePetJson(text: String): PetOptions {
        return try {
            val root = kotlinx.serialization.json.Json.parseToJsonElement(text).jsonObject
            val fps = (root["fps"]?.jsonPrimitive?.doubleOrNull?.takeIf { it.isFinite() && it > 0.0 } ?: 6.0)
                .coerceIn(1.0, 30.0).toFloat()
            val anchor = if (root["anchor"]?.jsonPrimitive?.contentOrNull == "center") "center" else "bottom"
            val anims = HashMap<String, Float>()
            root["anims"]?.jsonObject?.forEach { (key, value) ->
                val v = value.jsonObject["fps"]?.jsonPrimitive?.doubleOrNull ?: -1.0
                if (v.isFinite() && v > 0.0) anims[key.lowercase()] = v.coerceIn(1.0, 30.0).toFloat()
            }
            val transitions = HashMap<String, String>()
            root["transitions"]?.jsonObject?.forEach { (key, value) ->
                val target = value.jsonPrimitive.contentOrNull?.lowercase().orEmpty()
                if (target.isNotEmpty()) transitions[key.lowercase()] = target
            }
            PetOptions(fps, anchor, anims, transitions)
        } catch (_: Exception) {
            PetOptions()
        }
    }
}

class CharacterPack(
    val name: String,
    val anims: Map<String, List<Bitmap>>,
    val fps: Map<String, Float>,
    val anchor: String = "bottom",
    val transitions: Map<String, String> = emptyMap(),
) {
    val animationNames: Set<String> get() = anims.keys
}

/**
 * Map the live scene to a pack animation name.
 * `available` is the set of animation names that exist in the pack (always has `idle`).
 */
fun resolveCharacterAnimation(
    available: Set<String>,
    activeState: String,
    agentPhase: String,
    reactionType: String? = null,
    idleVariantSeed: Int = 0,
): String {
    fun first(vararg names: String): String? = names.firstOrNull { it in available }

    val fromReaction: String? = when {
        reactionType == null -> null
        reactionType in setOf("build.succeeded", "test.passed", "power.full", "agent.completed") ->
            first("celebrate", "happy")
        reactionType in setOf("build.failed", "test.failed", "agent.failed", "wifi.disconnected", "adb.unauthorized", "node.offline") ->
            first("sad", "surprised")
        reactionType in setOf("fs.download_complete", "fs.new_music", "fs.new_image", "fs.file_created") ->
            first("happy", "love", "idle")
        else -> null
    }
    val phase = agentPhase.lowercase()
    val state = activeState.lowercase()
    if (fromReaction != null && state != "sleeping") return fromReaction
    val picked: String? = when (state) {
        "sleeping" -> first("sleeping", "idle")
        "approval_needed" -> first("alert", "surprised", "waiting", "thinking", "idle")
        "on_call" -> first("listening", "music", "thinking", "idle")
        "overheated" -> first("hot", "surprised", "sad", "idle")
        "water_reminder" -> first("alert", "surprised", "idle")
        "teams_notif" -> first("alert", "surprised", "idle")
        "media" -> first("music", "listening", "idle")
        "working" -> when (phase) {
            "waiting" -> first("alert", "surprised", "thinking", "working", "idle")
            "thinking" -> first("thinking", "working", "idle")
            "reading" -> first("reading", "thinking", "idle")
            "editing" -> first("working", "coding", "editing", "thinking", "idle")
            "running" -> first("working", "testing", "coding", "thinking", "idle")
            else -> first("working", "thinking", "idle")
        }
        else -> null
    }
    if (picked != null) return picked
    if (fromReaction != null) return fromReaction
    val idleVariants = available.filter { it.startsWith("idle-") }.sorted()
    if (idleVariants.isNotEmpty()) return idleVariants[Math.floorMod(idleVariantSeed, idleVariants.size)]
    return "idle"
}

/** Picks frames and plays optional one-shot transition animations. */
class CharacterPackPlayer(val pack: CharacterPack) {
    private var current: String = "idle"
    private var transition: String? = null
    private var transitionStart = 0f
    private var transitionDuration = 0f
    private var activeName: String = "idle"
    private var activeStart = 0f
    private var variantSeed = 0

    private fun transitionFor(from: String, to: String): String? {
        return pack.transitions["$from>$to"]
            ?: pack.transitions["$from>*"]
            ?: pack.transitions["*>$to"]
    }

    fun animationFor(activeState: String, agentPhase: String, reactionType: String?): String {
        return resolveCharacterAnimation(pack.animationNames, activeState, agentPhase, reactionType, variantSeed)
    }

    fun select(requested: String, t: Float): String {
        if (!pack.anims.containsKey(requested)) return "idle"
        if (requested != current) {
            val tr = transitionFor(current, requested)
            current = requested
            if (tr != null && pack.anims.containsKey(tr)) {
                transition = tr
                transitionStart = t
                val frames = pack.anims[tr] ?: emptyList()
                val fps = pack.fps[tr] ?: 6f
                transitionDuration = (frames.size / fps).coerceAtLeast(0.1f)
            } else {
                transition = null
            }
        }
        val active = if (transition != null && (t - transitionStart) < transitionDuration) transition!! else current
        if (active != activeName) {
            activeName = active
            activeStart = t
            if (active == "idle") variantSeed += 1
        }
        return active
    }

    fun frameFor(active: String, t: Float): Bitmap? {
        val frames = pack.anims[active] ?: pack.anims["idle"] ?: return null
        if (frames.isEmpty()) return null
        val fps = pack.fps[active] ?: pack.fps["idle"] ?: 6f
        val elapsed = (t - activeStart).coerceAtLeast(0f)
        val idx = Math.floorMod((elapsed * fps).toInt(), frames.size)
        return frames[idx]
    }
}

/** Draw one pack frame into the pixel buffer, nearest-neighbour, anchored at the rig position. */
fun drawCharacterPack(
    buf: PixelBuffer,
    rig: CharacterRig,
    player: CharacterPackPlayer,
    requestedAnim: String,
    t: Float,
) {
    // Contact shadow, matching the built-in character.
    buf.blendRect((rig.x - 6.5f).roundToInt(), rig.y.roundToInt(), 13, 1, BLACK, 0.46f)
    val active = player.select(requestedAnim, t)
    val frame = player.frameFor(active, t) ?: return
    val sw = frame.width
    val sh = frame.height
    if (sw <= 0 || sh <= 0) return
    val maxW = 38f
    val maxH = 32f
    // Keep pixel art crisp: prefer a whole-number scale up, else fit.
    val fit = min(maxW / sw.toFloat(), maxH / sh.toFloat())
    val scale = if (fit >= 1f) kotlin.math.floor(fit).coerceAtLeast(1f) else fit
    val dw = (sw * scale).roundToInt().coerceAtLeast(1)
    val dh = (sh * scale).roundToInt().coerceAtLeast(1)
    val x0 = (rig.x - dw / 2f).roundToInt()
    val y0 = if (player.pack.anchor == "center") {
        (rig.y - dh / 2f).roundToInt()
    } else {
        (rig.y - dh + 1f).roundToInt()
    }
    val pixels = IntArray(sw * sh)
    frame.getPixels(pixels, 0, sw, 0, 0, sw, sh)
    for (dy in 0 until dh) {
        val sy = ((dy + 0.5f) * sh / dh).toInt().coerceIn(0, sh - 1)
        for (dx in 0 until dw) {
            val sx = ((dx + 0.5f) * sw / dw).toInt().coerceIn(0, sw - 1)
            val col = pixels[sy * sw + sx]
            val a = (col ushr 24) and 255
            if (a == 0) continue
            if (a >= 250) buf.set(x0 + dx, y0 + dy, col)
            else buf.blend(x0 + dx, y0 + dy, col, a / 255f)
        }
    }
}
