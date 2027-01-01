package com.thething.app.net

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import com.thething.app.model.ConnectionStatus
import com.thething.app.model.ThingState
import com.thething.app.ui.FaceCategory
import com.thething.app.ui.FaceIdentityRecognizer
import com.thething.app.ui.FaceProfileStore
import com.thething.app.ui.FaceProfileSummary
import com.thething.app.ui.FaceSortMode
import com.thething.app.ui.PendingFaceVariants
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.SSLException
import kotlin.math.roundToInt

/**
 * Holds a thread-safe snapshot of the latest machine, presence, agent, and
 * security context so The-Thing's camera bot can enrich photo captions and
 * answer /status without waiting on extra network round-trips.
 */
object LatestMachineStatus {
    private data class FormattedStatus(
        val workstationSummary: String,
        val detailsBlock: String,
    )

    private val snapshot = AtomicReference<FormattedStatus?>(null)

    fun update(state: ThingState, connection: ConnectionStatus, awayGuardEnabled: Boolean) {
        snapshot.set(buildFormattedStatus(state, connection, awayGuardEnabled))
    }

    fun formatPhotoCaption(header: String): String {
        val current = snapshot.get() ?: return header.take(1000)
        return "$header\n${current.workstationSummary}\n\n${current.detailsBlock}".take(1000)
    }

    fun compactWorkstationLine(): String? = snapshot.get()?.workstationSummary

    fun formatStatusMessage(): String {
        val current = snapshot.get() ?: return "The Thing: waiting for laptop daemon state..."
        return "The Thing • Machine & Desk Status\n${current.workstationSummary}\n\n${current.detailsBlock}"
    }

    internal fun formatAge(tsSec: Double?): String {
        if (tsSec == null || tsSec <= 0.0) return "never"
        val diffSec = ((System.currentTimeMillis() / 1000.0) - tsSec).toLong().coerceAtLeast(0L)
        return when {
            diffSec < 60L -> "${diffSec}s ago"
            diffSec < 3600L -> "${diffSec / 60L}m ago"
            diffSec < 86400L -> "${diffSec / 3600L}h ${(diffSec % 3600L) / 60L}m ago"
            else -> "${diffSec / 86400L}d ago"
        }
    }

    private fun buildFormattedStatus(
        state: ThingState,
        connection: ConnectionStatus,
        awayGuardEnabled: Boolean,
    ): FormattedStatus {
        val linkLabel = when (connection) {
            ConnectionStatus.CONNECTED -> "connected"
            ConnectionStatus.CONNECTING -> "connecting"
            ConnectionStatus.DISCONNECTED -> "disconnected"
        }
        val lockLabel = if (state.system.screenLocked) "LOCKED" else "UNLOCKED"
        val bat = state.system.batteryPercent?.let { "Bat $it%" } ?: "Bat ?"
        val cpu = state.system.cpuPercent.toInt()
        val ram = state.system.ramPercent.toInt()
        val win = state.telemetry.windowCategory.takeIf { it.isNotBlank() } ?: "other"
        val gitPart = state.telemetry.gitBranch?.takeIf { it.isNotBlank() }?.let { br ->
            if (state.telemetry.gitDirty) " • git:$br*" else " • git:$br"
        } ?: ""

        val sec = state.machineContext
        val workstationSummary = if (sec != null) {
            val unlockStr = sec.lastUnlockTs?.let {
                val who = sec.lastUnlockUser.ifBlank { "user" }
                "$who ${formatAge(it)}"
            } ?: "none"
            "Workstation: $lockLabel ($linkLabel) • Unlock: $unlockStr • Failed (1h): ${sec.failedLogins1h}"
        } else {
            "Workstation: $lockLabel ($linkLabel) • Login/Unlock: awaiting mesh context"
        }

        val ownerAge = formatAge(state.presence.lastSeenTs)
        val presenceLine = "Presence: ${state.presence.state} (owner last seen $ownerAge)"

        val agentLine = buildString {
            val agentState = state.antigravity.state.ifBlank { state.primaryState }
            val agentSrc = state.antigravity.source.ifBlank { "antigravity" }
            append("Agent: $agentSrc ($agentState)")
            if (state.connector.available) {
                val activeNode = state.connector.activeNode?.takeIf { it.isNotBlank() } ?: state.connector.health
                append(" • Mesh: $activeNode (${state.connector.onlineCount}/${state.connector.totalCount} up)")
            }
            val peers = state.machineContext?.peersOnline.orEmpty()
            if (peers.isNotEmpty()) {
                append(" [${peers.joinToString(",")}]")
            }
        }

        val awayLine = buildString {
            val u = state.unifiedAway
            if (u != null && u.version > 0) {
                append("Away Guard: ${if (u.armed) "ARMED" else "disarmed"} (v${u.version}, ${u.status})")
            } else {
                append("Away Guard: ${if (awayGuardEnabled) "armed" else "disarmed"}")
            }
        }

        val lastSecEvent = sec?.lastEventSummary?.takeIf { it.isNotBlank() }
        val details = buildList {
            add("Activity: $win$gitPart")
            add(presenceLine)
            add(agentLine)
            add(awayLine)
            add("System: CPU $cpu% • RAM $ram% • $bat")
            if (lastSecEvent != null) {
                add("Last security event: $lastSecEvent")
            }
        }.joinToString("\n")

        return FormattedStatus(
            workstationSummary = workstationSummary,
            detailsBlock = details,
        )
    }
}

/**
 * Manual photo trigger shared by the Telegram /photo command and the debug
 * send_photo broadcast. Requests are counted so a trigger is never lost while
 * the camera is binding or encoding a previous photo.
 */
object PhotoRequests {
    data class Meta(val requestId: String?, val incidentId: String?, val kind: String)

    private val requested = AtomicInteger(0)
    private val handled = AtomicInteger(0)
    @Volatile private var meta: Meta? = null

    fun request(requestId: String? = null, incidentId: String? = null, kind: String = "photo") {
        meta = Meta(requestId, incidentId, kind)
        requested.incrementAndGet()
    }

    fun pending(): Boolean = requested.get() != handled.get()

    fun current(): Int = requested.get()

    fun currentMeta(): Meta? = meta

    fun takeMeta(): Meta? {
        val value = meta
        meta = null
        return value
    }

    fun markHandled(epoch: Int) {
        handled.updateAndGet { maxOf(it, epoch) }
    }
}

internal fun feedbackAck(ok: Boolean, detail: String): String =
    (if (ok) "✅ " else "⚠️ ") + detail

/**
 * Parsed Telegram callback routes (kept <= 64 UTF-8 bytes for Telegram Bot API limits):
 * - Multi-face photo session: `tfs2|<sessionId>|<faceIdx>|<act>|<profileId>`
 * - Alert photo feedback: `tf|<act>|<frameId>|<trackId>|<profileId>` (plus legacy `tfb|...`)
 * - Faces roster sort/filter: `tfs|<sort>|<filter>`
 * - Face profile card action: `tfp|<act>|<profileId>`
 */
internal sealed class BotCallback {
    data class SessionAction(
        val sessionId: String,
        val faceIndex: Int,
        val code: String,
        val profileId: String? = null,
    ) : BotCallback()

    data class AlertAction(
        val code: String,
        val target: TelegramNotifier.AlertTarget,
        val assignProfileId: String? = null,
    ) : BotCallback()

    data class RosterView(
        val sort: FaceSortMode,
        val filter: String?,
    ) : BotCallback()

    data class ProfileAction(
        val code: String,
        val profileId: String,
    ) : BotCallback()
}

internal data class NumberedReplyCommand(
    val faceIndex: Int?,
    val body: String,
)

/**
 * Stores the Telegram bot token encrypted with an Android Keystore AES-GCM key,
 * sends Away Guard photos, and handles intuitive multi-face numbered classification
 * and sorting commands on The Thing's dedicated camera bot.
 */
object TelegramNotifier {
    data class Config(val token: String, val chatId: String)

    /** Identifies one face/person track in an alert or snapshot photo. */
    data class AlertTarget(
        val frameId: String?,
        val trackId: String?,
        val matchedProfileId: String? = null,
        val matchedName: String? = null,
        val matchedCategory: String? = null,
        val canSaveTemplate: Boolean = true,
    )

    /** One numbered face slot (ordered left-to-right #1..#N) inside a multi-face Telegram photo. */
    data class AlertFaceSlot(
        val index: Int,
        val frameId: String?,
        val trackId: String?,
        val matchedProfileId: String? = null,
        val matchedName: String? = null,
        val matchedCategory: String? = null,
        val similarity: Float = -1f,
        val isBodyOnly: Boolean = false,
        val canSaveTemplate: Boolean = true,
        val cropJpeg: ByteArray? = null,
    )

    internal class MutableFaceSlot(
        val index: Int,
        val frameId: String?,
        val trackId: String?,
        var profileId: String?,
        var name: String?,
        var category: String?,
        var similarity: Float,
        val isBodyOnly: Boolean,
        val canSaveTemplate: Boolean,
        val cropJpeg: ByteArray?,
        var resolvedState: String? = null, // "saved" | "ignored" | null
        var autoNamedProfileId: String? = null,
    ) {
        val canCategorizeNew: Boolean
            get() = !isBodyOnly && canSaveTemplate && !frameId.isNullOrBlank()

        val hasAnyAction: Boolean
            get() = canCategorizeNew || !profileId.isNullOrBlank() || !trackId.isNullOrBlank()

        fun toAlertTarget() = AlertTarget(
            frameId = frameId,
            trackId = trackId,
            matchedProfileId = profileId,
            matchedName = name,
            matchedCategory = category,
            canSaveTemplate = canSaveTemplate,
        )

        fun summaryLine(): String {
            val pct = if (similarity > 0f && category != null) " (${(similarity * 100f).roundToInt()}%)" else ""
            return when {
                resolvedState == "ignored" -> "#$index: 🙈 Ignored"
                resolvedState == "saved" && category != null ->
                    "#$index: ✅ ${FaceCategory.badge(category!!)} ${name ?: FaceCategory.label(category!!)} [${FaceCategory.label(category!!)}]"
                category == FaceCategory.OWNER -> "#$index: 👑 ${name ?: "Owner"}$pct"
                category != null -> "#$index: ${FaceCategory.badge(category!!)} ${name ?: "Known"} [${FaceCategory.label(category!!)}]$pct"
                isBodyOnly -> "#$index: 🚶 Person (face not visible)"
                !canSaveTemplate -> "#$index: 🌫 Unknown face (too small/angled to classify)"
                else -> "#$index: ❓ Unknown face"
            }
        }

        fun shortButtonLabel(): String {
            return when {
                resolvedState == "ignored" -> "#$index 🙈 Ignored"
                resolvedState == "saved" && category != null ->
                    "#$index ✅ ${(name ?: FaceCategory.label(category!!)).take(12)}"
                category != null ->
                    "#$index ${FaceCategory.badge(category!!)} ${(name ?: "Known").take(12)}"
                isBodyOnly -> "#$index 🚶 Person"
                !canSaveTemplate -> "#$index 🌫 Low detail"
                else -> "🎯 #$index ❓ Classify"
            }
        }
    }

