package com.thething.app

import android.content.Context
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.thething.app.model.ThingCustomization
import com.thething.app.net.ThingSocketClient
import com.thething.app.ui.ThingScreen

class MainActivity : ComponentActivity() {
    private val socketClient = ThingSocketClient()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Immersive edge-to-edge desk dock mode
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        val prefs = getSharedPreferences("the_thing_prefs", Context.MODE_PRIVATE)
        val initialCustom = ThingCustomization(
            paletteId = prefs.getString("paletteId", "cyber_mint") ?: "cyber_mint",
            accessoryId = prefs.getString("accessoryId", "none") ?: "none",
            roomTheme = prefs.getString("roomTheme", "auto") ?: "auto",
            keepScreenOn = prefs.getBoolean("keepScreenOn", true),
            oledShift = prefs.getBoolean("oledShift", true),
            showVitals = prefs.getBoolean("showVitals", true),
            soundAlerts = prefs.getBoolean("soundAlerts", true),
            faceTrackingEnabled = prefs.getBoolean("faceTrackingEnabled", true),
        )

        socketClient.start()

        setContent {
            val state by socketClient.state.collectAsState()
            val connection by socketClient.connection.collectAsState()
            var customization by remember { mutableStateOf(initialCustom) }
            var sleepDimmed by remember { mutableStateOf(false) }

            LaunchedEffect(customization.keepScreenOn) {
                if (customization.keepScreenOn) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }

            LaunchedEffect(sleepDimmed) {
                val lp = window.attributes
                lp.screenBrightness = if (sleepDimmed) {
                    0.01f
                } else {
                    WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                }
                window.attributes = lp
            }

            ThingScreen(
                state = state,
                connection = connection,
                customization = customization,
                onSleepDimChanged = { sleepDimmed = it },
                onUpdateCustomization = { updated ->
                    customization = updated
                    prefs.edit()
                        .putString("paletteId", updated.paletteId)
                        .putString("accessoryId", updated.accessoryId)
                        .putString("roomTheme", updated.roomTheme)
                        .putBoolean("keepScreenOn", updated.keepScreenOn)
                        .putBoolean("oledShift", updated.oledShift)
                        .putBoolean("showVitals", updated.showVitals)
                        .putBoolean("soundAlerts", updated.soundAlerts)
                        .putBoolean("faceTrackingEnabled", updated.faceTrackingEnabled)
                        .apply()
                },
                onSendCommand = { json -> socketClient.sendJson(json) },
            )
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        socketClient.stop()
    }
}
