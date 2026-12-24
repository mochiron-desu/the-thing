package com.thething.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * Lightweight zero-dependency 8-bit chiptune sound synthesizer.
 * Uses square/triangle/pulse waves and short noise bursts with fade envelopes.
 */
object RetroSfx {
    private const val SAMPLE_RATE = 22050
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private enum class Wave { SQUARE, PULSE25, TRIANGLE, NOISE }

    private data class Note(
        val freqStart: Float,
        val freqEnd: Float = freqStart,
        val durationMs: Int,
        val wave: Wave = Wave.SQUARE,
        val gain: Float = 0.22f,
    )

    fun playApproval() = play(
        Note(880f, 880f, 80, Wave.SQUARE, 0.24f),
        Note(0f, 0f, 35),
        Note(1174.66f, 1174.66f, 110, Wave.SQUARE, 0.26f),
    )

    fun playWaterReminder() = play(
        Note(523.25f, 783.99f, 65, Wave.TRIANGLE, 0.26f),
        Note(0f, 0f, 30),
        Note(659.25f, 987.77f, 65, Wave.TRIANGLE, 0.26f),
        Note(0f, 0f, 30),
        Note(783.99f, 1318.51f, 95, Wave.PULSE25, 0.22f),
    )

    fun playWaterGulp() = play(
        Note(392f, 523.25f, 55, Wave.TRIANGLE, 0.24f),
        Note(0f, 0f, 20),
        Note(493.88f, 659.25f, 55, Wave.TRIANGLE, 0.24f),
        Note(1046.50f, 1318.51f, 90, Wave.PULSE25, 0.20f),
    )

    fun playNotification() = play(
        Note(659.25f, 659.25f, 65, Wave.PULSE25, 0.20f),
        Note(0f, 0f, 25),
        Note(987.77f, 987.77f, 95, Wave.PULSE25, 0.22f),
    )

    fun playConfetti() = play(
        Note(523.25f, 523.25f, 50, Wave.SQUARE, 0.21f),
        Note(659.25f, 659.25f, 50, Wave.SQUARE, 0.21f),
        Note(783.99f, 783.99f, 55, Wave.SQUARE, 0.22f),
        Note(1046.50f, 1046.50f, 95, Wave.PULSE25, 0.24f),
        Note(0f, 0f, 22),
        Note(783.99f, 783.99f, 55, Wave.SQUARE, 0.22f),
        Note(1046.50f, 1318.51f, 80, Wave.PULSE25, 0.24f),
        Note(1567.98f, 1567.98f, 210, Wave.SQUARE, 0.25f),
    )

    fun playPropTap() = play(
        Note(880f, 1174.66f, 42, Wave.PULSE25, 0.15f),
    )

    fun playLampToggle(turnedOn: Boolean) = if (turnedOn) {
        play(
            Note(320f, 320f, 16, Wave.NOISE, 0.13f),
            Note(587.33f, 880f, 48, Wave.TRIANGLE, 0.18f),
        )
    } else {
        play(
            Note(300f, 300f, 16, Wave.NOISE, 0.13f),
            Note(783.99f, 493.88f, 52, Wave.TRIANGLE, 0.17f),
        )
    }

    fun playGuitarStrum() = play(
        Note(196.00f, 196.00f, 42, Wave.TRIANGLE, 0.22f),
        Note(246.94f, 246.94f, 42, Wave.TRIANGLE, 0.22f),
        Note(293.66f, 293.66f, 45, Wave.PULSE25, 0.19f),
        Note(392.00f, 392.00f, 55, Wave.PULSE25, 0.20f),
        Note(587.33f, 587.33f, 135, Wave.TRIANGLE, 0.22f),
    )

    fun playToySqueak() = play(
        Note(987.77f, 1479.98f, 48, Wave.TRIANGLE, 0.19f),
        Note(0f, 0f, 16),
        Note(1396.91f, 1046.50f, 58, Wave.TRIANGLE, 0.18f),
    )

    fun playChaiSip() = play(
        Note(659.25f, 783.99f, 52, Wave.TRIANGLE, 0.18f),
        Note(0f, 0f, 18),
        Note(523.25f, 659.25f, 85, Wave.TRIANGLE, 0.17f),
    )

