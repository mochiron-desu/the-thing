package com.thething.app.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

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
    @SerialName("notification_history") val notificationHistory: List<NotifHistoryItem> = emptyList(),
    val system: SystemInfo = SystemInfo(),
    val weather: WeatherInfo? = null,
    val telemetry: TelemetryInfo = TelemetryInfo(),
    val layers: LayersInfo = LayersInfo(),
    val background: BackgroundInfo = BackgroundInfo(),
    val connector: ConnectorInfo = ConnectorInfo(),
    val hydration: HydrationInfo = HydrationInfo(),
    val recap: RecapInfo = RecapInfo(),
    val presence: PresenceInfo = PresenceInfo(),
    @SerialName("led_board") val ledBoard: LedBoardInfo = LedBoardInfo(),
    val senses: SensesInfo = SensesInfo(),
    val approvals: ApprovalsInfo = ApprovalsInfo(),
    val quota: QuotaInfo = QuotaInfo(),
    val toast: ToastInfo? = null,
    @SerialName("phone_command") val phoneCommand: PhoneCommandInfo? = null,
    @SerialName("unified_away") val unifiedAway: UnifiedAwayInfo? = null,
    @SerialName("machine_context") val machineContext: MachineContextInfo? = null,
)

@Serializable
data class PhoneCommandInfo(
    val id: String = "",
    val type: String = "",
    @SerialName("request_id") val requestId: String? = null,
    @SerialName("incident_id") val incidentId: String? = null,
    @SerialName("feedback_id") val feedbackId: String? = null,
    @SerialName("frame_id") val frameId: String? = null,
    @SerialName("track_id") val trackId: String? = null,
    @SerialName("profile_id") val profileId: String? = null,
    val name: String? = null,
    val action: String? = null,
    val armed: Boolean? = null,
    val version: Int = 0,
)

@Serializable
data class UnifiedAwayInfo(
    val armed: Boolean = false,
    @SerialName("desired_armed") val desiredArmed: Boolean = false,
    val version: Int = 0,
    val status: String = "unknown",
    @SerialName("fully_synchronized") val fullySynchronized: Boolean = false,
    @SerialName("phone_applied_version") val phoneAppliedVersion: Int = 0,
    @SerialName("phone_applied_armed") val phoneAppliedArmed: Boolean? = null,
)

@Serializable
data class MachineContextInfo(
    @SerialName("failed_logins_1h") val failedLogins1h: Int = 0,
    @SerialName("last_unlock_ts") val lastUnlockTs: Double? = null,
    @SerialName("last_unlock_user") val lastUnlockUser: String = "",
    @SerialName("last_event_summary") val lastEventSummary: String = "",
    @SerialName("open_incidents_1h") val openIncidents1h: Int = 0,
    @SerialName("peers_online") val peersOnline: List<String> = emptyList(),
)

@Serializable
data class QuotaInfo(
    val available: Boolean = false,
    val source: String = "antigravity",
    val groups: List<QuotaGroup> = emptyList(),
    val lowest: QuotaLowest? = null,
    @SerialName("updated_at") val updatedAt: Double? = null,
    val history: List<QuotaSnapshot> = emptyList(),
)

@Serializable
data class QuotaSnapshot(
    val ts: Double = 0.0,
    val values: Map<String, Float> = emptyMap(),
)

@Serializable
data class QuotaGroup(
    val name: String = "",
    val limits: List<QuotaLimit> = emptyList(),
)

@Serializable
data class QuotaLimit(
    val label: String = "",
    @SerialName("percent_left") val percentLeft: Int = 0,
    @SerialName("resets_at") val resetsAt: String? = null,
    val window: String = "",
)

@Serializable
data class QuotaLowest(
    @SerialName("percent_left") val percentLeft: Int = 0,
    val group: String = "",
    val label: String = "",
)

@Serializable
data class ApprovalsInfo(
    val active: List<ApprovalItem> = emptyList(),
    val count: Int = 0,
)

@Serializable
data class ApprovalItem(
    val id: String = "",
    val source: String = "",
    val project: String = "",
    val tool: String = "",
    val detail: String = "",
    @SerialName("high_risk") val highRisk: Boolean = false,
    @SerialName("created_at") val createdAt: Double = 0.0,
    @SerialName("expires_at") val expiresAt: Double = 0.0,
    @SerialName("remaining_sec") val remainingSec: Double = 0.0,
)