    internal class PhotoFaceSession(
        val sessionId: String,
        val headerTitle: String,
        val workstationLine: String?,
        val slots: List<MutableFaceSlot>,
        @Volatile var selectedIndex: Int = if (slots.size == 1) 1 else 0,
        @Volatile var assignPickerIndex: Int = 0,
        @Volatile var cropsSent: Boolean = false,
    )

    private const val FILE_NAME = "telegram_secret.bin"
    private const val KEY_ALIAS = "the_thing_telegram_v1"
    private const val GCM_TAG_BITS = 128
    private const val LOG_TAG = "TelegramNotifier"
    private const val POLL_PREFS = "telegram_poll"
    private const val LEGACY_FEEDBACK_PREFIX = "tfb"
    private const val ALERT_CB_PREFIX = "tf"
    private const val SESSION_CB_PREFIX = "tfs2"
    private const val SORT_CB_PREFIX = "tfs"
    private const val PROFILE_CB_PREFIX = "tfp"

    private val feedbackTargets = ConcurrentHashMap<Long, AlertTarget>()
    private val sessionsById = ConcurrentHashMap<String, PhotoFaceSession>()
    private val sessionOrder = ArrayDeque<String>()
    private val messageToSessionId = ConcurrentHashMap<Long, String>()
    @Volatile private var latestFeedbackTarget: AlertTarget? = null
    @Volatile private var latestSessionId: String? = null
    @Volatile private var pendingRenameProfileId: String? = null
    @Volatile private var pendingRenameSessionId: String? = null
    @Volatile private var pendingRenameMessageId: Long = -1L

    private val approveTexts = setOf("that's me", "thats me", "it's me", "its me", "it is me", "me")
    private val dismissTexts = setOf("false alert", "false alarm", "not me", "wrong person", "dismiss", "ignore")

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .build()