    fun playPluck() = play(
        Note(293.66f, 287.0f, 75, Wave.TRIANGLE, 0.18f),
    )

    fun playBirdChirp() = play(
        Note(1800f, 2600f, 38, Wave.PULSE25, 0.10f),
        Note(0f, 0f, 22),
        Note(2100f, 2950f, 45, Wave.PULSE25, 0.09f),
    )

    fun playPageFlip() = play(
        Note(650f, 240f, 28, Wave.NOISE, 0.08f),
    )

    fun playYawn() = play(
        Note(440f, 220f, 210, Wave.TRIANGLE, 0.11f),
    )

    fun playThunder() = play(
        Note(120f, 48f, 380, Wave.NOISE, 0.18f),
    )

    fun playBuzzer() = play(
        Note(987.77f, 987.77f, 120, Wave.SQUARE, 0.25f),
        Note(0f, 0f, 55),
        Note(987.77f, 987.77f, 120, Wave.SQUARE, 0.25f),
        Note(0f, 0f, 55),
        Note(1318.51f, 987.77f, 190, Wave.PULSE25, 0.26f),
    )

    fun playError() = play(
        Note(329.63f, 293.66f, 95, Wave.SQUARE, 0.20f),
        Note(0f, 0f, 25),
        Note(220f, 164.81f, 160, Wave.SQUARE, 0.22f),
    )

    fun playTapHappy() = play(
        Note(783.99f, 1174.66f, 55, Wave.SQUARE, 0.18f),
        Note(1046.50f, 1567.98f, 85, Wave.PULSE25, 0.20f),
    )

    fun playCall() = play(
        Note(440f, 554.37f, 90, Wave.TRIANGLE, 0.28f),
        Note(0f, 0f, 60),
        Note(440f, 554.37f, 90, Wave.TRIANGLE, 0.28f),
    )

    fun playOverheated() = play(
        Note(523.25f, 349.23f, 80, Wave.NOISE, 0.16f),
        Note(392f, 261.63f, 130, Wave.SQUARE, 0.20f),
    )

    fun playItemPickup() = play(
        Note(783.99f, 783.99f, 50, Wave.PULSE25, 0.18f),
        Note(987.77f, 987.77f, 50, Wave.PULSE25, 0.18f),
        Note(1174.66f, 1318.51f, 120, Wave.PULSE25, 0.22f),
    )

    fun playWake() = play(
        Note(523.25f, 659.25f, 65, Wave.TRIANGLE, 0.22f),
        Note(783.99f, 783.99f, 85, Wave.TRIANGLE, 0.22f),
    )

    fun playSleep() = play(
        Note(392f, 329.63f, 95, Wave.TRIANGLE, 0.18f),
        Note(261.63f, 220f, 140, Wave.TRIANGLE, 0.16f),
    )

    fun playConnect() = play(
        Note(523.25f, 783.99f, 70, Wave.PULSE25, 0.18f),
        Note(1046.50f, 1046.50f, 90, Wave.PULSE25, 0.16f),
    )

    fun playDisconnect() = play(
        Note(440f, 261.63f, 110, Wave.TRIANGLE, 0.18f),
    )

    // ----- Optional looping ambient bed (rain / night / day) -----
    private val ambientLock = Any()
    private var ambientTrack: AudioTrack? = null
    private var ambientGeneration = 0

    /** Starts a quiet seamless loop. Calling it again replaces the current loop. */
    fun startAmbientLoop(variant: String) {
        val generation: Int
        synchronized(ambientLock) {
            releaseAmbientTrack()
            ambientGeneration++
            generation = ambientGeneration
        }
        scope.launch {
            try {
                val pcm = synthesizeAmbient(variant)
                if (pcm.isEmpty()) return@launch
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    )
                    .setBufferSizeInBytes(pcm.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()

                track.write(pcm, 0, pcm.size)
                track.setLoopPoints(0, pcm.size, -1)
                track.setVolume(0.55f)
                synchronized(ambientLock) {
                    if (generation != ambientGeneration) {
                        track.release()
                        return@launch
                    }
                    ambientTrack = track
                }
                track.play()
            } catch (_: Exception) {
                // Ignore audio hardware errors (e.g. emulator or busy sink)
            }
        }
    }