@Serializable
data class ToastInfo(
    val id: String = "",
    val app: String = "The Thing",
    val title: String = "Notification",
    val text: String = "",
    val wake: Boolean = false,
    @SerialName("expires_at") val expiresAt: Double = 0.0,
    val locked: Boolean = false,
)

@Serializable
data class SensesInfo(
    @SerialName("wind_speed_kmh") val windSpeedKmh: Float? = null,
    @SerialName("wind_dir_deg") val windDirDeg: Int? = null,
    @SerialName("weather_code") val weatherCode: Int? = null,
    @SerialName("is_day") val isDay: Boolean? = null,
    val sunrise: String? = null,
    val sunset: String? = null,
    @SerialName("session_minutes") val sessionMinutes: Float = 0f,
    @SerialName("build_fail_streak") val buildFailStreak: Int = 0,
    @SerialName("commits_today") val commitsToday: Int = 0,
    @SerialName("activity_35d") val activity35d: List<Int> = emptyList(),
    @SerialName("agent_phase") val agentPhase: String = "idle",
)

@Serializable
data class LedBoardInfo(
    val mode: String = "info", // info | alert | off
    val text: String = "CHILL",
    @SerialName("alert_id") val alertId: String? = null,
    val buzzer: Boolean = false,
)

@Serializable
data class HydrationInfo(
    val enabled: Boolean = true,
    val active: Boolean = false,
    val slot: String? = null,
    @SerialName("next_slot") val nextSlot: String? = null,
    @SerialName("completed_today") val completedToday: Int = 0,
    @SerialName("total_today") val totalToday: Int = 8,
    val schedule: List<String> = emptyList(),
)

@Serializable
data class RecapInfo(
    val active: Boolean = false,
    val id: String? = null,
    @SerialName("away_sec") val awaySec: Int = 0,
    val summary: String? = null,
    val items: List<RecapItem> = emptyList(),
)

@Serializable
data class RecapItem(
    val kind: String = "",
    val label: String = "",
    val count: Int = 1,
    val ts: Double = 0.0,
)

@Serializable
data class PresenceInfo(
    val state: String = "unknown",
    val reason: String = "unavailable",
    @SerialName("state_since_ts") val stateSinceTs: Double = 0.0,
    @SerialName("last_seen_ts") val lastSeenTs: Double? = null,
    @SerialName("camera_active") val cameraActive: Boolean = false,
    val today: PresenceDayInfo = PresenceDayInfo(),
)

@Serializable
data class PresenceDayInfo(
    @SerialName("first_seen_ts") val firstSeenTs: Double? = null,
    @SerialName("last_seen_ts") val lastSeenTs: Double? = null,
    val sessions: Int = 0,
    @SerialName("recognized_minutes") val recognizedMinutes: Int = 0,
    @SerialName("has_unknown_gaps") val hasUnknownGaps: Boolean = true,
)

@Serializable
data class NotifHistoryItem(
    val app: String = "",
    val summary: String = "",
    @SerialName("is_teams") val isTeams: Boolean = false,
    val ts: Double = 0.0,
)

@Serializable
data class ConnectorInfo(
    val enabled: Boolean = true,
    val available: Boolean = false,
    val health: String = "unavailable",
    @SerialName("active_node") val activeNode: String? = null,
    @SerialName("online_count") val onlineCount: Int = 0,
    @SerialName("total_count") val totalCount: Int = 0,
    @SerialName("checked_ts") val checkedTs: Double? = null,
    val nodes: List<ConnectorNode> = emptyList(),
)

@Serializable
data class ConnectorNode(
    val name: String = "",
    val label: String = "",
    val os: String = "",
    val online: Boolean = false,
    val role: String = "standby",
    @SerialName("is_main") val isMain: Boolean = false,
    @SerialName("latency_ms") val latencyMs: Float? = null,
    @SerialName("cpu_percent") val cpuPercent: Float? = null,
    val battery: Int? = null,
    @SerialName("power_plugged") val powerPlugged: Boolean? = null,
    @SerialName("in_sync") val inSync: Boolean = true,
    @SerialName("sync_status") val syncStatus: String = "synced",
    val version: String? = null,
    @SerialName("last_heartbeat_ts") val lastHeartbeatTs: Double? = null,
)

@Serializable
data class BackgroundInfo(
    val active: Boolean = false,
    val activities: List<BgActivity> = emptyList(),
)

@Serializable
data class BgActivity(
    val kind: String = "",
    val label: String = "",
    val intensity: Float = 0f,
)

