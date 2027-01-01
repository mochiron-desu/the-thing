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
import com.thething.app.net.DirectPeerServer
import com.thething.app.net.TelegramNotifier
import com.thething.app.net.ThingSocketClient
import com.thething.app.ui.ThingScreen
import com.thething.app.net.ThingSocketClient.WifiConfig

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
            filmGrain = prefs.getBoolean("filmGrain", false),
            ambientSounds = prefs.getBoolean("ambientSounds", false),
            faceTrackingEnabled = prefs.getBoolean("faceTrackingEnabled", true),
            awayGuardEnabled = prefs.getBoolean("awayGuardEnabled", true),
            characterPack = prefs.getString("characterPack", "") ?: "",
        )

        val savedHost = prefs.getString("wifiHost", null)
        val savedToken = prefs.getString("wifiToken", null)
        val savedFp = prefs.getString("wifiFp", null)
        val savedPort = prefs.getInt("wifiPort", 27193)
        val hasWifi = !savedHost.isNullOrBlank() && !savedToken.isNullOrBlank() && !savedFp.isNullOrBlank()
        if (hasWifi) {
            socketClient.setWifiConfig(WifiConfig(savedHost!!, savedPort, savedFp!!, savedToken!!))
        }

        socketClient.onDirectPeerSync = { msg ->
            DirectPeerServer.applySyncPayload(applicationContext, msg)
        }
        DirectPeerServer.start(applicationContext)
        socketClient.start()
        TelegramNotifier.startCommandPolling(this)

        setContent {
            val state by socketClient.state.collectAsState()
            val connection by socketClient.connection.collectAsState()
            val cameraSignal by socketClient.cameraSignal.collectAsState()
            val directSignal by DirectPeerServer.signals.collectAsState()
            var customization by remember { mutableStateOf(initialCustom) }
            var sleepDimmed by remember { mutableStateOf(false) }
            var wifiPaired by remember { mutableStateOf(hasWifi) }
            val wifiStatus by socketClient.wifiStatus.collectAsState()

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
                        .putBoolean("filmGrain", updated.filmGrain)
                        .putBoolean("ambientSounds", updated.ambientSounds)
                        .putBoolean("faceTrackingEnabled", updated.faceTrackingEnabled)
                        .putBoolean("awayGuardEnabled", updated.awayGuardEnabled)
                        .putString("characterPack", updated.characterPack)
                        .apply()
                },
                onSendCommand = { json -> socketClient.sendJson(json) },
                cameraSignal = cameraSignal,
                directSignal = directSignal,
                onSendBytes = { frame ->
                    if (DirectPeerServer.isStreaming) {
                        DirectPeerServer.pushFrame(frame)
                    } else {
                        socketClient.sendBytes(frame)
                    }
                },
                wifiStatus = wifiStatus,
                wifiPaired = wifiPaired,
                onPairWifi = { link ->
                    socketClient.pairWithLink(link) { result ->
                        val cfg = result.config
                        if (result.ok && cfg != null) {
                            prefs.edit()
                                .putString("wifiHost", cfg.host)
                                .putInt("wifiPort", cfg.port)
                                .putString("wifiFp", cfg.fingerprint)
                                .putString("wifiToken", cfg.token)
                                .apply()
                            runOnUiThread { wifiPaired = true }
                        }
                    }
                },
                onUseUsb = {
                    prefs.edit()
                        .remove("wifiHost")
                        .remove("wifiPort")
                        .remove("wifiFp")
                        .remove("wifiToken")
                        .apply()
                    wifiPaired = false
                    socketClient.setWifiConfig(null)
                },
            )
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        TelegramNotifier.stopCommandPolling()
        socketClient.stop()
    }
}
