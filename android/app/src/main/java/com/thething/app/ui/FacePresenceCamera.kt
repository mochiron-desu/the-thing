package com.thething.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import com.thething.app.net.LatestMachineStatus
import com.thething.app.net.PhotoRequests
import com.thething.app.net.TelegramNotifier
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicInteger

@Composable
fun FacePresenceCamera(
    enabled: Boolean,
    trackingPaused: Boolean,
    monitorArmed: Boolean = false,
    streamRequested: Boolean = false,
    enrollmentDialogOpen: Boolean,
    onEnrollmentDialogClose: () -> Unit,
    onFaceRecognized: () -> Unit,
    onTrackingState: (String) -> Unit,
    onSnapshot: (requestId: String?, jpegBase64: String, caption: String, kind: String) -> Unit = { _, _, _, _ -> },
    onGuardEvent: (eventType: String, payloadJson: String) -> Unit = { _, _ -> },
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var lifecycleStarted by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) lifecycleStarted = true
            if (event == Lifecycle.Event.ON_STOP) lifecycleStarted = false
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val cameraEnabled = enabled && lifecycleStarted && !trackingPaused
    var photoRequested by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        // The connector is the sole Telegram poller; /photo arrives as phone_command.
        val stopped = AtomicBoolean(false)
        // A plain thread, not a Compose coroutine, so photo triggers keep being
        // picked up even when the Compose frame clock is paused.
        Thread({
            while (!stopped.get()) {
                val pending = PhotoRequests.pending()
                if (pending != photoRequested) photoRequested = pending
                try {
                    Thread.sleep(if (pending) 200L else 400L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "photo-request-watch").apply {
            isDaemon = true
            start()
        }
        onDispose { stopped.set(true) }
    }
    val cameraNeeded = cameraEnabled || (streamRequested && lifecycleStarted) || (photoRequested && lifecycleStarted)
    var hasPermission by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    var variantCount by remember { mutableIntStateOf(FaceIdentityRecognizer(context).use { it.variantCount() }) }
    val isEnrolled = variantCount > 0
    var enrollmentCount by remember { mutableIntStateOf(0) }
    var enrollmentBusy by remember { mutableStateOf(false) }
    var enrollmentError by remember { mutableStateOf<String?>(null) }
    var cameraBound by remember { mutableStateOf(false) }
    var previewView by remember { mutableStateOf<PreviewView?>(null) }
    var pendingEnrollment by remember { mutableStateOf<List<FloatArray>>(emptyList()) }
    var samplePreviews by remember { mutableStateOf<List<Bitmap>>(emptyList()) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        hasPermission = it
    }
    val latestRecognized by rememberUpdatedState(onFaceRecognized)
    val latestTrackingActive = rememberUpdatedState(cameraEnabled)
    val latestMonitorArmed = rememberUpdatedState(monitorArmed)
    val latestStreamRequested = rememberUpdatedState(streamRequested)
    val latestTrackingState by rememberUpdatedState(onTrackingState)
    val latestEnrollmentBusy = rememberUpdatedState(enrollmentBusy)
    val latestSnapshot by rememberUpdatedState(onSnapshot)
    val latestGuardEvent by rememberUpdatedState(onGuardEvent)
    var lastTrackingState by remember { mutableStateOf("") }
    fun reportTracking(state: String) {
        latestTrackingState(state)
        if (state != lastTrackingState) {
            val previous = lastTrackingState
            lastTrackingState = state
            if (state == "unavailable" && previous == "active") {
                latestGuardEvent("camera_unavailable", "{}")
            } else if (state == "active" && previous == "unavailable") {
                latestGuardEvent("camera_recovery", "{}")
            }
        }
    }

    LaunchedEffect(cameraEnabled, hasPermission, trackingPaused) {
        when {
            trackingPaused -> reportTracking("paused")
            !hasPermission && enabled -> {
                permissionLauncher.launch(Manifest.permission.CAMERA)
                reportTracking("unavailable")
            }
            !cameraEnabled -> reportTracking("unavailable")
        }
    }

    LaunchedEffect(cameraBound, trackingPaused) {
        if (cameraBound && !trackingPaused) {
            while (true) {
                kotlinx.coroutines.delay(12_000L)
                latestTrackingState("active")
            }
        }
    }

    DisposableEffect(cameraNeeded, hasPermission, lifecycleOwner, previewView) {
        if (!cameraNeeded || !hasPermission) return@DisposableEffect onDispose { }

        val executor = Executors.newSingleThreadExecutor()
        val recognizer = FaceIdentityRecognizer(context)
        val detector = FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
                .setMinFaceSize(0.12f)
                .build(),
        )
        val providerFuture = ProcessCameraProvider.getInstance(context)
        var provider: ProcessCameraProvider? = null
        val lastAnalysisMs = AtomicLong(0L)
        val matchingHits = AtomicInteger(0)
        val collecting = AtomicBoolean(false)
        val samples = mutableListOf<FloatArray>()
        val motionDetector = MotionDetector()
        val objectDetector = ObjectDetection.getClient(
            ObjectDetectorOptions.Builder()
                .setDetectorMode(ObjectDetectorOptions.STREAM_MODE)
                .enableMultipleObjects()
                .enableClassification()
                .build(),
        )
        val tracker = PersonTracker(TRACK_LOST_MS)
        val lastHumanCheckMs = AtomicLong(0L)
        val lastAlertMs = AtomicLong(0L)
        val mainHandler = Handler(Looper.getMainLooper())
        val disposed = AtomicBoolean(false)
        val binding = AtomicBoolean(false)
        val bound = AtomicBoolean(false)
        val lastFrameMs = AtomicLong(0L)
        val bindCamera = Runnable bind@{
            if (disposed.get() || bound.get()) return@bind
            if (!binding.compareAndSet(false, true)) return@bind
            try {
                val cameraProvider = providerFuture.get(3, TimeUnit.SECONDS)
                provider = cameraProvider
                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(android.util.Size(640, 480))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                val preview = previewView?.let { view ->
                    Preview.Builder().build().also { it.setSurfaceProvider(view.surfaceProvider) }
                }
                analysis.setAnalyzer(executor) { proxy ->
                    val now = android.os.SystemClock.elapsedRealtime()
                    lastFrameMs.set(now)
                    try {
                    val armed = latestMonitorArmed.value
                    val streaming = latestStreamRequested.value
                    val requestEpoch = PhotoRequests.current()
                    val forcePhoto = PhotoRequests.pending()
                    val analysisIntervalMs = when {
                        streaming -> STREAM_ANALYSIS_INTERVAL_MS
                        armed -> GUARD_ANALYSIS_INTERVAL_MS
                        else -> 1800L
                    }
                    if (!forcePhoto && now - lastAnalysisMs.get() < analysisIntervalMs) {
                        proxy.close()
                    } else {
                        lastAnalysisMs.set(now)
                        val mediaImage = proxy.image
                        if (mediaImage == null) proxy.close() else {
                            val rotation = proxy.imageInfo.rotationDegrees
                            if (forcePhoto) {
                                val meta = PhotoRequests.takeMeta()
                                PhotoRequests.markHandled(requestEpoch)
                                try {
                                    val frame = mediaImage.toBitmap(rotation)
                                    val jpeg = frame?.toJpegBytes(GUARD_PHOTO_MAX_WIDTH, 80)
                                    frame?.recycle()
                                    if (jpeg != null) {
                                        val whenText = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
                                            .format(java.util.Date())
                                        val header = "The Thing • Snapshot at $whenText"
                                        if (meta?.kind == "connector_request" && !meta.requestId.isNullOrBlank()) {
                                            val base64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
                                            Log.i(TAG, "Photo captured for connector request")
                                            latestSnapshot(meta.requestId, base64, header, meta.kind)
                                        } else {
                                            val caption = LatestMachineStatus.formatPhotoCaption(header)
                                            Log.i(TAG, "Photo requested via camera bot")
                                            TelegramNotifier.sendPhoto(context, jpeg, caption) { ok, error ->
                                                Log.i(TAG, "Photo result: ok=$ok error=${error ?: "none"}")
                                            }
                                        }
                                    } else {
                                        Log.w(TAG, "Photo request failed: could not encode frame")
                                    }
                                } catch (error: Exception) {
                                    Log.w(TAG, "Photo request failed", error)
                                } finally {
                                    runCatching { proxy.close() }
                                }
                                return@setAnalyzer
                            }
                            if (streaming) {
                                // Shared analyzer tap: encode a RAM-only JPEG frame and hand it to the socket.
                                try {
                                    val streamFrame = mediaImage.toBitmap(rotation)
                                    if (streamFrame != null) {
                                        val streamWidth = streamFrame.width
                                        val streamHeight = streamFrame.height
                                        val streamJpeg = streamFrame.toJpegBytes(640, STREAM_JPEG_QUALITY)
                                        streamFrame.recycle()
                                        if (streamJpeg != null) {
                                            com.thething.app.net.CameraStreamFrames.emit(streamJpeg, streamWidth, streamHeight)
                                        }
                                    }
                                } catch (_: Exception) {
                                }
                            }
                            val guardFrame = if (armed) motionDetector.analyze(mediaImage) else null
                            val motion = guardFrame?.motion == true
                            val nearBlack = guardFrame?.dark == true
                            if (armed && nearBlack && !collecting.get()) {
                                proxy.close()
                                return@setAnalyzer
                            }
                            fun runAwayGuard(
                                face: com.google.mlkit.vision.face.Face?,
                                matchedOwner: Boolean,
                                faceTrack: PersonTrack?,
                            ) {
                                if (!armed) {
                                    tracker.reset()
                                    return
                                }
                                if (nearBlack) return
                                val guardNow = SystemClock.elapsedRealtime()
                                tracker.expire(guardNow).forEach { lost ->
                                    if (lost.alerted || lost.owner) {
                                        val payload = JSONObject()
                                            .put("track_id", lost.id)
                                            .put("owner_recognized", lost.owner)
                                            .put("was_alerted", lost.alerted)
                                            .put("captured_at", System.currentTimeMillis() / 1000.0)
                                        lost.frameId?.let { payload.put("frame_id", it) }
                                        latestGuardEvent("presence_lost", payload.toString())
                                    }
                                }
                                val due = motion || guardNow - lastHumanCheckMs.get() >= HUMAN_CHECK_INTERVAL_MS
                                if (!due) return
                                lastHumanCheckMs.set(guardNow)
                                val frame = mediaImage.toBitmap(rotation) ?: return
                                objectDetector.process(InputImage.fromBitmap(frame, 0))
                                    .addOnSuccessListener(executor) { objects ->
                                        try {
                                            val detections = objects.mapNotNull { obj ->
                                                val isPerson = obj.labels.any { label ->
                                                    label.text.equals("Person", ignoreCase = true) &&
                                                        label.confidence >= PERSON_CONFIDENCE
                                                }
                                                if (!isPerson) null else {
                                                    val b = obj.boundingBox
                                                    PersonDetection(
                                                        trackingId = obj.trackingId?.toString(),
                                                        box = Box(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat()),
                                                    )
                                                }
                                            }
                                            val personTracks = tracker.observePersons(guardNow, detections, faceTrack?.id)
                                            val candidateTracks = LinkedHashMap<String, PersonTrack>()
                                            personTracks.forEach { candidateTracks[it.id] = it }
                                            faceTrack?.let { candidateTracks[it.id] = it }
                                            val alertNow = SystemClock.elapsedRealtime()
                                            for (track in candidateTracks.values) {
                                                val person = personTracks.any { it.id == track.id } || face == null
                                                val unknownFace = faceTrack != null && track.id == faceTrack.id && !matchedOwner
                                                val dismissed = track.dismissed || PendingFaceVariants.isDismissed(track.id)
                                                val approved = track.owner || PendingFaceVariants.isApproved(track.id)
                                                if (dismissed) track.dismissed = true
                                                if (approved) track.owner = true
                                                if (dismissed || approved || track.alerted) continue
                                                if (!(person || unknownFace)) continue
                                                if (alertNow - lastAlertMs.get() < TRACK_ALERT_COOLDOWN_MS) continue
                                                track.alerted = true
                                                lastAlertMs.set(alertNow)
                                                val whenText = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
                                                    .format(java.util.Date())
                                                val reason = if (person) "Person detected" else "Unknown face detected"
                                                val header = "The Thing • $reason at $whenText (motion=$motion)"
                                                val caption = LatestMachineStatus.formatPhotoCaption(header)
                                                Log.i(TAG, "Away guard detection: $reason motion=$motion track=${track.id}")
                                                val jpeg = frame.toJpegBytes(GUARD_PHOTO_MAX_WIDTH, 80)
                                                val feedbackFrameId = track.frameId ?: PendingFaceVariants.frameForTrack(track.id)
                                                if (feedbackFrameId != null && track.frameId == null) track.frameId = feedbackFrameId
                                                if (jpeg != null && TelegramNotifier.isConfigured(context)) {
                                                    TelegramNotifier.sendPhoto(
                                                        context,
                                                        jpeg,
                                                        caption,
                                                        TelegramNotifier.AlertTarget(feedbackFrameId, track.id),
                                                    )
                                                }
                                                val payload = JSONObject()
                                                    .put("owner_recognized", false)
                                                    .put("person_detected", person)
                                                    .put("person_confidence", if (person) PERSON_CONFIDENCE.toDouble() else 0.0)
                                                    .put("track_id", track.id)
                                                    .put("track_first_seen", track.firstSeenMs)
                                                    .put("caption", caption)
                                                    .put("captured_at", System.currentTimeMillis() / 1000.0)
                                                track.frameId?.let { payload.put("frame_id", it) }
                                                if (jpeg != null) {
                                                    payload.put("jpeg_b64", Base64.encodeToString(jpeg, Base64.NO_WRAP))
                                                }
                                                latestGuardEvent("unknown_person", payload.toString())
                                            }
                                        } catch (error: Exception) {
                                            Log.w(TAG, "Away guard detection failed", error)
                                        }
                                    }
                                    .addOnFailureListener(executor) { error ->
                                        Log.w(TAG, "Away guard object detection failed", error)
                                    }
                                    .addOnCompleteListener(executor) { frame.recycle() }
                            }
                            detector.process(InputImage.fromMediaImage(mediaImage, rotation))
                                .addOnSuccessListener(executor) { faces ->
                                    var matchedOwner = false
                                    var faceTrack: PersonTrack? = null
                                    try {
                                        val face = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
                                        if (face == null) {
                                            matchingHits.set(0)
                                        } else {
                                            val bounds = face.boundingBox
                                            val track = tracker.observeFace(
                                                SystemClock.elapsedRealtime(),
                                                Box(bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat()),
                                            )
                                            faceTrack = track
                                            if (track.owner || PendingFaceVariants.isApproved(track.id)) {
                                                track.owner = true
                                                matchedOwner = true
                                            }
                                            if (PendingFaceVariants.isDismissed(track.id)) track.dismissed = true
                                            if (!latestEnrollmentBusy.value && collecting.get()) {
                                                collecting.set(false)
                                                synchronized(samples) { samples.clear() }
                                            } else if (latestEnrollmentBusy.value && !collecting.get()) {
                                                synchronized(samples) { samples.clear() }
                                                collecting.set(true)
                                            }
                                            val frame = mediaImage.toBitmap(rotation)
                                            if (frame != null) {
                                                try {
                                                    val crop = frame.faceCrop(face.boundingBox)
                                                    if (crop != null) {
                                                        try {
                                                            if (collecting.get() || recognizer.isEnrolled() || armed) {
                                                                val embedding = recognizer.embed(crop)
                                                                if (collecting.get()) {
                                                                    val previewBitmap = Bitmap.createScaledBitmap(crop, 88, 88, true).let {
                                                                        if (it === crop) it.copy(Bitmap.Config.ARGB_8888, false) else it
                                                                    }
                                                                    val complete = synchronized(samples) {
                                                                        samples += embedding
                                                                        enrollmentCount = samples.size
                                                                        samplePreviews = samplePreviews + previewBitmap
                                                                        if (samples.size >= ENROLLMENT_SAMPLES) {
                                                                            pendingEnrollment = samples.toList()
                                                                            samples.clear()
                                                                            collecting.set(false)
                                                                            true
                                                                        } else false
                                                                    }
                                                                    if (complete) {
                                                                        enrollmentBusy = false
                                                                    }
                                                                } else {
                                                                    val sim = recognizer.similarity(embedding) ?: -1f
                                                                    val matched = sim >= MATCH_THRESHOLD
                                                                    if (matched) {
                                                                        matchedOwner = true
                                                                        track.owner = true
                                                                        track.dismissed = false
                                                                    } else if (!track.owner && !PendingFaceVariants.isDismissed(track.id)) {
                                                                        val fid = track.frameId
                                                                            ?: ("frame-" + java.util.UUID.randomUUID().toString().take(12)).also {
                                                                                track.frameId = it
                                                                            }
                                                                        PendingFaceVariants.put(fid, embedding, track.id)
                                                                    }
                                                                    val streak = if (matched) {
                                                                        matchingHits.incrementAndGet()
                                                                    } else {
                                                                        matchingHits.set(0)
                                                                        0
                                                                    }
                                                                    Log.d(
                                                                        TAG,
                                                                        "sim=${"%.3f".format(sim)} threshold=$MATCH_THRESHOLD match=$matched streak=$streak/$REQUIRED_MATCH_HITS track=${track.id}",
                                                                    )
                                                                    if (streak >= REQUIRED_MATCH_HITS) {
                                                                        matchingHits.set(0)
                                                                        if (!track.ownerNotified) {
                                                                            track.ownerNotified = true
                                                                            if (latestTrackingActive.value) latestRecognized()
                                                                            val payload = JSONObject()
                                                                                .put("owner_recognized", true)
                                                                                .put("person_detected", true)
                                                                                .put("track_id", track.id)
                                                                            track.frameId?.let { payload.put("frame_id", it) }
                                                                            latestGuardEvent("owner_recognized", payload.toString())
                                                                        }
                                                                    }
                                                                }
                                                            }
                                                        } finally {
                                                            crop.recycle()
                                                        }
                                                    }
                                                } finally {
                                                    frame.recycle()
                                                }
                                            }
                                        }
                                        runAwayGuard(face, matchedOwner, faceTrack)
                                    } catch (error: Exception) {
                                        Log.w(TAG, "Face embedding failed", error)
                                        if (collecting.get()) {
                                            enrollmentError = error.message ?: "Could not process this face"
                                            enrollmentBusy = false
                                            collecting.set(false)
                                        }
                                        runAwayGuard(null, false, null)
                                    }
                                }
                                .addOnFailureListener(executor) { error ->
                                    Log.w(TAG, "On-device face detection failed", error)
                                    matchingHits.set(0)
                                    runAwayGuard(null, false, null)
                                }
                                .addOnCompleteListener(executor) { proxy.close() }
                        }
                    }
                    } catch (error: Exception) {
                        Log.w(TAG, "Analyzer frame failed", error)
                        runCatching { proxy.close() }
                    }
                }
                cameraProvider.unbindAll()
                val camera = if (preview == null) {
                    cameraProvider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
                } else {
                    cameraProvider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_FRONT_CAMERA, preview, analysis)
                }
                if (camera.cameraInfo.isLowLightBoostSupported) {
                    try {
                        val boost = camera.cameraControl.enableLowLightBoostAsync(true)
                        boost.addListener(
                            {
                                try {
                                    boost.get()
                                    Log.i(TAG, "Low-light boost enabled")
                                } catch (error: Exception) {
                                    Log.w(TAG, "Low-light boost request failed", error)
                                }
                            },
                            executor,
                        )
                    } catch (error: Exception) {
                        Log.w(TAG, "Low-light boost could not start", error)
                    }
                } else {
                    Log.i(TAG, "Low-light boost not supported on this camera")
                }
                bound.set(true)
                lastFrameMs.set(android.os.SystemClock.elapsedRealtime())
                cameraBound = true
                reportTracking("active")
                Log.i(TAG, "Bound front camera for enrolled face recognition")
            } catch (error: Exception) {
                Log.w(TAG, "Front camera bind failed", error)
                bound.set(false)
                cameraBound = false
                reportTracking("unavailable")
            } finally {
                binding.set(false)
            }
        }
        providerFuture.addListener(bindCamera, ContextCompat.getMainExecutor(context))
        // Recover from bind failures, camera loss, or a stalled analyzer so
        // manual photo triggers never wait for an app restart.
        val watchdog = object : Runnable {
            override fun run() {
                if (disposed.get()) return
                val nowMs = android.os.SystemClock.elapsedRealtime()
                val stalled = bound.get() && lastFrameMs.get() > 0L && nowMs - lastFrameMs.get() > ANALYZER_STALL_MS
                if (stalled) {
                    Log.w(TAG, "Camera analyzer stalled; rebinding front camera")
                    bound.set(false)
                    cameraBound = false
                    reportTracking("unavailable")
                    runCatching { provider?.unbindAll() }
                }
                if (!bound.get()) {
                    providerFuture.addListener(bindCamera, ContextCompat.getMainExecutor(context))
                }
                mainHandler.postDelayed(this, CAMERA_WATCHDOG_MS)
            }
        }
        mainHandler.postDelayed(watchdog, CAMERA_WATCHDOG_MS)

        onDispose {
            disposed.set(true)
            mainHandler.removeCallbacksAndMessages(null)
            collecting.set(false)
            bound.set(false)
            provider?.unbindAll()
            cameraBound = false
            latestTrackingState("unavailable")
            detector.close()
            objectDetector.close()
            recognizer.close()
            executor.shutdown()
        }
    }

    val closeEnrollment = {
        enrollmentBusy = false
        pendingEnrollment = emptyList()
        samplePreviews = emptyList()
        previewView = null
        onEnrollmentDialogClose()
    }

    if (enrollmentDialogOpen) {
        Dialog(
            onDismissRequest = closeEnrollment,
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                tonalElevation = 6.dp,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier
                    .fillMaxWidth(0.92f)
                    .fillMaxHeight(0.88f),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    // Left: live camera preview
                    Box(
                        modifier = Modifier
                            .weight(1.05f)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(14.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (cameraEnabled && hasPermission) {
                            AndroidView(
                                factory = { viewContext ->
                                    PreviewView(viewContext).apply {
                                        scaleType = PreviewView.ScaleType.FILL_CENTER
                                        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                                        previewView = this
                                    }
                                },
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            Text(
                                "Camera preview unavailable.\nCheck camera permission and tracking state.",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }

                    // Right: status, sample previews, and actions
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                "Recognize me at the desk",
                                style = MaterialTheme.typography.titleLarge,
                            )
                            Text(
                                when {
                                    pendingEnrollment.isNotEmpty() && isEnrolled -> "Check these samples. Add them as a new variant (e.g. different glasses or lighting), replace all saved variants, or retake."
                                    pendingEnrollment.isNotEmpty() -> "Check these samples. If they look clear, save them as your on-device face template. Otherwise retake them."
                                    enrollmentBusy -> "Capturing $enrollmentCount of $ENROLLMENT_SAMPLES samples. Look toward the phone and your usual monitor positions."
                                    isEnrolled -> "$variantCount saved ${if (variantCount == 1) "variant" else "variants"} on this phone. Add a variant for different glasses, lighting, or angles."
                                    else -> "Adjust the phone until your face is clear in the preview, then capture samples from your usual desk position."
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                            if (samplePreviews.isNotEmpty()) {
                                Text(
                                    "Temporary sample previews · not saved",
                                    style = MaterialTheme.typography.labelSmall,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    samplePreviews.forEachIndexed { index, bitmap ->
                                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                            Image(
                                                bitmap = bitmap.asImageBitmap(),
                                                contentDescription = "Enrollment sample ${index + 1}",
                                                modifier = Modifier
                                                    .size(44.dp)
                                                    .clip(RoundedCornerShape(6.dp)),
                                            )
                                            Text(
                                                "${index + 1}",
                                                style = MaterialTheme.typography.labelSmall,
                                            )
                                        }
                                    }
                                }
                            }
                            enrollmentError?.let {
                                Text(
                                    "Setup issue: $it",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (pendingEnrollment.isNotEmpty()) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = {
                                            try {
                                                variantCount = FaceIdentityRecognizer(context).use {
                                                    it.enroll(pendingEnrollment, append = isEnrolled)
                                                    it.variantCount()
                                                }
                                                enrollmentError = null
                                                closeEnrollment()
                                            } catch (error: Exception) {
                                                enrollmentError = error.message ?: "Could not save these samples"
                                            }
                                        },
                                        modifier = Modifier.weight(1f),
                                    ) { Text(if (isEnrolled) "Add variant" else "Use samples") }
                                    OutlinedButton(
                                        onClick = {
                                            pendingEnrollment = emptyList()
                                            samplePreviews = emptyList()
                                            enrollmentCount = 0
                                            enrollmentError = null
                                            enrollmentBusy = true
                                        },
                                        modifier = Modifier.weight(1f),
                                    ) { Text("Retake") }
                                }
                                if (isEnrolled) {
                                    OutlinedButton(
                                        onClick = {
                                            try {
                                                variantCount = FaceIdentityRecognizer(context).use {
                                                    it.enroll(pendingEnrollment, append = false)
                                                    it.variantCount()
                                                }
                                                enrollmentError = null
                                                closeEnrollment()
                                            } catch (error: Exception) {
                                                enrollmentError = error.message ?: "Could not replace saved templates"
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) { Text("Replace all variants") }
                                }
                            } else {
                                Button(
                                    enabled = cameraEnabled && hasPermission && !enrollmentBusy,
                                    onClick = {
                                        enrollmentError = null
                                        enrollmentCount = 0
                                        samplePreviews = emptyList()
                                        pendingEnrollment = emptyList()
                                        enrollmentBusy = true
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        when {
                                            enrollmentBusy -> "Capturing…"
                                            isEnrolled -> "Add variant"
                                            else -> "Capture samples"
                                        },
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (isEnrolled && !enrollmentBusy && pendingEnrollment.isEmpty()) {
                                    OutlinedButton(
                                        onClick = {
                                            FaceIdentityRecognizer(context).use { it.clearEnrollment() }
                                            variantCount = 0
                                            enrollmentError = null
                                        },
                                        modifier = Modifier.weight(1f),
                                    ) { Text("Forget all") }
                                }
                                TextButton(
                                    onClick = closeEnrollment,
                                    modifier = Modifier.weight(1f),
                                ) { Text("Close") }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun Image.toBitmap(rotationDegrees: Int): Bitmap? {
    if (format != ImageFormat.YUV_420_888) return null
    val yPlane = planes[0]
    val uPlane = planes[1]
    val vPlane = planes[2]
    val nv21 = ByteArray(width * height * 3 / 2)
    var offset = 0
    for (row in 0 until height) {
        val rowStart = row * yPlane.rowStride
        for (col in 0 until width) nv21[offset++] = yPlane.buffer.get(rowStart + col * yPlane.pixelStride)
    }
    for (row in 0 until height / 2) {
        val uStart = row * uPlane.rowStride
        val vStart = row * vPlane.rowStride
        for (col in 0 until width / 2) {
            nv21[offset++] = vPlane.buffer.get(vStart + col * vPlane.pixelStride)
            nv21[offset++] = uPlane.buffer.get(uStart + col * uPlane.pixelStride)
        }
    }
    val jpeg = ByteArrayOutputStream()
    if (!YuvImage(nv21, ImageFormat.NV21, width, height, null).compressToJpeg(Rect(0, 0, width, height), 90, jpeg)) return null
    val bitmap = android.graphics.BitmapFactory.decodeByteArray(jpeg.toByteArray(), 0, jpeg.size()) ?: return null
    if (rotationDegrees == 0) return bitmap
    val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true).also { bitmap.recycle() }
}

private data class GuardFrame(val motion: Boolean, val dark: Boolean, val meanLuma: Float)

private class MotionDetector {
    private var previous: FloatArray? = null
    private var noiseFloor = 1.0f

    /**
     * Cheap luma grid difference on the Y plane with a noise-adaptive threshold.
     * Near-black frames are reported as dark so the guard can ignore them, and
     * global brightness shifts from auto-exposure are subtracted before diffing.
     */
    fun analyze(image: Image): GuardFrame {
        val yPlane = image.planes[0]
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) return GuardFrame(false, true, 0f)
        val cols = 32
        val rows = 24
        val grid = FloatArray(cols * rows)
        val buffer = yPlane.buffer
        val rowStride = yPlane.rowStride
        val pixelStride = yPlane.pixelStride
        var lumaSum = 0f
        for (row in 0 until rows) {
            val sourceY = (row * height / rows).coerceIn(0, height - 1)
            for (col in 0 until cols) {
                val sourceX = (col * width / cols).coerceIn(0, width - 1)
                val luma = (buffer.get(sourceY * rowStride + sourceX * pixelStride).toInt() and 0xff).toFloat()
                grid[row * cols + col] = luma
                lumaSum += luma
            }
        }
        val meanLuma = lumaSum / grid.size
        if (meanLuma < DARK_FRAME_LUMA) {
            previous = null
            return GuardFrame(false, true, meanLuma)
        }
        val last = previous
        previous = grid
        if (last == null) return GuardFrame(false, false, meanLuma)

        var signedSum = 0f
        for (index in grid.indices) signedSum += grid[index] - last[index]
        val meanShift = signedSum / grid.size

        val residual = FloatArray(grid.size)
        var residualSum = 0f
        for (index in grid.indices) {
            val value = kotlin.math.abs(grid[index] - last[index] - meanShift)
            residual[index] = value
            residualSum += value
        }
        val residualMean = residualSum / grid.size

        val minThreshold = if (meanLuma < DIM_FRAME_LUMA) MOTION_MIN_THRESHOLD_DIM else MOTION_MIN_THRESHOLD
        val threshold = (noiseFloor * MOTION_NOISE_FACTOR + MOTION_NOISE_MARGIN)
            .coerceIn(minThreshold, MOTION_MAX_THRESHOLD)
        var changedCells = 0
        for (value in residual) {
            if (value > threshold) changedCells++
        }
        val changedFraction = changedCells.toFloat() / residual.size
        val motion = residualMean >= threshold && changedFraction >= MOTION_CHANGED_FRACTION

        // Only let quiet frames teach the noise floor; motion frames must not
        // inflate it and mask the next real movement. Auto-exposure shifts are
        // already removed via meanShift above.
        val adapted = if (motion) {
            noiseFloor * 0.98f + residualMean * 0.02f
        } else {
            noiseFloor * 0.9f + residualMean * 0.1f
        }
        noiseFloor = adapted.coerceIn(0.3f, MOTION_MAX_THRESHOLD)
        return GuardFrame(motion, false, meanLuma)
    }
}

private fun Bitmap.toJpegBytes(maxWidth: Int, quality: Int): ByteArray? {
    val scaled = if (width > maxWidth) {
        Bitmap.createScaledBitmap(this, maxWidth, (height * maxWidth / width).coerceAtLeast(1), true)
    } else this
    return try {
        val output = ByteArrayOutputStream()
        if (scaled.compress(Bitmap.CompressFormat.JPEG, quality, output)) output.toByteArray() else null
    } finally {
        if (scaled !== this) scaled.recycle()
    }
}

private const val TAG = "FacePresenceCamera"
private const val ENROLLMENT_SAMPLES = 5
private const val MATCH_THRESHOLD = 0.52f
private const val REQUIRED_MATCH_HITS = 2
private const val GUARD_ANALYSIS_INTERVAL_MS = 1200L
private const val STREAM_ANALYSIS_INTERVAL_MS = 110L
private const val STREAM_JPEG_QUALITY = 60
private const val HUMAN_CHECK_INTERVAL_MS = 2500L
private const val TRACK_ALERT_COOLDOWN_MS = 4_000L
private const val TRACK_LOST_MS = 10_000L
private const val PERSON_CONFIDENCE = 0.55f
private const val DARK_FRAME_LUMA = 5f
private const val DIM_FRAME_LUMA = 40f
private const val MOTION_MIN_THRESHOLD = 5f
private const val MOTION_MIN_THRESHOLD_DIM = 3f
private const val MOTION_MAX_THRESHOLD = 24f
private const val MOTION_NOISE_FACTOR = 3f
private const val MOTION_NOISE_MARGIN = 2f
private const val MOTION_CHANGED_FRACTION = 0.02f
private const val GUARD_PHOTO_MAX_WIDTH = 720
private const val CAMERA_WATCHDOG_MS = 2_000L
private const val ANALYZER_STALL_MS = 6_000L
