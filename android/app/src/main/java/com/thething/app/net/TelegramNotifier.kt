package com.thething.app.net

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import com.thething.app.model.ConnectionStatus
import com.thething.app.model.ThingState
import com.thething.app.ui.FaceIdentityRecognizer
import org.json.JSONArray
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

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
        val current = snapshot.get() ?: return header
        return "$header\n${current.workstationSummary}\n\n${current.detailsBlock}".take(1000)
    }

    fun formatStatusMessage(): String {
        val current = snapshot.get() ?: return "The Thing: waiting for laptop daemon state..."
        return "The Thing • Machine & Desk Status\n${current.workstationSummary}\n\n${current.detailsBlock}"
    }

    private fun formatAge(tsSec: Double?): String {
        if (tsSec == null || tsSec <= 0.0) return "unknown"
        val diffSec = ((System.currentTimeMillis() / 1000.0) - tsSec).toLong().coerceAtLeast(0L)
        return when {
            diffSec < 60L -> "${diffSec}s ago"
            diffSec < 3600L -> "${diffSec / 60L}m ago"
            else -> "${diffSec / 3600L}h ${(diffSec % 3600L) / 60L}m ago"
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
 * Stores the Telegram bot token encrypted with an Android Keystore AES-GCM key
 * and sends photos/alerts directly from the phone.
 *
 * Secret material lives in noBackupFilesDir, so it is not included in Android
 * cloud backups. The token is never logged or written to plain preferences.
 */
object TelegramNotifier {
    data class Config(val token: String, val chatId: String)

    /** Identifies the person track/frame an alert photo belongs to, for bot feedback. */
    data class AlertTarget(val frameId: String?, val trackId: String?)

    private const val FILE_NAME = "telegram_secret.bin"
    private const val KEY_ALIAS = "the_thing_telegram_v1"
    private const val GCM_TAG_BITS = 128
    private const val LOG_TAG = "TelegramNotifier"
    private const val POLL_PREFS = "telegram_poll"
    private const val FEEDBACK_PREFIX = "tfb"

    private val feedbackTargets = ConcurrentHashMap<Long, AlertTarget>()
    @Volatile private var latestFeedbackTarget: AlertTarget? = null
    private val approveTexts = setOf("that's me", "thats me", "it's me", "its me", "it is me", "me")
    private val dismissTexts = setOf("false alert", "false alarm", "not me", "wrong person", "dismiss")

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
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

    // Telegram getUpdates polling was removed; the connector is the sole poller.
    // /photo now arrives as a connector phone_command (PhotoRequests).

    fun sendPhoto(
        context: Context,
        jpeg: ByteArray,
        caption: String,
        target: AlertTarget? = null,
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
                    .addFormDataPart("caption", caption)
                    .addFormDataPart("photo", "guard.jpg", jpeg.toRequestBody("image/jpeg".toMediaType()))
                if (target != null) builder.addFormDataPart("reply_markup", feedbackKeyboard(target))
                val request = Request.Builder()
                    .url("https://api.telegram.org/bot${config.token}/sendPhoto")
                    .post(builder.build())
                    .build()
                client.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    val ok = response.isSuccessful && runCatching { JSONObject(text).optBoolean("ok") }.getOrDefault(false)
                    val error = if (ok) null else runCatching { JSONObject(text).optString("description") }.getOrNull()?.takeIf { it.isNotBlank() } ?: "HTTP ${response.code}"
                    if (ok && target != null) {
                        runCatching {
                            JSONObject(text).optJSONObject("result")?.optLong("message_id", -1L)
                        }.getOrNull()?.takeIf { it > 0L }?.let { messageId ->
                            feedbackTargets[messageId] = target
                            latestFeedbackTarget = target
                            while (feedbackTargets.size > 40) {
                                feedbackTargets.keys.firstOrNull()?.let { feedbackTargets.remove(it) } ?: break
                            }
                        }
                    }
                    deliver(onResult, ok, error)
                }
            } catch (error: Exception) {
                val reason = describeError(error, config.token)
                Log.w(LOG_TAG, "sendPhoto failed: $reason")
                deliver(onResult, false, reason)
            }
        }
    }

    private fun feedbackKeyboard(target: AlertTarget): String {
        val row = JSONArray()
            .put(JSONObject().put("text", "That's me").put("callback_data", encodeFeedback("approve", target)))
            .put(JSONObject().put("text", "False alert").put("callback_data", encodeFeedback("dismiss", target)))
        return JSONObject().put("inline_keyboard", JSONArray().put(row)).toString()
    }

    private fun emptyKeyboard(): String =
        JSONObject().put("inline_keyboard", JSONArray()).toString()

    private fun encodeFeedback(action: String, target: AlertTarget): String =
        listOf(FEEDBACK_PREFIX, action, target.frameId ?: "-", target.trackId ?: "-").joinToString("|")

    internal fun parseFeedback(data: String): Pair<String, AlertTarget>? {
        val parts = data.split("|")
        if (parts.size < 4 || parts[0] != FEEDBACK_PREFIX) return null
        val action = parts[1]
        if (action != "approve" && action != "dismiss") return null
        val frameId = parts[2].takeIf { it.isNotBlank() && it != "-" }
        val trackId = parts[3].takeIf { it.isNotBlank() && it != "-" }
        return Pair(action, AlertTarget(frameId, trackId))
    }

    private fun applyFaceFeedback(appContext: Context, action: String, target: AlertTarget): Pair<Boolean, String> {
        return runCatching {
            FaceIdentityRecognizer(appContext).use { recognizer ->
                recognizer.applyFeedback(
                    feedbackId = "tg-" + java.util.UUID.randomUUID().toString().take(8),
                    frameId = target.frameId,
                    action = action,
                    trackId = target.trackId,
                )
            }
        }.getOrElse { Pair(false, it.message ?: "face feedback failed") }
    }

    private fun answerCallback(appContext: Context, callbackId: String, text: String) {
        val config = loadConfig(appContext) ?: return
        if (callbackId.isBlank()) return
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("callback_query_id", callbackId)
            .addFormDataPart("text", text)
            .build()
        executeQuietly(
            Request.Builder().url("https://api.telegram.org/bot${config.token}/answerCallbackQuery").post(body).build()
        )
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
        executeQuietly(
            Request.Builder().url("https://api.telegram.org/bot${config.token}/editMessageReplyMarkup").post(body).build()
        )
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
        val appContext = context.applicationContext
        val config = loadConfig(appContext)
        if (config == null) {
            deliver(onResult, false, "Telegram is not configured")
            return
        }
        executor.execute {
            try {
                val body = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("chat_id", config.chatId)
                    .addFormDataPart("text", text)
                    .build()
                val request = Request.Builder()
                    .url("https://api.telegram.org/bot${config.token}/sendMessage")
                    .post(body)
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
