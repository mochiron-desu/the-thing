package com.thething.app.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import com.thething.app.net.PhotoRequests

/** Debug-only controls shared by the receiver and the Compose frame loop. */
object DebugControls {
    @Volatile var minuteOfDay: Int? = null
    @Volatile var weather: String? = null
    @Volatile var agentPhase: String? = null
    @Volatile var pendingSpawnActor: String? = null
    @Volatile var frozen: Boolean = false
    @Volatile var overlay: Boolean = false
    @Volatile var screenshotRequested: Boolean = false
    @Volatile var dashboardTest: String? = null
}

class DebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!context.isDebuggable() || intent.action != ACTION) return
        when (intent.getStringExtra("cmd")?.lowercase()) {
            "set_time" -> {
                val raw = intent.getStringExtra("time") ?: intent.getStringExtra("hhmm") ?: return
                val parts = raw.split(":")
                if (parts.size == 2) {
                    val hour = parts[0].toIntOrNull() ?: return
                    val minute = parts[1].toIntOrNull() ?: return
                    if (hour in 0..23 && minute in 0..59) DebugControls.minuteOfDay = hour * 60 + minute
                }
            }
            "clear_time" -> DebugControls.minuteOfDay = null
            "set_weather" -> DebugControls.weather = intent.getStringExtra("weather")
            "clear_weather" -> DebugControls.weather = null
            "set_agent_phase" -> DebugControls.agentPhase = intent.getStringExtra("phase")
            "clear_agent_phase" -> DebugControls.agentPhase = null
            "spawn_actor" -> DebugControls.pendingSpawnActor = intent.getStringExtra("actor")
            "freeze" -> DebugControls.frozen = intent.getBooleanExtra("enabled", true)
            "overlay" -> DebugControls.overlay = intent.getBooleanExtra("enabled", true)
            "screenshot" -> DebugControls.screenshotRequested = true
            "send_photo" -> PhotoRequests.request()
            "dashboard_test" -> DebugControls.dashboardTest = intent.getStringExtra("mode")
        }
    }

    companion object { const val ACTION = "com.thething.DEBUG" }
}

internal fun Context.isDebuggable(): Boolean = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
