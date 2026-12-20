package com.thething.app.engine

import java.util.Calendar

/** Injectable wall clock used by deterministic scene simulations and the live renderer. */
interface WorldClock {
    fun nowMs(): Long
    fun localHourFloat(): Float
}

object SystemWorldClock : WorldClock {
    override fun nowMs(): Long = System.currentTimeMillis()

    override fun localHourFloat(): Float {
        val calendar = Calendar.getInstance()
        return calendar.get(Calendar.HOUR_OF_DAY) + calendar.get(Calendar.MINUTE) / 60f +
            calendar.get(Calendar.SECOND) / 3600f
    }
}

class FixedWorldClock(private val timestampMs: Long, private val hourFloat: Float) : WorldClock {
    override fun nowMs(): Long = timestampMs
    override fun localHourFloat(): Float = hourFloat
}

/** Small deterministic xorshift RNG for repeatable scene simulation. */
class Rng(seed: Long) {
    private var state = if (seed == 0L) 0x6A09E667F3BCC909L else seed

    fun nextLong(): Long {
        var x = state
        x = x xor (x shl 13)
        x = x xor (x ushr 7)
        x = x xor (x shl 17)
        state = x
        return x
    }

    fun nextFloat(): Float = ((nextLong().ushr(40) and 0xFFFFFF).toFloat()) / 0x1000000

    fun nextInt(bound: Int): Int {
        require(bound > 0)
        return (nextFloat() * bound).toInt().coerceAtMost(bound - 1)
    }
}