@Serializable
data class TelemetryInfo(
    @SerialName("cpu_freq_mhz") val cpuFreqMhz: Float? = null,
    @SerialName("cpu_temp_c") val cpuTempC: Float? = null,
    @SerialName("ram_available_mb") val ramAvailableMb: Int? = null,
    @SerialName("disk_percent") val diskPercent: Float = 0f,
    @SerialName("net_rx_kbps") val netRxKbps: Float = 0f,
    @SerialName("net_tx_kbps") val netTxKbps: Float = 0f,
    @SerialName("latency_ms") val latencyMs: Float? = null,
    @SerialName("wifi_connected") val wifiConnected: Boolean = false,
    @SerialName("vpn_connected") val vpnConnected: Boolean = false,
    @SerialName("internet_ok") val internetOk: Boolean = true,
    @SerialName("window_category") val windowCategory: String = "other",
    @SerialName("user_idle") val userIdle: Boolean = false,
    @SerialName("git_branch") val gitBranch: String? = null,
    @SerialName("git_dirty") val gitDirty: Boolean = false,
    @SerialName("build_status") val buildStatus: String = "idle",
    @SerialName("test_status") val testStatus: String = "idle",
    @SerialName("adb_devices") val adbDevices: Int = 0,
    @SerialName("energy_rate_w") val energyRateW: Float? = null,
)

@Serializable
data class LayersInfo(
    val base: String = "idle",
    @SerialName("accessory_override") val accessoryOverride: String = "none",
    val overlay: String = "none",
    val objects: ObjectLayers = ObjectLayers(),
    val environment: EnvLayers = EnvLayers(),
    val reaction: ReactionInfo? = null,
)

@Serializable
data class ObjectLayers(
    @SerialName("code_speed") val codeSpeed: Float = 1f,
    @SerialName("desk_clutter") val deskClutter: Int = 0,
    @SerialName("fan_spin") val fanSpin: Boolean = false,
    @SerialName("router_ok") val routerOk: Boolean = true,
    @SerialName("vpn_shield") val vpnShield: Boolean = false,
    @SerialName("phone_glow") val phoneGlow: Boolean = false,
    @SerialName("second_monitor") val secondMonitor: Boolean = false,
    @SerialName("charging_led") val chargingLed: Boolean = false,
    @SerialName("battery_low") val batteryLow: Boolean = false,
    @SerialName("mic_muted") val micMuted: Boolean = false,
)

@Serializable
data class EnvLayers(
    @SerialName("heat_shimmer") val heatShimmer: Boolean = false,
    @SerialName("dim_lights") val dimLights: Boolean = false,
    val confetti: Boolean = false,
)

@Serializable
data class ReactionInfo(
    val id: String = "",
    val type: String = "",
    val source: String = "",
    val data: JsonObject? = null,
)

@Serializable
data class WeatherInfo(
    val condition: String = "clear",
    @SerialName("temp_c") val tempC: Int? = null,
    val city: String? = null,
    @SerialName("is_day") val isDay: Boolean = false,
    @SerialName("sunrise_min") val sunriseMin: Int? = null,
    @SerialName("sunset_min") val sunsetMin: Int? = null,
    @SerialName("wind_speed_kmh") val windSpeedKmh: Float? = null,
    @SerialName("wind_dir_deg") val windDirDeg: Int? = null,
    @SerialName("weather_code") val weatherCode: Int? = null,
)

@Serializable
data class CharacterInfo(
    val name: String = "The Thing",
    val palette: String = "cyber_mint",
    val accessory: String = "none",
    val pack: String = "",
)

@Serializable
data class AntigravityInfo(
    val state: String = "idle",
    @SerialName("active_sessions") val activeSessions: Int = 0,
    @SerialName("current_tool") val currentTool: String? = null,
    val detail: String? = null,
    val phase: String = "idle",
    val source: String = "antigravity",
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
    val locked: Boolean = false,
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
    val roomTheme: String = "auto", // auto | lofi_night | night | sunset | cyber
    val keepScreenOn: Boolean = true,
    val oledShift: Boolean = true,
    val showVitals: Boolean = true,
    val soundAlerts: Boolean = true,
    val filmGrain: Boolean = false,
    val ambientSounds: Boolean = false,
    val faceTrackingEnabled: Boolean = true,
    val awayGuardEnabled: Boolean = true,
    val previewState: String? = null, // null = live from laptop
    val characterPack: String = "", // "" = built-in, "auto" = daemon character.pack, else pack folder name
)
