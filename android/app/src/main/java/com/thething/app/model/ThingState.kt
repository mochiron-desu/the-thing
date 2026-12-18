package com.thething.app.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class ThingState(
    val type: String = "state",
    val timestamp: Double = 0.0,
    @SerialName("primary_state") val primaryState: String = "idle",
    @SerialName("mood_text") val moodText: String = "Waiting for laptop...",
    val character: CharacterInfo = CharacterInfo(),
    val antigravity: AntigravityInfo = AntigravityInfo(),
    val media: MediaInfo = MediaInfo(),
    val notification: NotificationInfo? = null,
    val system: SystemInfo = SystemInfo(),
    val weather: WeatherInfo? = null,
)

@Serializable
data class WeatherInfo(
    val condition: String = "clear",
    @SerialName("temp_c") val tempC: Int? = null,
    val city: String? = null,
    @SerialName("is_day") val isDay: Boolean = false,
)

@Serializable
data class CharacterInfo(
    val name: String = "The Thing",
    val palette: String = "cyber_mint",
    val accessory: String = "none",
)

@Serializable
data class AntigravityInfo(
    val state: String = "idle",
    @SerialName("active_sessions") val activeSessions: Int = 0,
    @SerialName("current_tool") val currentTool: String? = null,
    val detail: String? = null,
)

@Serializable
data class MediaInfo(
    val playing: Boolean = false,
    val player: String? = null,
    val title: String? = null,
    val artist: String? = null,
)

@Serializable
data class NotificationInfo(
    val app: String = "",
    val summary: String = "",
    val body: String = "",
    @SerialName("is_teams") val isTeams: Boolean = false,
)

@Serializable
data class SystemInfo(
    @SerialName("cpu_percent") val cpuPercent: Float = 0f,
    @SerialName("ram_percent") val ramPercent: Float = 0f,
    @SerialName("battery_percent") val batteryPercent: Int? = null,
    @SerialName("battery_plugged") val batteryPlugged: Boolean = true,
    @SerialName("mic_active") val micActive: Boolean = false,
    @SerialName("screen_locked") val screenLocked: Boolean = false,
)

enum class ConnectionStatus {
    CONNECTING,
    CONNECTED,
    DISCONNECTED,
}

data class ThingCustomization(
    val paletteId: String = "cyber_mint",
    val accessoryId: String = "none",
    val roomTheme: String = "auto", // auto | night | sunset | cyber
    val keepScreenOn: Boolean = true,
    val oledShift: Boolean = true,
    val showVitals: Boolean = true,
    val previewState: String? = null, // null = live from laptop
)