    fun loadConfig(context: Context): Config? {
        val file = File(context.applicationContext.noBackupFilesDir, FILE_NAME)
        if (!file.isFile) return null
        return try {
            val payload = file.readBytes()
            val ivLength = payload[0].toInt() and 0xff
            if (ivLength <= 0 || payload.size <= 1 + ivLength) return null
            val iv = payload.copyOfRange(1, 1 + ivLength)
            val ciphertext = payload.copyOfRange(1 + ivLength, payload.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            val json = JSONObject(String(cipher.doFinal(ciphertext), Charsets.UTF_8))
            val token = json.optString("token").trim()
            val chatId = json.optString("chat_id").trim()
            if (token.isEmpty() || chatId.isEmpty()) null else Config(token, chatId)
        } catch (_: Exception) {
            null
        }
    }

    fun saveConfig(context: Context, token: String, chatId: String): Boolean {
        return try {
            val newConfig = Config(token.trim(), chatId.trim())
            val previous = loadConfig(context)
            val json = JSONObject().put("token", newConfig.token).put("chat_id", newConfig.chatId).toString()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(json.toByteArray(Charsets.UTF_8))
            val directory = context.applicationContext.noBackupFilesDir
            val destination = File(directory, FILE_NAME)
            val temporary = File(directory, "$FILE_NAME.tmp")
            temporary.outputStream().use { output ->
                output.write(iv.size)
                output.write(iv)
                output.write(ciphertext)
            }
            if (destination.exists()) destination.delete()
            val saved = temporary.renameTo(destination)
            if (saved && previous != newConfig) {
                context.applicationContext.getSharedPreferences(POLL_PREFS, Context.MODE_PRIVATE).edit().clear().apply()
            }
            saved
        } catch (_: Exception) {
            false
        }
    }

    fun clearConfig(context: Context) {
        val file = File(context.applicationContext.noBackupFilesDir, FILE_NAME)
        if (file.exists()) file.delete()
        context.applicationContext.getSharedPreferences(POLL_PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }

    fun isConfigured(context: Context): Boolean = loadConfig(context) != null

    @Volatile private var polling = false
    private var pollThread: Thread? = null

    @Synchronized
    fun startCommandPolling(context: Context) {
        val appContext = context.applicationContext
        if (polling && pollThread?.isAlive == true) return
        polling = true
        pollThread = Thread({ pollLoop(appContext) }, "telegram-feedback-poll").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun stopCommandPolling() {
        polling = false
        pollThread?.interrupt()
        pollThread = null
    }

    private fun pollLoop(appContext: Context) {
        val prefs = appContext.getSharedPreferences(POLL_PREFS, Context.MODE_PRIVATE)
        var offset = prefs.getLong("offset", -1L)
        var initialized = prefs.getBoolean("initialized", false)
        var loggedBot: String? = null
        try {
            while (polling) {
                val config = loadConfig(appContext)
                if (config == null) {
                    try {
                        Thread.sleep(2_000L)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }
                if (loggedBot != config.token) {
                    loggedBot = config.token
                    logBotIdentity(config)
                }
                var backoffMs = 0L
                try {
                    val base = "https://api.telegram.org/bot${config.token}/getUpdates?timeout=25"
                    val url = if (initialized && offset >= 0L) "$base&offset=$offset" else base
                    val request = Request.Builder().url(url).build()
                    client.newCall(request).execute().use { response ->
                        val text = response.body?.string().orEmpty()
                        val json = runCatching { JSONObject(text) }.getOrNull()
                        if (json == null || !json.optBoolean("ok")) {
                            Log.w(LOG_TAG, "getUpdates failed: HTTP ${response.code}")
                            backoffMs = if (response.code == 409) 5_000L else 2_500L
                            return@use
                        }
                        val updates = json.optJSONArray("result") ?: JSONArray()
                        if (!initialized) {
                            for (i in 0 until updates.length()) {
                                val updateId = updates.optJSONObject(i)?.optLong("update_id", -1L) ?: -1L
                                if (updateId >= 0L) offset = updateId + 1L
                            }
                            initialized = true
                        } else {
                            for (i in 0 until updates.length()) {
                                val update = updates.optJSONObject(i) ?: continue
                                val updateId = update.optLong("update_id", -1L)
                                runCatching { handleFeedbackUpdate(appContext, config, update) }
                                    .onFailure { Log.w(LOG_TAG, "handleFeedbackUpdate failed: ${it.message}") }
                                if (updateId >= 0L) offset = updateId + 1L
                            }
                        }
                        prefs.edit().putLong("offset", offset).putBoolean("initialized", initialized).apply()
                    }
                } catch (error: Exception) {
                    if (!polling) break
                    Log.w(LOG_TAG, "getUpdates loop failed: ${error.javaClass.simpleName}")
                    backoffMs = 2_000L
                }
                if (backoffMs > 0L && polling) {
                    try {
                        Thread.sleep(backoffMs)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        } finally {
            polling = false
        }
    }

    private fun logBotIdentity(config: Config) {
        try {
            val request = Request.Builder().url("https://api.telegram.org/bot${config.token}/getMe").build()
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                val result = runCatching { JSONObject(body).optJSONObject("result") }.getOrNull()
                if (result != null) {
                    Log.i(LOG_TAG, "Telegram camera bot: @${result.optString("username")} id=${result.optLong("id")}")
                } else {
                    Log.w(LOG_TAG, "getMe failed: HTTP ${response.code}")
                }
            }
        } catch (error: Exception) {
            Log.w(LOG_TAG, "getMe failed: ${error.javaClass.simpleName}")
        }
    }

    private fun handleFeedbackUpdate(appContext: Context, config: Config, update: JSONObject) {
        val callback = update.optJSONObject("callback_query")
        if (callback != null) {
            val msgObj = callback.optJSONObject("message")
            val chatId = msgObj?.optJSONObject("chat")?.optString("id").orEmpty()
            if (chatId != config.chatId) return
            val messageId = msgObj?.optLong("message_id", -1L) ?: -1L
            val isPhotoMsg = msgObj?.optJSONArray("photo") != null
            val callbackId = callback.optString("id")
            val parsed = parseCallback(callback.optString("data")) ?: return
            when (parsed) {
                is BotCallback.SessionAction -> handleSessionCallback(appContext, callbackId, messageId, isPhotoMsg, parsed)
                is BotCallback.AlertAction -> handleAlertCallback(appContext, callbackId, messageId, parsed)
                is BotCallback.RosterView -> {
                    val store = FaceIdentityRecognizer.sharedStore(appContext)
                    val (text, kb) = buildFacesRosterMessage(store, parsed.sort, parsed.filter)
                    answerCallback(appContext, callbackId, "Sorted by ${parsed.sort.label}")
                    if (!isPhotoMsg && messageId > 0L) {
                        editMessageText(appContext, messageId, text, kb)
                    } else {
                        sendTextWithMarkup(appContext, text, kb)
                    }
                }
                is BotCallback.ProfileAction -> handleProfileCallback(appContext, callbackId, messageId, isPhotoMsg, parsed)
            }
            return
        }

        val message = update.optJSONObject("message") ?: return
        val chatId = message.optJSONObject("chat")?.optString("id").orEmpty()
        if (chatId != config.chatId) return
        val rawText = message.optString("text").trim()
        if (rawText.isEmpty()) return

        if (rawText.startsWith("/")) {
            handleSlashCommand(appContext, rawText, message)
            return
        }
        handleTextReply(appContext, rawText, message)
    }

    private fun handleSessionCallback(
        appContext: Context,
        callbackId: String,
        messageId: Long,
        isPhotoMsg: Boolean,
        cb: BotCallback.SessionAction,
    ) {
        val store = FaceIdentityRecognizer.sharedStore(appContext)
        val session = sessionsById[cb.sessionId]
        if (session == null) {
            answerCallback(appContext, callbackId, "⚠️ This photo session expired; send /photo or /faces")
            if (messageId > 0L) editReplyMarkup(appContext, messageId, emptyKeyboard())
            return
        }
        val slot = session.slots.firstOrNull { it.index == cb.faceIndex }

        when (cb.code) {
            "hb" -> {
                session.selectedIndex = 0
                session.assignPickerIndex = 0
                answerCallback(appContext, callbackId, "Select a face (#1..#${session.slots.size})")
                refreshSessionMessage(appContext, store, session, messageId, isPhotoMsg)
            }
            "sl" -> {
                if (slot == null) {
                    answerCallback(appContext, callbackId, "⚠️ Face not found")
                    return
                }
                session.selectedIndex = slot.index
                session.assignPickerIndex = 0
                answerCallback(appContext, callbackId, "Selected Face #${slot.index}")
                refreshSessionMessage(appContext, store, session, messageId, isPhotoMsg)
            }
            "pk" -> {
                if (slot == null) return
                val others = store.listProfiles(FaceSortMode.RECENT).filter { !it.isOwner }
                if (others.isEmpty()) {
                    answerCallback(appContext, callbackId, "No saved faces yet; tap Trusted/Known/Watch first")
                    return
                }
                session.selectedIndex = slot.index
                session.assignPickerIndex = slot.index
                answerCallback(appContext, callbackId, "Assign Face #${slot.index} to saved person")
                refreshSessionMessage(appContext, store, session, messageId, isPhotoMsg)
            }
            "cr" -> {
                val withCrops = session.slots.filter {
                    it.cropJpeg != null && it.cropJpeg.isNotEmpty() && it.hasAnyAction
                }
                if (withCrops.isEmpty()) {
                    answerCallback(appContext, callbackId, "No classifiable face crops in this photo")
                    return
                }
                session.cropsSent = true
                answerCallback(appContext, callbackId, "Sending ${withCrops.size} zoomed face cards...")
                refreshSessionMessage(appContext, store, session, messageId, isPhotoMsg)
                for (faceSlot in withCrops) {
                    sendSingleFaceCropCard(appContext, store, session, faceSlot)
                }
            }
            "dn" -> {
                answerCallback(appContext, callbackId, "✅ Done")
                if (messageId > 0L) editReplyMarkup(appContext, messageId, emptyKeyboard())
            }
            "rn" -> {
                val pid = cb.profileId ?: slot?.autoNamedProfileId ?: slot?.profileId
                val summary = pid?.let { store.getProfile(it) }
                if (summary == null) {
                    answerCallback(appContext, callbackId, "⚠️ Save this face first before renaming")
                    return
                }
                pendingRenameProfileId = summary.id
                pendingRenameSessionId = session.sessionId
                pendingRenameMessageId = messageId
                answerCallback(appContext, callbackId, "Reply with new name")
                val faceTag = if (slot != null) " (Face #${slot.index})" else ""
                sendText(appContext, "✏️ Reply with the name for ${summary.name}$faceTag (${summary.id}), or /cancel:")
            }
            "da" -> {
                for (s in session.slots) {
                    if (s.resolvedState == null && s.category == null) {
                        PendingFaceVariants.markDismissed(s.frameId, s.trackId)
                        s.resolvedState = "ignored"
                    }
                }
                session.selectedIndex = 0
                session.assignPickerIndex = 0
                answerCallback(appContext, callbackId, "🙈 Ignored unmatched faces")
                if (messageId > 0L) {
                    val caption = buildSessionCaption(session)
                    if (isPhotoMsg) editMessageCaption(appContext, messageId, caption, emptyKeyboard())
                    else editMessageText(appContext, messageId, caption, emptyKeyboard())
                }
            }
            "mt" -> {
                if (slot == null) return
                val pid = cb.profileId ?: slot.profileId
                val updated = pid?.let { store.reclassify(it, FaceCategory.TRUSTED) }
                if (updated != null) {
                    PendingFaceVariants.markApproved(slot.frameId, slot.trackId)
                    slot.profileId = updated.id
                    slot.name = updated.name
                    slot.category = updated.category
                    slot.resolvedState = "saved"
                    session.selectedIndex = if (session.slots.size > 1) 0 else 1
                    session.assignPickerIndex = 0
                    answerCallback(appContext, callbackId, "✅ #${slot.index} ${updated.name} -> Trusted")
                    refreshSessionMessage(appContext, store, session, messageId, isPhotoMsg)
                } else {
                    answerCallback(appContext, callbackId, "⚠️ Profile not found")
                }
            }
            "dm" -> {
                if (slot == null) return
                PendingFaceVariants.markDismissed(slot.frameId, slot.trackId)
                slot.resolvedState = "ignored"
                session.assignPickerIndex = 0
                if (session.slots.size == 1) {
                    answerCallback(appContext, callbackId, "🙈 Marked Face #1 as false alert")
                    if (messageId > 0L) {
                        val caption = buildSessionCaption(session)
                        if (isPhotoMsg) editMessageCaption(appContext, messageId, caption, emptyKeyboard())
                        else editMessageText(appContext, messageId, caption, emptyKeyboard())
                    }
                } else {
                    session.selectedIndex = 0
                    answerCallback(appContext, callbackId, "🙈 Ignored Face #${slot.index}")
                    refreshSessionMessage(appContext, store, session, messageId, isPhotoMsg)
                }
            }
            "me", "tr", "kn", "wa", "as" -> {
                if (slot == null) return
                val action = when (cb.code) {
                    "me" -> "approve"
                    "tr" -> "trusted"
                    "kn" -> "known"
                    "wa" -> "watch"
                    else -> "assign"
                }
                val (ok, detail) = applyFaceFeedback(
                    appContext = appContext,
                    action = action,
                    target = slot.toAlertTarget(),
                    targetProfileId = cb.profileId,
                )
                val ack = feedbackAck(ok, "Face #${slot.index}: $detail")
                answerCallback(appContext, callbackId, ack.take(190))
                if (ok) {
                    val savedId = when {
                        action == "approve" -> FaceProfileStore.OWNER_ID
                        !cb.profileId.isNullOrBlank() -> cb.profileId
                        else -> PendingFaceVariants.lastSavedProfileId
                    }
                    val summary = savedId?.let { store.getProfile(it) }
                    if (summary != null) {
                        slot.profileId = summary.id
                        slot.name = summary.name
                        slot.category = summary.category
                        slot.resolvedState = "saved"
                        if (!summary.isOwner && summary.name.matches(Regex("^(Trusted|Known|Watch) #\\d+$"))) {
                            slot.autoNamedProfileId = summary.id
                        } else {
                            slot.autoNamedProfileId = null
                        }
                    } else {
                        slot.resolvedState = "saved"
                    }
                    session.assignPickerIndex = 0
                    session.selectedIndex = if (session.slots.size > 1) 0 else 1
                    refreshSessionMessage(appContext, store, session, messageId, isPhotoMsg)
                }
            }
        }
    }

    private fun sendSingleFaceCropCard(
        appContext: Context,
        store: FaceProfileStore,
        parentSession: PhotoFaceSession,
        slot: MutableFaceSlot,
    ) {
        val crop = slot.cropJpeg ?: return
        val subSessionId = newSessionId()
        val subSlot = MutableFaceSlot(
            index = slot.index,
            frameId = slot.frameId,
            trackId = slot.trackId,
            profileId = slot.profileId,
            name = slot.name,
            category = slot.category,
            similarity = slot.similarity,
            isBodyOnly = slot.isBodyOnly,
            canSaveTemplate = slot.canSaveTemplate,
            cropJpeg = null,
            resolvedState = slot.resolvedState,
            autoNamedProfileId = slot.autoNamedProfileId,
        )
        val subSession = PhotoFaceSession(
            sessionId = subSessionId,
            headerTitle = "Close-up • Face #${slot.index} from ${parentSession.headerTitle.substringAfter("• ").take(36)}",
            workstationLine = null,
            slots = listOf(subSlot),
            selectedIndex = slot.index,
        )
        registerSession(subSession)
        val caption = buildSessionCaption(subSession)
        val markup = buildSessionKeyboard(store, subSession)
        sendPhotoInternal(appContext, crop, caption, markup, subSlot.toAlertTarget(), subSessionId, null)
    }

    private fun refreshSessionMessage(
        appContext: Context,
        store: FaceProfileStore,
        session: PhotoFaceSession,
        messageId: Long,
        isPhotoMsg: Boolean,
    ) {
        if (messageId <= 0L) return
        val caption = buildSessionCaption(session)
        val kb = buildSessionKeyboard(store, session)
        if (isPhotoMsg) {
            editMessageCaption(appContext, messageId, caption, kb)
        } else {
            editMessageText(appContext, messageId, caption, kb)
        }
    }

    private fun handleAlertCallback(
        appContext: Context,
        callbackId: String,
        messageId: Long,
        cb: BotCallback.AlertAction,
    ) {
        val store = FaceIdentityRecognizer.sharedStore(appContext)
        val storedTarget = if (messageId > 0L) feedbackTargets[messageId] else null
        val target = mergeTargets(cb.target, storedTarget)

        when (cb.code) {
            "pk" -> {
                val others = store.listProfiles(FaceSortMode.RECENT).filter { !it.isOwner }
                if (others.isEmpty()) {
                    answerCallback(appContext, callbackId, "No saved non-owner faces yet; tap Trusted/Known/Watch first")
                    return
                }
                editReplyMarkup(appContext, messageId, assignExistingKeyboard(target, others))
                answerCallback(appContext, callbackId, "Choose a saved person")
            }
            "bk" -> {
                editReplyMarkup(appContext, messageId, feedbackKeyboard(store, target))
                answerCallback(appContext, callbackId, "Back")
            }
            "mt" -> {
                val pid = cb.assignProfileId ?: target.matchedProfileId
                val updated = pid?.let { store.reclassify(it, FaceCategory.TRUSTED) }
                if (updated != null) {
                    PendingFaceVariants.markApproved(target.frameId, target.trackId)
                    val ack = "✅ ${updated.name} is now Trusted (alerts muted)"
                    answerCallback(appContext, callbackId, ack)
                    editReplyMarkup(appContext, messageId, emptyKeyboard())
                    sendText(appContext, ack)
                } else {
                    answerCallback(appContext, callbackId, "⚠️ Could not find profile to reclassify")
                }
            }
            else -> {
                val action = when (cb.code) {
                    "me", "approve" -> "approve"
                    "tr", "trusted" -> "trusted"
                    "kn", "known" -> "known"
                    "wa", "watch" -> "watch"
                    "as", "assign" -> "assign"
                    "dm", "dismiss" -> "dismiss"
                    else -> cb.code
                }
                val (ok, detail) = applyFaceFeedback(appContext, action, target, targetProfileId = cb.assignProfileId)
                val ack = feedbackAck(ok, detail)
                answerCallback(appContext, callbackId, ack.take(190))
                if (ok) {
                    editReplyMarkup(appContext, messageId, emptyKeyboard())
                    if (action in setOf("trusted", "known", "watch", "assign")) {
                        sendText(appContext, ack)
                    }
                }
            }
        }
    }

    private fun handleProfileCallback(
        appContext: Context,
        callbackId: String,
        messageId: Long,
        isPhotoMsg: Boolean,
        cb: BotCallback.ProfileAction,
    ) {
        val store = FaceIdentityRecognizer.sharedStore(appContext)
        when (cb.code) {
            "ls" -> {
                val (text, kb) = buildFacesRosterMessage(store, FaceSortMode.CATEGORY, null)
                answerCallback(appContext, callbackId, "All faces")
                if (!isPhotoMsg && messageId > 0L) {
                    editMessageText(appContext, messageId, text, kb)
                } else {
                    sendTextWithMarkup(appContext, text, kb)
                }
            }
            "vw" -> {
                val summary = store.getProfile(cb.profileId)
                if (summary == null) {
                    answerCallback(appContext, callbackId, "⚠️ Profile not found")
                    return
                }
                answerCallback(appContext, callbackId, summary.name)
                sendProfileCard(appContext, store, summary)
            }
            "tr", "kn", "wa" -> {
                val newCat = when (cb.code) {
                    "tr" -> FaceCategory.TRUSTED
                    "wa" -> FaceCategory.WATCH
                    else -> FaceCategory.KNOWN
                }
                val (_, detail) = FaceIdentityRecognizer.applyManagementAction(
                    context = appContext,
                    action = "reclassify",
                    profileId = cb.profileId,
                    category = newCat,
                )
                val updated = store.getProfile(cb.profileId)
                if (updated == null) {
                    answerCallback(appContext, callbackId, "⚠️ $detail")
                    return
                }
                answerCallback(appContext, callbackId, "✅ ${updated.name} -> ${FaceCategory.label(updated.category)}")
                refreshProfileCardInPlace(appContext, messageId, isPhotoMsg, updated)
            }
            "me" -> {
                val (ok, detail) = FaceIdentityRecognizer.applyManagementAction(
                    context = appContext,
                    action = "merge",
                    profileId = cb.profileId,
                    targetProfileId = FaceProfileStore.OWNER_ID,
                )
                val merged = store.getProfile(FaceProfileStore.OWNER_ID)
                if (!ok || merged == null) {
                    answerCallback(appContext, callbackId, "⚠️ $detail")
                    return
                }
                answerCallback(appContext, callbackId, "✅ Merged into Owner (${merged.variantCount} variants)")
                refreshProfileCardInPlace(appContext, messageId, isPhotoMsg, merged)
            }
            "tm" -> {
                val (ok, detail) = FaceIdentityRecognizer.applyManagementAction(
                    context = appContext,
                    action = "trim",
                    profileId = cb.profileId,
                )
                val trimmed = store.getProfile(cb.profileId)
                if (!ok || trimmed == null) {
                    answerCallback(appContext, callbackId, "⚠️ $detail")
                    return
                }
                answerCallback(appContext, callbackId, "✅ Kept latest variant (1 saved)")
                refreshProfileCardInPlace(appContext, messageId, isPhotoMsg, trimmed)
            }
            "rn" -> {
                val summary = store.getProfile(cb.profileId)
                if (summary == null) {
                    answerCallback(appContext, callbackId, "⚠️ Profile not found")
                    return
                }
                pendingRenameProfileId = summary.id
                pendingRenameSessionId = null
                pendingRenameMessageId = -1L
                answerCallback(appContext, callbackId, "Reply with new name")
                sendText(appContext, "✏️ Send the new name for ${summary.name} (${summary.id}), or /cancel:")
            }
            "dl" -> {
                val existing = store.getProfile(cb.profileId)
                val (ok, _) = FaceIdentityRecognizer.applyManagementAction(
                    context = appContext,
                    action = "delete",
                    profileId = cb.profileId,
                )
                if (!ok || existing == null) {
                    answerCallback(appContext, callbackId, "⚠️ Already deleted")
                    return
                }
                if (pendingRenameProfileId == existing.id) pendingRenameProfileId = null
                answerCallback(appContext, callbackId, "🗑 Deleted ${existing.name}")
                if (isPhotoMsg && messageId > 0L) {
                    editMessageCaption(appContext, messageId, "🗑 Deleted ${existing.name} (${existing.id})", emptyKeyboard())
                } else if (messageId > 0L) {
                    val (text, kb) = buildFacesRosterMessage(store, FaceSortMode.CATEGORY, null)
                    editMessageText(appContext, messageId, "🗑 Deleted ${existing.name}\n\n$text", kb)
                }
            }
        }
    }

    private fun handleSlashCommand(appContext: Context, rawText: String, message: JSONObject) {
        val store = FaceIdentityRecognizer.sharedStore(appContext)
        val tokens = rawText.trim().split(Regex("\\s+"))
        val command = tokens[0].substringBefore('@').lowercase()
        val args = tokens.drop(1)

        when (command) {
            "/cancel" -> {
                pendingRenameProfileId = null
                pendingRenameSessionId = null
                pendingRenameMessageId = -1L
                sendText(appContext, "Cancelled.")
            }
            "/photo" -> {
                PhotoRequests.request(kind = "photo")
                sendText(appContext, "📸 Photo requested (detected faces will be numbered #1, #2 left-to-right)")
            }
            "/status", "/state" -> {
                val facesLine = "Faces: owner=${store.ownerVariantCount()} variants • others=${store.nonOwnerCount()} profiles"
                sendText(appContext, "${LatestMachineStatus.formatStatusMessage()}\n$facesLine")
            }
            "/faces" -> {
                var sort = FaceSortMode.CATEGORY
                var filter: String? = null
                for (arg in args) {
                    val cat = FaceCategory.normalize(arg)
                    if (cat != null) filter = cat else sort = FaceSortMode.parse(arg)
                }
                val (text, kb) = buildFacesRosterMessage(store, sort, filter)
                sendTextWithMarkup(appContext, text, kb)
            }
            "/face" -> {
                val query = args.joinToString(" ").trim()
                if (query.isBlank()) {
                    sendText(appContext, "Usage: /face <id or name> (see /faces)")
                    return
                }
                val summary = store.getProfile(query)
                if (summary == null) {
                    sendText(appContext, "⚠️ No face matching '$query'. Use /faces to list all.")
                } else {
                    sendProfileCard(appContext, store, summary)
                }
            }
            "/name", "/rename" -> {
                if (args.size < 2) {
                    sendText(appContext, "Usage: /name <id or current name> <New Name>")
                    return
                }
                val resolved = resolveIdAndTrailingText(store, args)
                if (resolved == null) {
                    sendText(appContext, "⚠️ Could not find profile to rename. Use /faces to check IDs.")
                } else {
                    val (target, newName) = resolved
                    val (ok, detail) = FaceIdentityRecognizer.applyManagementAction(
                        context = appContext,
                        action = "rename",
                        profileId = target.id,
                        name = newName,
                    )
                    pendingRenameProfileId = null
                    sendText(appContext, feedbackAck(ok, detail))
                }
            }
            "/classify", "/tag" -> {
                if (args.size < 2) {
                    sendText(appContext, "Usage: /classify <id or name> <trusted|known|watch|owner>")
                    return
                }
                val newCategoryRaw = args.last()
                val targetQuery = args.dropLast(1).joinToString(" ")
                val (ok, detail) = FaceIdentityRecognizer.applyManagementAction(
                    context = appContext,
                    action = "reclassify",
                    profileId = targetQuery,
                    category = newCategoryRaw,
                )
                sendText(appContext, feedbackAck(ok, detail))
            }
            "/merge" -> {
                if (args.size < 2) {
                    sendText(appContext, "Usage: /merge <fromId> <intoId|owner>")
                    return
                }
                val (ok, detail) = FaceIdentityRecognizer.applyManagementAction(
                    context = appContext,
                    action = "merge",
                    profileId = args[0],
                    targetProfileId = args.drop(1).joinToString(" "),
                )
                sendText(appContext, feedbackAck(ok, detail))
            }
            "/forget", "/delete" -> {
                val query = args.joinToString(" ").trim()
                if (query.isBlank()) {
                    sendText(appContext, "Usage: /forget <id or name>")
                    return
                }
                val (ok, detail) = FaceIdentityRecognizer.applyManagementAction(
                    context = appContext,
                    action = "delete",
                    profileId = query,
                )
                if (ok) pendingRenameProfileId = null
                sendText(appContext, feedbackAck(ok, detail))
            }
            "/help" -> {
                val replySession = resolveReplySession(message)
                if (replySession != null) {
                    sendText(
                        appContext,
                        "Multi-face photo shortcuts: tap a face number (#1, #2) on the photo, or reply '#2 trusted Siya', '#1 me', '#2 known Rahul', or '#2 ignore'.",
                    )
                }
                sendText(
                    appContext,
                    buildString {
                        appendLine("The Thing • Camera & Multi-Face Commands")
                        appendLine("Multi-face photos number faces #1, #2 left-to-right.")
                        appendLine("Reply '#2 trusted <Name>' or tap Face #2 -> Trusted/Known/Watch.")
                        appendLine()
                        appendLine("/faces [category|recent|frequent|name] [trusted|known|watch] - browse & sort faces")
                        appendLine("/face <id|name> - view face card & buttons")
                        appendLine("/name <id|name> <New Name> - rename a person")
                        appendLine("/classify <id|name> <trusted|known|watch|owner> - change category")
                        appendLine("/merge <fromId> <intoId|owner> - combine two profiles")
                        appendLine("/forget <id|name> - delete a saved face")
                        appendLine("/photo - capture numbered face snapshot now")
                        append("/status - desk & machine status")
                    },
                )
            }
        }
    }

    internal fun parseNumberedReply(rawText: String): NumberedReplyCommand {
        val trimmed = rawText.trim()
        val match = Regex("^#?([1-9])(?:\\s*[:.\\-)]\\s*|\\s+)(.+)$").find(trimmed)
        return if (match != null) {
            NumberedReplyCommand(match.groupValues[1].toIntOrNull(), match.groupValues[2].trim())
        } else {
            NumberedReplyCommand(null, trimmed)
        }
    }

    private fun handleTextReply(appContext: Context, rawText: String, message: JSONObject) {
        val store = FaceIdentityRecognizer.sharedStore(appContext)
        val parsedReply = parseNumberedReply(rawText)
        val bodyText = parsedReply.body
        val lower = bodyText.lowercase()

        val repliedSession = resolveReplySession(message)
        val activeSession = repliedSession ?: latestSessionId?.let { sessionsById[it] }
        val chosenSlot: MutableFaceSlot? = activeSession?.let { session ->
            when {
                parsedReply.faceIndex != null -> session.slots.firstOrNull { it.index == parsedReply.faceIndex }
                session.selectedIndex > 0 -> session.slots.firstOrNull { it.index == session.selectedIndex }
                else -> session.slots.firstOrNull { it.category == null && it.resolvedState == null }
                    ?: session.slots.firstOrNull()
            }
        }

        val repliedAlert = resolveReplyAlertTarget(message)
        val target = chosenSlot?.toAlertTarget() ?: repliedAlert ?: latestFeedbackTarget
        val slotPrefix = chosenSlot?.let { "Face #${it.index}: " } ?: ""

        if (parsedReply.faceIndex != null && activeSession != null && chosenSlot == null) {
            sendText(appContext, "⚠️ Face #${parsedReply.faceIndex} is not in that photo (valid: #1..#${activeSession.slots.size}).")
            return
        }

        // 1. Direct owner / false-alert phrases (supports "#2 me" or "#2 ignore" too)
        if (lower in approveTexts) {
            val t = target ?: return
            val (ok, detail) = applyFaceFeedback(appContext, "approve", t)
            if (ok && chosenSlot != null) {
                val ownerSummary = store.getProfile(FaceProfileStore.OWNER_ID)
                chosenSlot.profileId = FaceProfileStore.OWNER_ID
                chosenSlot.name = ownerSummary?.name ?: "Owner"
                chosenSlot.category = FaceCategory.OWNER
                chosenSlot.resolvedState = "saved"
            }
            sendText(appContext, feedbackAck(ok, "$slotPrefix$detail"))
            return
        }
        if (lower in dismissTexts) {
            val t = target ?: return
            val (ok, detail) = applyFaceFeedback(appContext, "dismiss", t)
            if (ok && chosenSlot != null) chosenSlot.resolvedState = "ignored"
            sendText(appContext, feedbackAck(ok, "$slotPrefix$detail"))
            return
        }

        // 2. Category + optional name: "#2 trusted Siya", "known Rahul", "#1 watch Stranger"
        val firstWord = lower.substringBefore(' ').trim()
        val restText = bodyText.substringAfter(' ', "").trim()
        val directCat = when (firstWord) {
            "trusted", "trust", "family", "safe" -> FaceCategory.TRUSTED
            "known", "friend", "visitor", "guest" -> FaceCategory.KNOWN
            "watch", "watchlist", "flag" -> FaceCategory.WATCH
            else -> null
        }
        if (directCat != null && target != null) {
            if (chosenSlot != null && !chosenSlot.canSaveTemplate) {
                sendText(
                    appContext,
                    "⚠️ Face #${chosenSlot.index} landmarks are too small or angled in that photo to save a clean profile. Wait for a closer view.",
                )
                return
            }
            val (ok, detail) = applyFaceFeedback(
                appContext = appContext,
                action = directCat,
                target = target,
                name = restText.takeIf { it.isNotBlank() },
            )
            if (ok && chosenSlot != null) {
                val saved = PendingFaceVariants.lastSavedProfileId?.let { store.getProfile(it) }
                if (saved != null) {
                    chosenSlot.profileId = saved.id
                    chosenSlot.name = saved.name
                    chosenSlot.category = saved.category
                    chosenSlot.resolvedState = "saved"
                }
            }
            sendText(appContext, feedbackAck(ok, "$slotPrefix$detail"))
            return
        }

        // 3. "name <New Name>"
        if (firstWord == "name" && restText.isNotBlank()) {
            val pid = chosenSlot?.profileId ?: pendingRenameProfileId ?: PendingFaceVariants.lastSavedProfileId
            if (pid != null) {
                val (ok, detail) = FaceIdentityRecognizer.applyManagementAction(
                    context = appContext,
                    action = "rename",
                    profileId = pid,
                    name = restText,
                )
                clearPendingRenameAndRefreshIfNeeded(appContext, store, pid)
                sendText(appContext, feedbackAck(ok, detail))
                return
            }
        }

        // 4. Interactive rename prompt response
        val renamePid = pendingRenameProfileId ?: if (repliedAlert == null && repliedSession == null && rawText.length <= 28 && !rawText.contains('/')) {
            PendingFaceVariants.lastSavedProfileId?.takeIf { id ->
                val p = store.getProfile(id)
                p != null && !p.isOwner && p.name.matches(Regex("^(Trusted|Known|Watch) #\\d+$"))
            }
        } else null
        if (renamePid != null) {
            val (ok, detail) = FaceIdentityRecognizer.applyManagementAction(
                context = appContext,
                action = "rename",
                profileId = renamePid,
                name = rawText,
            )
            if (PendingFaceVariants.lastSavedProfileId == renamePid) {
                PendingFaceVariants.lastSavedProfileId = null
            }
            clearPendingRenameAndRefreshIfNeeded(appContext, store, renamePid)
            sendText(appContext, feedbackAck(ok, detail))
        }
    }

    private fun clearPendingRenameAndRefreshIfNeeded(
        appContext: Context,
        store: FaceProfileStore,
        renamedProfileId: String,
    ) {
        val sid = pendingRenameSessionId
        val mid = pendingRenameMessageId
        pendingRenameProfileId = null
        pendingRenameSessionId = null
        pendingRenameMessageId = -1L
        if (!sid.isNullOrBlank() && mid > 0L) {
            val session = sessionsById[sid] ?: return
            val summary = store.getProfile(renamedProfileId) ?: return
            for (slot in session.slots) {
                if (slot.profileId == renamedProfileId || slot.autoNamedProfileId == renamedProfileId) {
                    slot.name = summary.name
                    slot.category = summary.category
                    slot.autoNamedProfileId = null
                }
            }
            refreshSessionMessage(appContext, store, session, mid, isPhotoMsg = true)
        }
    }

    private fun resolveReplyAlertTarget(message: JSONObject): AlertTarget? {
        val replyId = message.optJSONObject("reply_to_message")?.optLong("message_id", -1L) ?: -1L
        return if (replyId > 0L) feedbackTargets[replyId] else null
    }

    private fun resolveReplySession(message: JSONObject): PhotoFaceSession? {
        val replyId = message.optJSONObject("reply_to_message")?.optLong("message_id", -1L) ?: -1L
        if (replyId <= 0L) return null
        val sid = messageToSessionId[replyId] ?: return null
        return sessionsById[sid]
    }

    private fun resolveIdAndTrailingText(
        store: FaceProfileStore,
        args: List<String>,
    ): Pair<FaceProfileSummary, String>? {
        for (split in 1 until args.size) {
            val candidateQuery = args.subList(0, split).joinToString(" ")
            val profile = store.getProfile(candidateQuery)
            if (profile != null) {
                val trailing = args.subList(split, args.size).joinToString(" ").trim()
                if (trailing.isNotBlank()) return Pair(profile, trailing)
            }
        }
        return null
    }

    private fun mergeTargets(primary: AlertTarget, fallback: AlertTarget?): AlertTarget {
        if (fallback == null) return primary
        return AlertTarget(
            frameId = primary.frameId ?: fallback.frameId,
            trackId = primary.trackId ?: fallback.trackId,
            matchedProfileId = primary.matchedProfileId ?: fallback.matchedProfileId,
            matchedName = primary.matchedName ?: fallback.matchedName,
            matchedCategory = primary.matchedCategory ?: fallback.matchedCategory,
            canSaveTemplate = primary.canSaveTemplate && fallback.canSaveTemplate,
        )
    }

    private fun newSessionId(): String =
        "s" + UUID.randomUUID().toString().replace("-", "").take(6)

    @Synchronized
    private fun registerSession(session: PhotoFaceSession) {
        sessionsById[session.sessionId] = session
        sessionOrder.addLast(session.sessionId)
        latestSessionId = session.sessionId
        while (sessionOrder.size > 40) {
            val oldest = sessionOrder.removeFirst()
            sessionsById.remove(oldest)
        }
    }

    fun sendPhoto(
        context: Context,
        jpeg: ByteArray,
        caption: String,
        target: AlertTarget? = null,
        onResult: ((Boolean, String?) -> Unit)? = null,
    ) {
        val slots = if (target != null) {
            listOf(
                AlertFaceSlot(
                    index = 1,
                    frameId = target.frameId,
                    trackId = target.trackId,
                    matchedProfileId = target.matchedProfileId,
                    matchedName = target.matchedName,
                    matchedCategory = target.matchedCategory,
                    canSaveTemplate = target.canSaveTemplate,
                ),
            )
        } else emptyList()
        sendMultiFacePhoto(
            context = context,
            jpeg = jpeg,
            headerTitle = caption.lineSequence().firstOrNull().orEmpty().ifBlank { caption },
            fullFallbackCaption = caption,
            faces = slots,
            primaryTarget = target,
            onResult = onResult,
        )
    }

    fun sendMultiFacePhoto(
        context: Context,
        jpeg: ByteArray,
        headerTitle: String,
        fullFallbackCaption: String = headerTitle,
        faces: List<AlertFaceSlot>,
        primaryTarget: AlertTarget? = null,
        onResult: ((Boolean, String?) -> Unit)? = null,
    ) {
        val appContext = context.applicationContext
        val store = FaceIdentityRecognizer.sharedStore(appContext)
        if (faces.isEmpty()) {
            sendPhotoInternal(appContext, jpeg, fullFallbackCaption, null, primaryTarget, null, onResult)
            return
        }
        val mutableSlots = faces.mapIndexed { idx, slot ->
            MutableFaceSlot(
                index = if (slot.index > 0) slot.index else idx + 1,
                frameId = slot.frameId,
                trackId = slot.trackId,
                profileId = slot.matchedProfileId,
                name = slot.matchedName,
                category = slot.matchedCategory,
                similarity = slot.similarity,
                isBodyOnly = slot.isBodyOnly,
                canSaveTemplate = slot.canSaveTemplate,
                cropJpeg = slot.cropJpeg,
            )
        }
        val session = PhotoFaceSession(
            sessionId = newSessionId(),
            headerTitle = headerTitle,
            workstationLine = LatestMachineStatus.compactWorkstationLine(),
            slots = mutableSlots,
            selectedIndex = if (mutableSlots.size == 1) mutableSlots[0].index else 0,
        )
        registerSession(session)
        val builtCaption = buildSessionCaption(session)
        val markup = buildSessionKeyboard(store, session)
        val fallbackTarget = primaryTarget ?: mutableSlots
            .firstOrNull { it.category == null }?.toAlertTarget()
            ?: mutableSlots.first().toAlertTarget()
        sendPhotoInternal(appContext, jpeg, builtCaption, markup, fallbackTarget, session.sessionId, onResult)
    }

    internal fun buildSessionCaption(session: PhotoFaceSession): String {
        return buildString {
            appendLine(session.headerTitle)
            session.workstationLine?.let { appendLine(it) }
            appendLine()
            if (session.slots.size == 1) {
                val slot = session.slots[0]
                appendLine(slot.summaryLine())
                if (slot.resolvedState == null && slot.category == null && !slot.isBodyOnly) {
                    if (slot.canCategorizeNew) {
                        append("Classify Face #1 below, or reply 'trusted <Name>' / 'known <Name>':")
                    } else {
                        append("Landmarks are too small or angled to save this face.")
                    }
                }
            } else {
                appendLine("Faces (left -> right):")
                session.slots.forEach { slot -> appendLine(slot.summaryLine()) }
                val anyClassifiable = session.slots.any {
                    it.resolvedState == null && (it.canCategorizeNew || !it.profileId.isNullOrBlank())
                }
                if (session.selectedIndex > 0) {
                    val focused = session.slots.firstOrNull { it.index == session.selectedIndex }
                    appendLine()
                    when {
                        focused == null -> {}
                        focused.canCategorizeNew ->
                            append("🎯 Selected Face #${focused.index} - choose category below (or reply '#${focused.index} trusted <Name>'):")
                        !focused.profileId.isNullOrBlank() ->
                            append("Selected Face #${focused.index}:")
                        else ->
                            append("Face #${focused.index} landmarks are too small/angled to save as a profile:")
                    }
                } else if (anyClassifiable) {
                    appendLine()
                    append("Tap a face number below to classify it (or reply '#2 trusted <Name>'):")
                }
            }
        }.trim().take(1000)
    }

    internal fun buildSessionKeyboard(store: FaceProfileStore, session: PhotoFaceSession): String {
        val rows = JSONArray()
        val sid = session.sessionId
        val hasOthers = store.nonOwnerCount() > 0

        // Existing-profile picker sub-view for a specific face slot
        if (session.assignPickerIndex > 0) {
            val slot = session.slots.firstOrNull { it.index == session.assignPickerIndex }
            if (slot != null) {
                val others = store.listProfiles(FaceSortMode.RECENT).filter { !it.isOwner }
                for (chunk in others.take(6).chunked(2)) {
                    val r = JSONArray()
                    for (p in chunk) {
                        r.put(btn("${FaceCategory.badge(p.category)} ${p.name.take(14)}", encodeSessionCallback(sid, slot.index, "as", p.id)))
                    }
                    rows.put(r)
                }
                rows.put(
                    JSONArray()
                        .put(btn("👑 #${slot.index} is Me", encodeSessionCallback(sid, slot.index, "me")))
                        .put(btn("⬅️ Back", encodeSessionCallback(sid, slot.index, "sl"))),
                )
                return JSONObject().put("inline_keyboard", rows).toString()
            }
        }

        // Single-face direct view
        if (session.slots.size == 1) {
            val slot = session.slots[0]
            if (!slot.hasAnyAction) {
                return emptyKeyboard()
            }
            if (slot.resolvedState == "saved") {
                val row = JSONArray()
                if (slot.profileId != null && slot.profileId != FaceProfileStore.OWNER_ID) {
                    row.put(btn("✏️ Rename ${(slot.name ?: "Face").take(14)}", encodeSessionCallback(sid, slot.index, "rn", slot.profileId)))
                }
                row.put(btn("✅ Done", encodeSessionCallback(sid, slot.index, "dn")))
                rows.put(row)
                return JSONObject().put("inline_keyboard", rows).toString()
            }
            appendFaceActionRows(rows, sid, slot, hasOthers, multiFace = false)
            return JSONObject().put("inline_keyboard", rows).toString()
        }

        val actionableSlots = session.slots.filter { it.hasAnyAction }
        if (actionableSlots.isEmpty()) {
            return emptyKeyboard()
        }

        // Multi-face: Hub Mode vs Focused Face #K Mode
        val focused = if (session.selectedIndex > 0) {
            session.slots.firstOrNull { it.index == session.selectedIndex && it.hasAnyAction }
        } else null

        if (focused != null) {
            rows.put(
                JSONArray().put(
                    btn(
                        "⬅️ All Faces (#1..#${session.slots.size}) • Face #${focused.index}",
                        encodeSessionCallback(sid, 0, "hb"),
                    ),
                ),
            )
            appendFaceActionRows(rows, sid, focused, hasOthers, multiFace = true)
        } else {
            for (chunk in actionableSlots.chunked(2)) {
                val row = JSONArray()
                for (slot in chunk) {
                    row.put(btn(slot.shortButtonLabel(), encodeSessionCallback(sid, slot.index, "sl")))
                }
                rows.put(row)
            }
            val autoNamed = session.slots.filter { !it.autoNamedProfileId.isNullOrBlank() }
            if (autoNamed.isNotEmpty()) {
                val renameRow = JSONArray()
                for (slot in autoNamed.take(2)) {
                    renameRow.put(btn("✏️ Name #${slot.index}", encodeSessionCallback(sid, slot.index, "rn", slot.autoNamedProfileId)))
                }
                rows.put(renameRow)
            }
            val utilRow = JSONArray()
            val hasCrops = !session.cropsSent && actionableSlots.any { it.cropJpeg != null && it.cropJpeg.isNotEmpty() }
            if (hasCrops) {
                utilRow.put(btn("🔍 Zoom Face Crops", encodeSessionCallback(sid, 0, "cr")))
            }
            val hasUnresolvedTrack = actionableSlots.any {
                it.resolvedState == null && it.category == null && !it.trackId.isNullOrBlank()
            }
            if (hasUnresolvedTrack) {
                utilRow.put(btn("🙈 Ignore Unknown", encodeSessionCallback(sid, 0, "da")))
            }
            utilRow.put(btn("✅ Done", encodeSessionCallback(sid, 0, "dn")))
            rows.put(utilRow)
        }

        return JSONObject().put("inline_keyboard", rows).toString()
    }

    private fun appendFaceActionRows(
        rows: JSONArray,
        sid: String,
        slot: MutableFaceSlot,
        hasOthers: Boolean,
        multiFace: Boolean,
    ) {
        val tag = if (multiFace) "#${slot.index} " else ""
        if (!slot.profileId.isNullOrBlank()) {
            val pid = slot.profileId
            val row1 = JSONArray()
            if (slot.canCategorizeNew) {
                row1.put(btn("➕ ${tag}Add Sample", encodeSessionCallback(sid, slot.index, "as", pid)))
            }
            if (slot.category != FaceCategory.TRUSTED && slot.category != FaceCategory.OWNER) {
                row1.put(btn("💚 ${tag}Trusted", encodeSessionCallback(sid, slot.index, "mt", pid)))
            }
            if (pid != FaceProfileStore.OWNER_ID) {
                row1.put(btn("✏️ Name", encodeSessionCallback(sid, slot.index, "rn", pid)))
            }
            if (row1.length() > 0) rows.put(row1)

            val row2 = JSONArray()
            if (slot.canCategorizeNew) {
                row2.put(btn("👑 ${tag}is Me", encodeSessionCallback(sid, slot.index, "me")))
                if (hasOthers) {
                    row2.put(btn("🔀 Reassign…", encodeSessionCallback(sid, slot.index, "pk")))
                }
            }
            if (!slot.trackId.isNullOrBlank()) {
                row2.put(btn("🙈 False", encodeSessionCallback(sid, slot.index, "dm")))
            }
            if (row2.length() > 0) rows.put(row2)
        } else if (slot.canCategorizeNew) {
            rows.put(
                JSONArray()
                    .put(btn("👑 ${tag}It's Me", encodeSessionCallback(sid, slot.index, "me")))
                    .put(btn("💚 ${tag}Trusted", encodeSessionCallback(sid, slot.index, "tr")))
                    .put(btn("👤 ${tag}Known", encodeSessionCallback(sid, slot.index, "kn"))),
            )
            val row2 = JSONArray()
                .put(btn("🚨 ${tag}Watch", encodeSessionCallback(sid, slot.index, "wa")))
            if (hasOthers) {
                row2.put(btn("📂 ${tag}Existing…", encodeSessionCallback(sid, slot.index, "pk")))
            }
            row2.put(btn("🙈 Ignore", encodeSessionCallback(sid, slot.index, "dm")))
            rows.put(row2)
        } else if (!slot.trackId.isNullOrBlank()) {
            // Landmarks too small/angled to save a profile, only offer alert-muting actions.
            rows.put(
                JSONArray()
                    .put(btn("👑 ${tag}Mute (Me)", encodeSessionCallback(sid, slot.index, "me")))
                    .put(btn("🙈 Ignore", encodeSessionCallback(sid, slot.index, "dm"))),
            )
        }
    }

    private fun sendPhotoInternal(
        appContext: Context,
        jpeg: ByteArray,
        caption: String,
        replyMarkup: String?,
        target: AlertTarget? = null,
        sessionId: String? = null,
        onResult: ((Boolean, String?) -> Unit)? = null,
    ) {
        val config = loadConfig(appContext)
        if (config == null) {
            deliver(onResult, false, "Telegram is not configured")
            return
        }
        executor.execute {
            val maxAttempts = if (target != null || sessionId != null) 3 else 1
            var lastError: String? = null
            for (attempt in 1..maxAttempts) {
                try {
                    val builder = MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart("chat_id", config.chatId)
                        .addFormDataPart("caption", caption.take(1000))
                        .addFormDataPart("photo", "guard.jpg", jpeg.toRequestBody("image/jpeg".toMediaType()))
                    if (!replyMarkup.isNullOrBlank()) builder.addFormDataPart("reply_markup", replyMarkup)
                    val request = Request.Builder()
                        .url("https://api.telegram.org/bot${config.token}/sendPhoto")
                        .post(builder.build())
                        .build()
                    client.newCall(request).execute().use { response ->
                        val text = response.body?.string().orEmpty()
                        val ok = response.isSuccessful && runCatching { JSONObject(text).optBoolean("ok") }.getOrDefault(false)
                        val error = if (ok) null else runCatching { JSONObject(text).optString("description") }.getOrNull()?.takeIf { it.isNotBlank() } ?: "HTTP ${response.code}"
                        if (ok) {
                            val msgId = runCatching {
                                JSONObject(text).optJSONObject("result")?.optLong("message_id", -1L)
                            }.getOrNull()?.takeIf { it > 0L }
                            if (msgId != null) {
                                if (target != null) {
                                    feedbackTargets[msgId] = target
                                    latestFeedbackTarget = target
                                    while (feedbackTargets.size > 50) {
                                        feedbackTargets.keys.firstOrNull()?.let { feedbackTargets.remove(it) } ?: break
                                    }
                                }
                                if (!sessionId.isNullOrBlank()) {
                                    messageToSessionId[msgId] = sessionId
                                    while (messageToSessionId.size > 60) {
                                        messageToSessionId.keys.firstOrNull()?.let { messageToSessionId.remove(it) } ?: break
                                    }
                                }
                            }
                            deliver(onResult, true, null)
                            return@execute
                        }
                        lastError = error
                        Log.w(LOG_TAG, "sendPhoto attempt $attempt/$maxAttempts failed: $error")
                    }
                } catch (error: Exception) {
                    lastError = describeError(error, config.token)
                    Log.w(LOG_TAG, "sendPhoto attempt $attempt/$maxAttempts failed: $lastError")
                }
                if (attempt < maxAttempts) {
                    try {
                        Thread.sleep(attempt * 2_000L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
            deliver(onResult, false, lastError ?: "sendPhoto failed")
        }
    }

    internal fun buildFacesRosterMessage(
        store: FaceProfileStore,
        sort: FaceSortMode,
        categoryFilter: String?,
    ): Pair<String, String> {
        val normFilter = FaceCategory.normalize(categoryFilter)
        val profiles = store.listProfiles(sort, normFilter)
        val totalAll = store.totalProfileCount()
        val filterLabel = normFilter?.let(FaceCategory::label) ?: "All"
        val text = buildString {
            appendLine("The Thing • Remembered Faces ($totalAll total)")
            appendLine("Sort: ${sort.label} • Filter: $filterLabel")
            appendLine()
            if (profiles.isEmpty()) {
                appendLine("No saved faces match this view yet.")
                appendLine("Use phone Customize -> Manage face recognition, LapDeck Live tab, or tap Trusted/Known/Watch on an alert photo.")
            } else {
                profiles.forEachIndexed { idx, p ->
                    val badge = FaceCategory.badge(p.category)
                    val cat = FaceCategory.label(p.category)
                    val seenAge = if (p.lastSeenAtSec > 0L) LatestMachineStatus.formatAge(p.lastSeenAtSec.toDouble()) else "never"
                    val variantsStr = "${p.variantCount}v"
                    appendLine("${idx + 1}. $badge ${p.name} [$cat] (${p.id}) • $variantsStr • ${p.seenCount}x • $seenAge")
                }
                appendLine()
                append("Tap a person to classify/rename/delete, or reply /help for commands.")
            }
        }
        val rows = JSONArray()
        val shownProfiles = profiles.take(8)
        for (chunk in shownProfiles.chunked(2)) {
            val row = JSONArray()
            for (p in chunk) {
                val label = "${FaceCategory.badge(p.category)} ${p.name.take(14)} (${p.variantCount})"
                row.put(btn(label, encodeProfileCallback("vw", p.id)))
            }
            rows.put(row)
        }
        val filterToken = normFilter ?: "all"
        val sortRow = JSONArray()
            .put(btn(markActive("Category", sort == FaceSortMode.CATEGORY), encodeRosterCallback(FaceSortMode.CATEGORY, filterToken)))
            .put(btn(markActive("Recent", sort == FaceSortMode.RECENT), encodeRosterCallback(FaceSortMode.RECENT, filterToken)))
            .put(btn(markActive("Frequent", sort == FaceSortMode.FREQUENT), encodeRosterCallback(FaceSortMode.FREQUENT, filterToken)))
            .put(btn(markActive("A-Z", sort == FaceSortMode.NAME), encodeRosterCallback(FaceSortMode.NAME, filterToken)))
        rows.put(sortRow)

        val filterRow = JSONArray()
            .put(btn(markActive("All", normFilter == null), encodeRosterCallback(sort, "all")))
            .put(btn(markActive("💚 Trust", normFilter == FaceCategory.TRUSTED), encodeRosterCallback(sort, FaceCategory.TRUSTED)))
            .put(btn(markActive("👤 Known", normFilter == FaceCategory.KNOWN), encodeRosterCallback(sort, FaceCategory.KNOWN)))
            .put(btn(markActive("🚨 Watch", normFilter == FaceCategory.WATCH), encodeRosterCallback(sort, FaceCategory.WATCH)))
        rows.put(filterRow)

        return Pair(text, JSONObject().put("inline_keyboard", rows).toString())
    }

    internal fun formatProfileCardText(summary: FaceProfileSummary): String {
        val badge = FaceCategory.badge(summary.category)
        val catLabel = FaceCategory.label(summary.category)
        val seenAge = if (summary.lastSeenAtSec > 0L) LatestMachineStatus.formatAge(summary.lastSeenAtSec.toDouble()) else "never"
        val behavior = when (summary.category) {
            FaceCategory.OWNER -> "Desk owner (extends recognized presence, never alerts)"
            FaceCategory.TRUSTED -> "Trusted person (away-guard intruder alerts muted)"
            FaceCategory.WATCH -> "Watchlist (immediate away-guard alert on sighting)"
            else -> "Known visitor (sends labeled away-guard notice once per visit)"
        }
        return buildString {
            appendLine("$badge ${summary.name} [$catLabel]")
            appendLine("ID: ${summary.id} • Variants: ${summary.variantCount}")
            appendLine("Seen: ${summary.seenCount}x (last: $seenAge)")
            append("Policy: $behavior")
        }
    }

    internal fun profileCardKeyboard(summary: FaceProfileSummary): String {
        val rows = JSONArray()
        if (!summary.isOwner) {
            rows.put(
                JSONArray()
                    .put(btn(markActive("💚 Trusted", summary.category == FaceCategory.TRUSTED), encodeProfileCallback("tr", summary.id)))
                    .put(btn(markActive("👤 Known", summary.category == FaceCategory.KNOWN), encodeProfileCallback("kn", summary.id)))
                    .put(btn(markActive("🚨 Watch", summary.category == FaceCategory.WATCH), encodeProfileCallback("wa", summary.id))),
            )
            val manageRow = JSONArray()
                .put(btn("✏️ Rename", encodeProfileCallback("rn", summary.id)))
                .put(btn("👑 Merge->Me", encodeProfileCallback("me", summary.id)))
            if (summary.variantCount > 1) {
                manageRow.put(btn("🧹 Keep 1", encodeProfileCallback("tm", summary.id)))
            }
            rows.put(manageRow)
        } else {
            val ownerRow = JSONArray().put(btn("✏️ Rename", encodeProfileCallback("rn", summary.id)))
            if (summary.variantCount > 1) {
                ownerRow.put(btn("🧹 Keep 1", encodeProfileCallback("tm", summary.id)))
            }
            rows.put(ownerRow)
        }
        rows.put(
            JSONArray()
                .put(btn("🗑 Delete", encodeProfileCallback("dl", summary.id)))
                .put(btn("⬅️ All faces", encodeProfileCallback("ls", summary.id))),
        )
        return JSONObject().put("inline_keyboard", rows).toString()
    }

    private fun sendProfileCard(appContext: Context, store: FaceProfileStore, summary: FaceProfileSummary) {
        val text = formatProfileCardText(summary)
        val kb = profileCardKeyboard(summary)
        val thumb = store.getThumbnailBytes(summary.id)
        if (thumb != null && thumb.isNotEmpty()) {
            sendPhotoInternal(appContext, thumb, text, kb)
        } else {
            sendTextWithMarkup(appContext, text, kb)
        }
    }

    private fun refreshProfileCardInPlace(
        appContext: Context,
        messageId: Long,
        isPhotoMsg: Boolean,
        summary: FaceProfileSummary,
    ) {
        if (messageId <= 0L) return
        val text = formatProfileCardText(summary)
        val kb = profileCardKeyboard(summary)
        if (isPhotoMsg) {
            editMessageCaption(appContext, messageId, text, kb)
        } else {
            editMessageText(appContext, messageId, text, kb)
        }
    }

    internal fun feedbackKeyboard(store: FaceProfileStore, target: AlertTarget): String {
        val rows = JSONArray()
        val hasOthers = store.nonOwnerCount() > 0
        val canSave = target.canSaveTemplate && !target.frameId.isNullOrBlank()
        if (!target.matchedProfileId.isNullOrBlank()) {
            val pid = target.matchedProfileId
            val row1 = JSONArray()
            if (canSave) {
                row1.put(btn("➕ Add sample", encodeAlertCallback("as", target, pid)))
            }
            if (target.matchedCategory != FaceCategory.TRUSTED && target.matchedCategory != FaceCategory.OWNER) {
                row1.put(btn("💚 Make Trusted", encodeAlertCallback("mt", target, pid)))
            }
            if (row1.length() > 0) rows.put(row1)
            val row2 = JSONArray()
            if (canSave) {
                row2.put(btn("👑 That's me", encodeAlertCallback("me", target)))
                if (hasOthers) {
                    row2.put(btn("🔀 Reassign…", encodeAlertCallback("pk", target)))
                }
            }
            if (!target.trackId.isNullOrBlank()) {
                row2.put(btn("🙈 False match", encodeAlertCallback("dm", target)))
            }
            if (row2.length() > 0) rows.put(row2)
        } else if (canSave) {
            rows.put(
                JSONArray()
                    .put(btn("✅ That's me", encodeAlertCallback("me", target)))
                    .put(btn("💚 Trusted", encodeAlertCallback("tr", target)))
                    .put(btn("👤 Known", encodeAlertCallback("kn", target))),
            )
            val row2 = JSONArray()
                .put(btn("🚨 Watch", encodeAlertCallback("wa", target)))
            if (hasOthers) {
                row2.put(btn("📂 Existing…", encodeAlertCallback("pk", target)))
            }
            row2.put(btn("🙈 False alert", encodeAlertCallback("dm", target)))
            rows.put(row2)
        } else if (!target.trackId.isNullOrBlank()) {
            rows.put(
                JSONArray()
                    .put(btn("✅ Mute (Me)", encodeAlertCallback("me", target)))
                    .put(btn("🙈 False alert", encodeAlertCallback("dm", target))),
            )
        }
        return JSONObject().put("inline_keyboard", rows).toString()
    }

    private fun assignExistingKeyboard(target: AlertTarget, profiles: List<FaceProfileSummary>): String {
        val rows = JSONArray()
        for (chunk in profiles.take(6).chunked(2)) {
            val row = JSONArray()
            for (p in chunk) {
                row.put(btn("${FaceCategory.badge(p.category)} ${p.name.take(15)}", encodeAlertCallback("as", target, p.id)))
            }
            rows.put(row)
        }
        rows.put(
            JSONArray()
                .put(btn("👑 That's me", encodeAlertCallback("me", target)))
                .put(btn("⬅️ Back", encodeAlertCallback("bk", target))),
        )
        return JSONObject().put("inline_keyboard", rows).toString()
    }

    private fun btn(text: String, callbackData: String): JSONObject =
        JSONObject().put("text", text).put("callback_data", callbackData)

    private fun markActive(label: String, active: Boolean): String =
        if (active) "• $label" else label

    private fun emptyKeyboard(): String =
        JSONObject().put("inline_keyboard", JSONArray()).toString()

    internal fun encodeSessionCallback(
        sessionId: String,
        faceIndex: Int,
        actionCode: String,
        profileId: String? = null,
    ): String {
        val sid = sessionId.take(10)
        val pid = (profileId?.takeIf { it.isNotBlank() } ?: "-").take(12)
        return listOf(SESSION_CB_PREFIX, sid, faceIndex.toString(), actionCode, pid).joinToString("|")
    }

    internal fun encodeAlertCallback(actionCode: String, target: AlertTarget, profileId: String? = null): String {
        val fid = (target.frameId?.takeIf { it.isNotBlank() } ?: "-").take(18)
        val tid = (target.trackId?.takeIf { it.isNotBlank() } ?: "-").take(21)
        val pid = (profileId?.takeIf { it.isNotBlank() } ?: target.matchedProfileId?.takeIf { it.isNotBlank() } ?: "-").take(12)
        return listOf(ALERT_CB_PREFIX, actionCode, fid, tid, pid).joinToString("|")
    }

    internal fun encodeRosterCallback(sort: FaceSortMode, filter: String): String =
        listOf(SORT_CB_PREFIX, sort.code, filter.ifBlank { "all" }).joinToString("|")

    internal fun encodeProfileCallback(actionCode: String, profileId: String): String =
        listOf(PROFILE_CB_PREFIX, actionCode, profileId.take(16)).joinToString("|")

    internal fun parseFeedback(data: String): Pair<String, AlertTarget>? {
        val cb = parseCallback(data) as? BotCallback.AlertAction ?: return null
        val legacyAction = when (cb.code) {
            "me", "approve" -> "approve"
            "dm", "dismiss" -> "dismiss"
            "tr" -> "trusted"
            "kn" -> "known"
            "wa" -> "watch"
            "as" -> "assign"
            else -> return null
        }
        return Pair(legacyAction, cb.target)
    }

    internal fun parseCallback(data: String): BotCallback? {
        val parts = data.split("|")
        if (parts.isEmpty()) return null
        return when (parts[0]) {
            SESSION_CB_PREFIX -> {
                if (parts.size < 5) return null
                val sid = parts[1].takeIf { it.isNotBlank() } ?: return null
                val idx = parts[2].toIntOrNull() ?: return null
                val code = parts[3]
                if (code !in setOf("hb", "sl", "me", "tr", "kn", "wa", "pk", "as", "mt", "rn", "cr", "dm", "da", "dn")) {
                    return null
                }
                val pid = parts[4].takeIf { it.isNotBlank() && it != "-" }
                BotCallback.SessionAction(sid, idx, code, pid)
            }
            LEGACY_FEEDBACK_PREFIX -> {
                if (parts.size < 4) return null
                val action = parts[1]
                if (action != "approve" && action != "dismiss") return null
                val fid = parts[2].takeIf { it.isNotBlank() && it != "-" }
                val tid = parts[3].takeIf { it.isNotBlank() && it != "-" }
                BotCallback.AlertAction(action, AlertTarget(fid, tid))
            }
            ALERT_CB_PREFIX -> {
                if (parts.size < 5) return null
                val code = parts[1]
                if (code !in setOf("me", "tr", "kn", "wa", "pk", "as", "mt", "bk", "dm")) return null
                val fid = parts[2].takeIf { it.isNotBlank() && it != "-" }
                val tid = parts[3].takeIf { it.isNotBlank() && it != "-" }
                val pid = parts[4].takeIf { it.isNotBlank() && it != "-" }
                BotCallback.AlertAction(code, AlertTarget(fid, tid, matchedProfileId = pid), assignProfileId = pid)
            }
            SORT_CB_PREFIX -> {
                if (parts.size < 3) return null
                val sort = FaceSortMode.parse(parts[1])
                val filter = parts[2].takeIf { it != "all" && it.isNotBlank() }?.let(FaceCategory::normalize)
                BotCallback.RosterView(sort, filter)
            }
            PROFILE_CB_PREFIX -> {
                if (parts.size < 3) return null
                val code = parts[1]
                val pid = parts[2].takeIf { it.isNotBlank() } ?: return null
                if (code !in setOf("vw", "tr", "kn", "wa", "me", "tm", "rn", "dl", "ls")) return null
                BotCallback.ProfileAction(code, pid)
            }
            else -> null
        }
    }

    private fun applyFaceFeedback(
        appContext: Context,
        action: String,
        target: AlertTarget,
        name: String? = null,
        targetProfileId: String? = null,
    ): Pair<Boolean, String> {
        return FaceIdentityRecognizer.applyManagementAction(
            context = appContext,
            action = action,
            frameId = target.frameId,
            trackId = target.trackId,
            targetProfileId = targetProfileId,
            name = name,
            feedbackId = "tg-" + UUID.randomUUID().toString().take(8),
        )
    }

    private fun answerCallback(appContext: Context, callbackId: String, text: String) {
        val config = loadConfig(appContext) ?: return
        if (callbackId.isBlank()) return
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("callback_query_id", callbackId)
            .addFormDataPart("text", text)
            .build()
        val request = Request.Builder()
            .url("https://api.telegram.org/bot${config.token}/answerCallbackQuery")
            .post(body)
            .build()
        executor.execute { executeQuietly(request) }
    }

    private fun editReplyMarkup(appContext: Context, messageId: Long, markup: String) {
        if (messageId <= 0L) return
        val config = loadConfig(appContext) ?: return
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", config.chatId)
            .addFormDataPart("message_id", messageId.toString())
            .addFormDataPart("reply_markup", markup)
            .build()
        val request = Request.Builder()
            .url("https://api.telegram.org/bot${config.token}/editMessageReplyMarkup")
            .post(body)
            .build()
        executor.execute { executeQuietly(request) }
    }

    private fun editMessageText(appContext: Context, messageId: Long, text: String, markup: String? = null) {
        if (messageId <= 0L) return
        val config = loadConfig(appContext) ?: return
        val builder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", config.chatId)
            .addFormDataPart("message_id", messageId.toString())
            .addFormDataPart("text", text.take(4000))
        if (!markup.isNullOrBlank()) builder.addFormDataPart("reply_markup", markup)
        val request = Request.Builder()
            .url("https://api.telegram.org/bot${config.token}/editMessageText")
            .post(builder.build())
            .build()
        executor.execute { executeQuietly(request) }
    }

    private fun editMessageCaption(appContext: Context, messageId: Long, caption: String, markup: String? = null) {
        if (messageId <= 0L) return
        val config = loadConfig(appContext) ?: return
        val builder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", config.chatId)
            .addFormDataPart("message_id", messageId.toString())
            .addFormDataPart("caption", caption.take(1000))
        if (!markup.isNullOrBlank()) builder.addFormDataPart("reply_markup", markup)
        val request = Request.Builder()
            .url("https://api.telegram.org/bot${config.token}/editMessageCaption")
            .post(builder.build())
            .build()
        executor.execute { executeQuietly(request) }
    }

    private fun executeQuietly(request: Request) {
        try {
            client.newCall(request).execute().use { }
        } catch (error: Exception) {
            Log.w(LOG_TAG, "Telegram update failed: ${error.javaClass.simpleName}")
        }
    }

    fun sendTestMessage(context: Context, onResult: ((Boolean, String?) -> Unit)? = null) {
        sendText(context, "The Thing away guard test message", onResult)
    }

    fun sendText(context: Context, text: String, onResult: ((Boolean, String?) -> Unit)? = null) {
        sendTextWithMarkup(context, text, null, onResult)
    }

    private fun sendTextWithMarkup(
        context: Context,
        text: String,
        replyMarkup: String?,
        onResult: ((Boolean, String?) -> Unit)? = null,
    ) {
        val appContext = context.applicationContext
        val config = loadConfig(appContext)
        if (config == null) {
            deliver(onResult, false, "Telegram is not configured")
            return
        }
        executor.execute {
            try {
                val builder = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("chat_id", config.chatId)
                    .addFormDataPart("text", text.take(4000))
                if (!replyMarkup.isNullOrBlank()) builder.addFormDataPart("reply_markup", replyMarkup)
                val request = Request.Builder()
                    .url("https://api.telegram.org/bot${config.token}/sendMessage")
                    .post(builder.build())
                    .build()
                client.newCall(request).execute().use { response ->
                    val respText = response.body?.string().orEmpty()
                    val ok = response.isSuccessful && runCatching { JSONObject(respText).optBoolean("ok") }.getOrDefault(false)
                    val error = if (ok) null else runCatching { JSONObject(respText).optString("description") }.getOrNull()?.takeIf { it.isNotBlank() } ?: "HTTP ${response.code}"
                    deliver(onResult, ok, error)
                }
            } catch (error: Exception) {
                val reason = describeError(error, config.token)
                Log.w(LOG_TAG, "sendMessage failed: $reason")
                deliver(onResult, false, reason)
            }
        }
    }

    private fun describeError(error: Exception, token: String): String {
        val safeMessage = (error.message ?: "").replace(token, "***")
        val base = when (error) {
            is UnknownHostException -> "Cannot resolve api.telegram.org (no internet or DNS blocked)"
            is ConnectException -> "Connection refused (network or VPN blocking Telegram)"
            is SocketTimeoutException -> "Connection timed out"
            is SSLException -> "Secure connection failed"
            else -> error.javaClass.simpleName
        }
        return if (safeMessage.isBlank()) base else "$base: $safeMessage"
    }

    private fun deliver(onResult: ((Boolean, String?) -> Unit)?, ok: Boolean, error: String?) {
        if (onResult == null) return
        if (Looper.myLooper() == Looper.getMainLooper()) onResult(ok, error) else mainHandler.post { onResult(ok, error) }
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }
}