    fun stopAmbientLoop() {
        synchronized(ambientLock) {
            ambientGeneration++
            releaseAmbientTrack()
        }
    }

    private fun releaseAmbientTrack() {
        ambientTrack?.let { track ->
            try {
                track.stop()
            } catch (_: Exception) {
            }
            try {
                track.release()
            } catch (_: Exception) {
            }
        }
        ambientTrack = null
    }

    /** Builds a 4 second seamless loop: soft noise rain, night crickets, or a warm day pad. */
    private fun synthesizeAmbient(variant: String): ShortArray {
        val loopSec = 4
        val count = SAMPLE_RATE * loopSec
        val out = ShortArray(count)
        var phase = 0.0
        for (i in 0 until count) {
            val loopPos = i.toFloat() / count
            val swell = 0.55f + 0.45f * sin(2.0 * PI * 2.0 * loopPos).toFloat()
            val sample = when (variant) {
                "rain" -> (Random.nextFloat() * 2f - 1f) * swell * 0.14f
                "night" -> {
                    val pulse = sin(2.0 * PI * 3.0 * loopPos).toFloat().coerceAtLeast(0f)
                    val gate = pulse * pulse * pulse * pulse * pulse * pulse
                    phase += 2200.0 / SAMPLE_RATE
                    val p = (phase - phase.toInt()).toFloat()
                    val tone = if (p < 0.5) 1f else -1f
                    tone * gate * 0.05f
                }
                else -> {
                    phase += 196.0 / SAMPLE_RATE
                    val p = (phase - phase.toInt()).toFloat()
                    val tri = if (p < 0.5) p * 4f - 1f else 3f - p * 4f
                    tri * 0.055f * swell
                }
            }
            out[i] = (sample * Short.MAX_VALUE).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
        return out
    }

    private fun play(vararg notes: Note) {
        scope.launch {
            try {
                val pcm = synthesize(notes)
                if (pcm.isEmpty()) return@launch

                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    )
                    .setBufferSizeInBytes(pcm.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()

                track.write(pcm, 0, pcm.size)
                track.play()
                val totalMs = notes.sumOf { it.durationMs }
                Thread.sleep((totalMs + 80).toLong())
                track.stop()
                track.release()
            } catch (_: Exception) {
                // Ignore audio hardware errors (e.g. emulator or busy sink)
            }
        }
    }

    private fun synthesize(notes: Array<out Note>): ShortArray {
        val totalSamples = notes.sumOf { (SAMPLE_RATE * it.durationMs) / 1000 }
        val out = ShortArray(totalSamples)
        var idx = 0
        var phase = 0.0

        for (note in notes) {
            val count = (SAMPLE_RATE * note.durationMs) / 1000
            val attack = minOf(count / 8, SAMPLE_RATE / 250).coerceAtLeast(1)
            val release = minOf(count / 3, SAMPLE_RATE / 60).coerceAtLeast(1)

            for (i in 0 until count) {
                if (note.freqStart <= 0f) {
                    out[idx++] = 0
                    continue
                }
                val t = i.toFloat() / count.coerceAtLeast(1)
                val freq = note.freqStart + (note.freqEnd - note.freqStart) * t
                phase += freq / SAMPLE_RATE
                val p = phase - phase.toInt()

                val raw = when (note.wave) {
                    Wave.SQUARE -> if (p < 0.5) 1f else -1f
                    Wave.PULSE25 -> if (p < 0.25) 1f else -1f
                    Wave.TRIANGLE -> if (p < 0.5) (p * 4.0 - 1.0).toFloat() else (3.0 - p * 4.0).toFloat()
                    Wave.NOISE -> (Random.nextFloat() * 2f - 1f) * if (sin(p * 2.0 * PI) >= 0) 1f else 0.6f
                }

                val env = when {
                    i < attack -> i.toFloat() / attack
                    i > count - release -> (count - i).toFloat() / release
                    else -> 1f
                }
                val sample = (raw * env * note.gain * Short.MAX_VALUE).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                out[idx++] = sample.toShort()
            }
        }
        return out
    }
}
