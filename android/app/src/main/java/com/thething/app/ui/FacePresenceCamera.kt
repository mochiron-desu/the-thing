package com.thething.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Paint as AndroidPaint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.YuvImage
import android.media.Image
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import com.thething.app.net.CameraStreamFrames
import com.thething.app.net.LatestMachineStatus
import com.thething.app.net.PhotoRequests
import com.thething.app.net.TelegramNotifier
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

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
        val stopped = AtomicBoolean(false)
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
    val profileStore = remember { FaceIdentityRecognizer.sharedStore(context) }
    var variantCount by remember { mutableIntStateOf(profileStore.ownerVariantCount()) }
    var otherProfileCount by remember { mutableIntStateOf(profileStore.nonOwnerCount()) }
    LaunchedEffect(enrollmentDialogOpen) {
        if (enrollmentDialogOpen) {
            variantCount = profileStore.ownerVariantCount()
            otherProfileCount = profileStore.nonOwnerCount()
        }
    }
    val isEnrolled = variantCount > 0
    var enrollCategory by remember { mutableStateOf(FaceCategory.OWNER) }
    var enrollName by remember { mutableStateOf("") }
    var enrollmentCount by remember { mutableIntStateOf(0) }
    var enrollmentBusy by remember { mutableStateOf(false) }
    var enrollmentError by remember { mutableStateOf<String?>(null) }
    var cameraBound by remember { mutableStateOf(false) }
    var previewView by remember { mutableStateOf<PreviewView?>(null) }
    var pendingEnrollment by remember { mutableStateOf<List<FloatArray>>(emptyList()) }
    var pendingThumbJpeg by remember { mutableStateOf<ByteArray?>(null) }
    var samplePreviews by remember { mutableStateOf<List<Bitmap>>(emptyList()) }
    val latestOverlayRef = remember { AtomicReference<OverlaySnapshot?>(null) }
    var previewOverlay by remember { mutableStateOf<OverlaySnapshot?>(null) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        hasPermission = it
    }
    val latestRecognized by rememberUpdatedState(onFaceRecognized)
    val latestTrackingActive = rememberUpdatedState(cameraEnabled)
    val latestMonitorArmed = rememberUpdatedState(monitorArmed)
    val latestStreamRequested = rememberUpdatedState(streamRequested)
    val latestDialogOpen = rememberUpdatedState(enrollmentDialogOpen)
    val latestEnrollCategory = rememberUpdatedState(enrollCategory)
    val latestEnrollName = rememberUpdatedState(enrollName)
    val latestTrackingState by rememberUpdatedState(onTrackingState)
    val latestEnrollmentBusy = rememberUpdatedState(enrollmentBusy)
    val latestSnapshot by rememberUpdatedState(onSnapshot)
    val latestGuardEvent by rememberUpdatedState(onGuardEvent)
    var lastTrackingState by remember { mutableStateOf("") }

    fun refreshProfileCounts() {
        variantCount = profileStore.ownerVariantCount()
        otherProfileCount = profileStore.nonOwnerCount()
    }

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
                .setMinFaceSize(0.05f)
                .build(),
        )
        val providerFuture = ProcessCameraProvider.getInstance(context)
        var provider: ProcessCameraProvider? = null
        val lastAnalysisMs = AtomicLong(0L)
        val lastStreamEmitMs = AtomicLong(0L)
        val collecting = AtomicBoolean(false)
        val samples = mutableListOf<FloatArray>()
        var bestEnrollQuality = -1f
        var bestEnrollThumb: ByteArray? = null
        val motionDetector = MotionDetector()
        val objectDetector = ObjectDetection.getClient(
            ObjectDetectorOptions.Builder()
                .setDetectorMode(ObjectDetectorOptions.SINGLE_IMAGE_MODE)
                .enableMultipleObjects()
                .enableClassification()
                .build(),
        )
        val tracker = PersonTracker(TRACK_LOST_MS)
        val lastHumanCheckMs = AtomicLong(0L)
        val lastAlertMs = AtomicLong(0L)
        val lastOwnerSeenMs = AtomicLong(0L)
        val lastIdleLogMs = AtomicLong(0L)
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
                    .setTargetResolution(android.util.Size(960, 720))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                val preview = previewView?.let { view ->
                    Preview.Builder().build().also { it.setSurfaceProvider(view.surfaceProvider) }
                }
                fun publishOverlays(frameW: Int, frameH: Int, nowElapsed: Long, boxes: List<FaceOverlayBox>) {
                    val ordered = FaceOverlays.orderLeftToRight(boxes)
                    val snap = OverlaySnapshot(frameW, frameH, nowElapsed, ordered)
                    latestOverlayRef.set(snap)
                    if (latestDialogOpen.value) {
                        mainHandler.post { previewOverlay = snap }
                    }
                }

                analysis.setAnalyzer(executor) { proxy ->
                    val now = SystemClock.elapsedRealtime()
                    lastFrameMs.set(now)
                    try {
                        val armed = latestMonitorArmed.value
                        val streaming = latestStreamRequested.value
                        val dialogOpen = latestDialogOpen.value
                        val requestEpoch = PhotoRequests.current()
                        val forcePhoto = PhotoRequests.pending()

                        if (!forcePhoto && streaming && now - lastStreamEmitMs.get() >= STREAM_ANALYSIS_INTERVAL_MS) {
                            lastStreamEmitMs.set(now)
                            try {
                                val mediaImg = proxy.image
                                val streamFrame = mediaImg?.toBitmap(proxy.imageInfo.rotationDegrees)
                                if (streamFrame != null) {
                                    val streamWidth = streamFrame.width
                                    val streamHeight = streamFrame.height
                                    val snap = latestOverlayRef.get()?.takeIf { now - it.updatedAtElapsedMs <= OVERLAY_TTL_MS }
                                    val annotated = if (snap != null && snap.boxes.isNotEmpty()) {
                                        streamFrame.withFaceOverlays(snap.boxes, snap.frameWidth, snap.frameHeight)
                                    } else {
                                        streamFrame
                                    }
                                    val streamJpeg = annotated.toJpegBytes(640, STREAM_JPEG_QUALITY)
                                    if (annotated !== streamFrame) annotated.recycle()
                                    streamFrame.recycle()
                                    if (streamJpeg != null) {
                                        val facesJson = if (snap != null && snap.boxes.isNotEmpty()) {
                                            FaceOverlays.toStreamFacesJson(snap.boxes, snap.frameWidth, snap.frameHeight)
                                        } else {
                                            "[]"
                                        }
                                        CameraStreamFrames.emit(streamJpeg, streamWidth, streamHeight, facesJson = facesJson)
                                    }
                                }
                            } catch (_: Exception) {
                            }
                        }

                        val analysisIntervalMs = when {
                            latestEnrollmentBusy.value -> ENROLL_ANALYSIS_INTERVAL_MS
                            streaming || dialogOpen -> LIVE_OVERLAY_ANALYSIS_INTERVAL_MS
                            armed -> GUARD_ANALYSIS_INTERVAL_MS
                            else -> 1800L
                        }
                        if (!forcePhoto && now - lastAnalysisMs.get() < analysisIntervalMs) {
                            proxy.close()
                        } else {
                            lastAnalysisMs.set(now)
                            val mediaImage = proxy.image
                            if (mediaImage == null) {
                                proxy.close()
                            } else {
                                val rotation = proxy.imageInfo.rotationDegrees
                                val rotatedW = if (rotation % 180 != 0) mediaImage.height else mediaImage.width
                                val rotatedH = if (rotation % 180 != 0) mediaImage.width else mediaImage.height
                                if (forcePhoto) {
                                    val meta = PhotoRequests.takeMeta()
                                    PhotoRequests.markHandled(requestEpoch)
                                    fun sendCapturedFrame(rawFaces: List<Face>) {
                                        try {
                                            val frame = mediaImage.toBitmap(rotation)
                                            if (frame == null) {
                                                Log.w(TAG, "Photo request failed: could not decode frame")
                                                return
                                            }
                                            val photoBoxes = mutableListOf<FaceOverlayBox>()
                                            val matchedLabels = mutableListOf<String>()
                                            val sorted = rawFaces
                                                .sortedByDescending { it.boundingBox.width() * it.boundingBox.height() }
                                                .take(MAX_FACES_PER_FRAME)
                                            for (face in sorted) {
                                                val b = face.boundingBox
                                                val fid = newFrameId()
                                                var matched: FaceMatch? = null
                                                var bestSim = -1f
                                                var canSave = false
                                                val alignedCrop = frame.alignFace(face)
                                                if (alignedCrop != null) {
                                                    try {
                                                        canSave = alignedCrop.canSaveAsTemplate
                                                        val emb = recognizer.embed(alignedCrop.bitmap)
                                                        if (recognizer.hasAnyProfiles()) {
                                                            val idRes = recognizer.identify(emb)
                                                            matched = idRes.match
                                                            bestSim = idRes.bestSimilarity
                                                        }
                                                        val thumb = alignedCrop.bitmap.toFaceThumbnailJpeg()
                                                        PendingFaceVariants.put(
                                                            frameId = fid,
                                                            embedding = emb,
                                                            trackId = null,
                                                            quality = alignedCrop.quality,
                                                            canSaveTemplate = alignedCrop.canSaveAsTemplate,
                                                            thumbJpeg = thumb,
                                                            matchedProfileId = matched?.profileId,
                                                        )
                                                        RecentFaceSightings.observe(
                                                            trackId = "snap-$fid",
                                                            frameId = fid,
                                                            profileId = matched?.profileId,
                                                            name = matched?.name,
                                                            category = matched?.category,
                                                            similarity = matched?.similarity ?: bestSim,
                                                            thumbJpeg = thumb,
                                                            quality = alignedCrop.quality,
                                                        )
                                                    } finally {
                                                        alignedCrop.bitmap.recycle()
                                                    }
                                                }
                                                val label = FaceOverlays.formatLabel(
                                                    name = matched?.name,
                                                    category = matched?.category,
                                                    similarity = matched?.similarity ?: -1f,
                                                )
                                                matched?.name?.let { matchedLabels += it }
                                                photoBoxes += FaceOverlayBox(
                                                    left = b.left.toFloat(),
                                                    top = b.top.toFloat(),
                                                    right = b.right.toFloat(),
                                                    bottom = b.bottom.toFloat(),
                                                    label = label,
                                                    category = matched?.category,
                                                    frameId = fid,
                                                    profileId = matched?.profileId,
                                                    name = matched?.name,
                                                    similarity = matched?.similarity ?: bestSim,
                                                    canSaveTemplate = canSave,
                                                )
                                            }
                                            val orderedPhotoBoxes = FaceOverlays.orderLeftToRight(photoBoxes)
                                            publishOverlays(frame.width, frame.height, SystemClock.elapsedRealtime(), orderedPhotoBoxes)
                                            val photoSlots = orderedPhotoBoxes.map { box ->
                                                TelegramNotifier.AlertFaceSlot(
                                                    index = box.index,
                                                    frameId = box.frameId,
                                                    trackId = box.trackId,
                                                    matchedProfileId = box.profileId,
                                                    matchedName = box.name,
                                                    matchedCategory = box.category,
                                                    similarity = box.similarity,
                                                    isBodyOnly = box.isBodyOnly,
                                                    canSaveTemplate = box.canSaveTemplate,
                                                    cropJpeg = frame.cropZoomedFaceJpeg(box),
                                                )
                                            }
                                            val annotated = frame.copy(Bitmap.Config.ARGB_8888, true)
                                                ?.withFaceOverlays(orderedPhotoBoxes) ?: frame
                                            val jpeg = annotated.toJpegBytes(GUARD_PHOTO_MAX_WIDTH, 82)
                                            if (annotated !== frame) annotated.recycle()
                                            frame.recycle()
                                            if (jpeg != null) {
                                                val whenText = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                                                val facesNote = when {
                                                    orderedPhotoBoxes.size > 1 -> " • ${orderedPhotoBoxes.size} faces (#1..#${orderedPhotoBoxes.size})"
                                                    matchedLabels.isNotEmpty() -> " • Face: ${matchedLabels.joinToString(", ")}"
                                                    orderedPhotoBoxes.isNotEmpty() -> " • 1 unknown face"
                                                    else -> ""
                                                }
                                                val header = "The Thing • Snapshot at $whenText$facesNote"
                                                if (meta?.kind == "connector_request" && !meta.requestId.isNullOrBlank()) {
                                                    val base64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
                                                    Log.i(TAG, "Annotated photo captured for connector request (boxes=${orderedPhotoBoxes.size})")
                                                    latestSnapshot(meta.requestId, base64, header, meta.kind)
                                                } else {
                                                    val caption = LatestMachineStatus.formatPhotoCaption(header)
                                                    Log.i(TAG, "Annotated photo requested via camera bot (boxes=${orderedPhotoBoxes.size})")
                                                    TelegramNotifier.sendMultiFacePhoto(
                                                        context = context,
                                                        jpeg = jpeg,
                                                        headerTitle = header,
                                                        fullFallbackCaption = caption,
                                                        faces = photoSlots,
                                                    ) { ok, error ->
                                                        Log.i(TAG, "Photo result: ok=$ok error=${error ?: "none"}")
                                                    }
                                                }
                                            } else {
                                                Log.w(TAG, "Photo request failed: could not encode frame")
                                            }
                                        } catch (error: Exception) {
                                            Log.w(TAG, "Photo request failed", error)
                                        }
                                    }
                                    detector.process(InputImage.fromMediaImage(mediaImage, rotation))
                                        .addOnSuccessListener(executor) { faces -> sendCapturedFrame(faces) }
                                        .addOnFailureListener(executor) { sendCapturedFrame(emptyList()) }
                                        .addOnCompleteListener(executor) { runCatching { proxy.close() } }
                                    return@setAnalyzer
                                }
                                val guardFrame = if (armed) motionDetector.analyze(mediaImage) else null
                                val motion = guardFrame?.motion == true
                                val nearBlack = guardFrame?.dark == true
                                if (armed && nearBlack && !collecting.get()) {
                                    if (now - lastIdleLogMs.get() >= 15_000L) {
                                        lastIdleLogMs.set(now)
                                        Log.d(TAG, "Armed guard skipped near-black frame (luma=${"%.1f".format(guardFrame?.meanLuma ?: 0f)})")
                                    }
                                    proxy.close()
                                    return@setAnalyzer
                                }

                                fun expireLostTracks(nowElapsed: Long, emitEvents: Boolean) {
                                    tracker.expire(nowElapsed).forEach { lost ->
                                        if (emitEvents && (lost.alerted || lost.owner)) {
                                            val payload = JSONObject()
                                                .put("track_id", lost.id)
                                                .put("owner_recognized", lost.owner)
                                                .put("was_alerted", lost.alerted)
                                                .put("captured_at", System.currentTimeMillis() / 1000.0)
                                            lost.frameId?.let { payload.put("frame_id", it) }
                                            latestGuardEvent("presence_lost", payload.toString())
                                        }
                                    }
                                }

                                fun runAwayGuard(
                                    facesCount: Int,
                                    faceTracks: List<PersonTrack>,
                                ) {
                                    val guardNow = SystemClock.elapsedRealtime()
                                    expireLostTracks(guardNow, emitEvents = armed)
                                    if (!armed || nearBlack) return

                                    val hasUnresolvedFace = faceTracks.any { !it.owner && !it.trusted && !it.dismissed && !it.alerted }
                                    val due = motion || hasUnresolvedFace || guardNow - lastHumanCheckMs.get() >= HUMAN_CHECK_INTERVAL_MS
                                    if (!due) return
                                    lastHumanCheckMs.set(guardNow)
                                    val frame = mediaImage.toBitmap(rotation) ?: return
                                    val faceTrackIdList = faceTracks.map { it.id }

                                    objectDetector.process(InputImage.fromBitmap(frame, 0))
                                        .addOnSuccessListener(executor) { objects ->
                                            try {
                                                val frameW = frame.width.toFloat().coerceAtLeast(1f)
                                                val frameH = frame.height.toFloat().coerceAtLeast(1f)
                                                val detections = objects.mapNotNull { obj ->
                                                    val b = obj.boundingBox
                                                    val boxW = (b.right - b.left).toFloat()
                                                    val boxH = (b.bottom - b.top).toFloat()
                                                    val explicitPerson = obj.labels.any { label ->
                                                        label.text.equals("Person", ignoreCase = true) &&
                                                            label.confidence >= PERSON_CONFIDENCE
                                                    }
                                                    // ML Kit's bundled coarse classifier has no "Person" label;
                                                    // fall back to large moving foreground objects during motion.
                                                    val movingForeground = motion &&
                                                        boxH >= frameH * 0.22f &&
                                                        boxW >= frameW * 0.10f
                                                    if (!explicitPerson && !movingForeground) null else {
                                                        PersonDetection(
                                                            trackingId = obj.trackingId?.toString(),
                                                            box = com.thething.app.ui.Box(
                                                                b.left.toFloat(),
                                                                b.top.toFloat(),
                                                                b.right.toFloat(),
                                                                b.bottom.toFloat(),
                                                            ),
                                                        )
                                                    }
                                                }
                                                if (facesCount == 0 && (motion || guardNow - lastIdleLogMs.get() >= 15_000L)) {
                                                    lastIdleLogMs.set(guardNow)
                                                    Log.d(
                                                        TAG,
                                                        "Armed scan: faces=0 objects=${objects.size} personTracks=${detections.size} motion=$motion luma=${"%.1f".format(guardFrame?.meanLuma ?: -1f)}",
                                                    )
                                                }
                                                val personTracks = tracker.observePersons(
                                                    nowMs = guardNow,
                                                    detections = detections,
                                                    faceTrackIds = faceTrackIdList,
                                                )
                                                val candidateTracks = LinkedHashMap<String, PersonTrack>()
                                                personTracks.forEach { candidateTracks[it.id] = it }
                                                faceTracks.forEach { candidateTracks[it.id] = it }
                                                val alertNow = SystemClock.elapsedRealtime()
                                                val guardOverlays = FaceOverlays.orderLeftToRight(
                                                    candidateTracks.values.mapNotNull(FaceOverlays::fromTrack),
                                                )
                                                publishOverlays(frame.width, frame.height, alertNow, guardOverlays)

                                                for (track in candidateTracks.values) {
                                                    val personDetected = personTracks.any { it.id == track.id }
                                                    val hasFace = track.faceBox != null
                                                    if (PendingFaceVariants.isDismissed(track.id)) track.dismissed = true
                                                    if (PendingFaceVariants.isApproved(track.id)) track.trusted = true
                                                    if (track.dismissed || track.owner || track.trusted || track.alerted) continue
                                                    if (!personDetected && !hasFace) continue

                                                    val isWatch = track.matchedCategory == FaceCategory.WATCH
                                                    val isKnown = track.matchedCategory == FaceCategory.KNOWN
                                                    val singlePersonRecentOwner = candidateTracks.size <= 1 &&
                                                        facesCount <= 1 &&
                                                        track.matchedProfileId == null &&
                                                        (alertNow - lastOwnerSeenMs.get() in 1L..RECENT_OWNER_GRACE_WINDOW_MS)
                                                    val clearStranger = !singlePersonRecentOwner &&
                                                        track.matchedProfileId == null &&
                                                        track.bestSimilarity < CLEAR_STRANGER_MAX_SIM &&
                                                        track.lastEmbedding != null
                                                    val neededUnknownHits = when {
                                                        singlePersonRecentOwner -> 3
                                                        clearStranger -> 1
                                                        else -> REQUIRED_UNKNOWN_FACE_HITS
                                                    }
                                                    val faceReady = hasFace && (isWatch || isKnown || track.unknownFaceHits >= neededUnknownHits)
                                                    val bodyOnlyReady = !hasFace && personDetected &&
                                                        (alertNow - track.firstSeenMs >= BODY_ONLY_ALERT_GRACE_MS)
                                                    if (!faceReady && !bodyOnlyReady) continue

                                                    if (!isWatch && alertNow - lastAlertMs.get() < TRACK_ALERT_COOLDOWN_MS) continue
                                                    track.alerted = true
                                                    lastAlertMs.set(alertNow)
                                                    // Sibling faces already numbered & classifiable in this multi-face alert photo
                                                    // should not fire a duplicate photo 4s later unless on watchlist.
                                                    for (sibling in candidateTracks.values) {
                                                        if (
                                                            sibling.id != track.id &&
                                                            !sibling.owner &&
                                                            !sibling.trusted &&
                                                            sibling.faceBox != null &&
                                                            sibling.frameId != null &&
                                                            sibling.matchedCategory != FaceCategory.WATCH
                                                        ) {
                                                            sibling.alerted = true
                                                        }
                                                    }

                                                    val whenText = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                                                    val simBadge = if (track.bestSimilarity > 0f && track.matchedProfileId != null) {
                                                        " (${"%.2f".format(track.bestSimilarity)})"
                                                    } else ""
                                                    val reason = when {
                                                        isWatch -> "⚠️ Watchlist face: ${track.matchedName ?: "Flagged"}$simBadge"
                                                        isKnown -> "👤 Known face: ${track.matchedName ?: "Known"}$simBadge"
                                                        hasFace -> "Unknown face detected"
                                                        else -> "Person detected"
                                                    }
                                                    val multiNote = if (guardOverlays.size > 1) {
                                                        " • ${guardOverlays.size} people (#1..#${guardOverlays.size})"
                                                    } else ""
                                                    val header = "The Thing • $reason$multiNote at $whenText (motion=$motion)"
                                                    val caption = LatestMachineStatus.formatPhotoCaption(header)
                                                    Log.i(TAG, "Away guard detection: $reason boxes=${guardOverlays.size} motion=$motion track=${track.id}")
                                                    val alertSlots = guardOverlays.map { box ->
                                                        TelegramNotifier.AlertFaceSlot(
                                                            index = box.index,
                                                            frameId = box.frameId,
                                                            trackId = box.trackId,
                                                            matchedProfileId = box.profileId,
                                                            matchedName = box.name,
                                                            matchedCategory = box.category,
                                                            similarity = box.similarity,
                                                            isBodyOnly = box.isBodyOnly,
                                                            canSaveTemplate = box.canSaveTemplate,
                                                            cropJpeg = if (!box.isBodyOnly) frame.cropZoomedFaceJpeg(box) else null,
                                                        )
                                                    }
                                                    val annotated = frame.copy(Bitmap.Config.ARGB_8888, true)
                                                        ?.withFaceOverlays(guardOverlays) ?: frame
                                                    val jpeg = annotated.toJpegBytes(GUARD_PHOTO_MAX_WIDTH, 80)
                                                    if (annotated !== frame) annotated.recycle()
                                                    val feedbackFrameId = track.frameId ?: PendingFaceVariants.frameForTrack(track.id)
                                                    if (feedbackFrameId != null && track.frameId == null) track.frameId = feedbackFrameId
                                                    val primaryTarget = TelegramNotifier.AlertTarget(
                                                        frameId = feedbackFrameId,
                                                        trackId = track.id,
                                                        matchedProfileId = track.matchedProfileId,
                                                        matchedName = track.matchedName,
                                                        matchedCategory = track.matchedCategory,
                                                        canSaveTemplate = PendingFaceVariants.canSaveTemplate(feedbackFrameId, track.id),
                                                    )
                                                    if (jpeg != null && TelegramNotifier.isConfigured(context)) {
                                                        TelegramNotifier.sendMultiFacePhoto(
                                                            context = context,
                                                            jpeg = jpeg,
                                                            headerTitle = header,
                                                            fullFallbackCaption = caption,
                                                            faces = alertSlots,
                                                            primaryTarget = primaryTarget,
                                                        )
                                                    }
                                                    val payload = JSONObject()
                                                        .put("owner_recognized", false)
                                                        .put("person_detected", personDetected)
                                                        .put("person_confidence", if (personDetected) PERSON_CONFIDENCE.toDouble() else 0.0)
                                                        .put("track_id", track.id)
                                                        .put("track_first_seen", track.firstSeenMs)
                                                        .put("caption", caption)
                                                        .put("captured_at", System.currentTimeMillis() / 1000.0)
                                                    track.matchedProfileId?.let { payload.put("matched_profile_id", it) }
                                                    track.matchedName?.let { payload.put("matched_name", it) }
                                                    track.matchedCategory?.let { payload.put("matched_category", it) }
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
                                }

                                detector.process(InputImage.fromMediaImage(mediaImage, rotation))
                                    .addOnSuccessListener(executor) { rawFaces ->
                                        val faceTracks = mutableListOf<PersonTrack>()
                                        try {
                                            if (!latestEnrollmentBusy.value && collecting.get()) {
                                                collecting.set(false)
                                                synchronized(samples) {
                                                    samples.clear()
                                                    bestEnrollQuality = -1f
                                                    bestEnrollThumb = null
                                                }
                                            } else if (latestEnrollmentBusy.value && !collecting.get()) {
                                                synchronized(samples) {
                                                    samples.clear()
                                                    bestEnrollQuality = -1f
                                                    bestEnrollThumb = null
                                                }
                                                collecting.set(true)
                                            }

                                            val sortedFaces: List<Face> = rawFaces
                                                .sortedByDescending { it.boundingBox.width() * it.boundingBox.height() }
                                                .take(if (collecting.get()) 1 else MAX_FACES_PER_FRAME)
                                            val livePreviewBoxes = mutableListOf<FaceOverlayBox>()

                                            if (sortedFaces.isNotEmpty()) {
                                                val frame = mediaImage.toBitmap(rotation)
                                                if (frame != null) {
                                                    try {
                                                        val usedTrackIds = HashSet<String>()
                                                        val faceNow = SystemClock.elapsedRealtime()
                                                        val shouldEmbed = collecting.get() || recognizer.hasAnyProfiles() || armed || dialogOpen || streaming

                                                        for (face in sortedFaces) {
                                                            val b = face.boundingBox
                                                            val track = tracker.observeFace(
                                                                nowMs = faceNow,
                                                                box = com.thething.app.ui.Box(
                                                                    b.left.toFloat(),
                                                                    b.top.toFloat(),
                                                                    b.right.toFloat(),
                                                                    b.bottom.toFloat(),
                                                                ),
                                                                excludeIds = usedTrackIds,
                                                            )
                                                            usedTrackIds += track.id
                                                            faceTracks += track
                                                            if (PendingFaceVariants.isApproved(track.id)) track.trusted = true
                                                            if (PendingFaceVariants.isDismissed(track.id)) track.dismissed = true

                                                            if (!shouldEmbed) continue
                                                            val alignedCrop = frame.alignFace(face) ?: continue
                                                            try {
                                                                if (collecting.get()) {
                                                                    if (!alignedCrop.canSaveAsTemplate) {
                                                                        Log.d(TAG, "Skipping unclear enrollment frame: aligned=${alignedCrop.aligned} eyeDist=${"%.1f".format(alignedCrop.eyeDistance)} yaw=${"%.1f".format(alignedCrop.headYaw)}")
                                                                        val hintLabel = if (!alignedCrop.aligned || alignedCrop.eyeDistance < AlignedFaceCrop.MIN_TEMPLATE_EYE_DIST_PX) {
                                                                            "Move closer"
                                                                        } else {
                                                                            "Look toward camera"
                                                                        }
                                                                        livePreviewBoxes += FaceOverlayBox(
                                                                            left = b.left.toFloat(),
                                                                            top = b.top.toFloat(),
                                                                            right = b.right.toFloat(),
                                                                            bottom = b.bottom.toFloat(),
                                                                            label = hintLabel,
                                                                            category = null,
                                                                        )
                                                                        continue
                                                                    }
                                                                    val embedding = recognizer.embed(alignedCrop.bitmap)
                                                                    val previewBitmap = Bitmap.createScaledBitmap(alignedCrop.bitmap, 88, 88, true).let {
                                                                        if (it === alignedCrop.bitmap) it.copy(Bitmap.Config.ARGB_8888, false) else it
                                                                    }
                                                                    val candidateThumb = alignedCrop.bitmap.toFaceThumbnailJpeg()
                                                                    var capturedNow = 0
                                                                    val complete = synchronized(samples) {
                                                                        samples += embedding
                                                                        if (candidateThumb != null && alignedCrop.quality >= bestEnrollQuality) {
                                                                            bestEnrollQuality = alignedCrop.quality
                                                                            bestEnrollThumb = candidateThumb
                                                                        }
                                                                        capturedNow = samples.size
                                                                        enrollmentCount = samples.size
                                                                        samplePreviews = samplePreviews + previewBitmap
                                                                        if (samples.size >= ENROLLMENT_SAMPLES) {
                                                                            pendingEnrollment = samples.toList()
                                                                            pendingThumbJpeg = bestEnrollThumb
                                                                            samples.clear()
                                                                            collecting.set(false)
                                                                            true
                                                                        } else false
                                                                    }
                                                                    val targetLabel = if (latestEnrollCategory.value == FaceCategory.OWNER) {
                                                                        "Owner"
                                                                    } else {
                                                                        latestEnrollName.value.ifBlank { FaceCategory.label(latestEnrollCategory.value) }
                                                                    }
                                                                    livePreviewBoxes += FaceOverlayBox(
                                                                        left = b.left.toFloat(),
                                                                        top = b.top.toFloat(),
                                                                        right = b.right.toFloat(),
                                                                        bottom = b.bottom.toFloat(),
                                                                        label = "$targetLabel ($capturedNow/$ENROLLMENT_SAMPLES)",
                                                                        category = latestEnrollCategory.value,
                                                                    )
                                                                    if (complete) {
                                                                        enrollmentBusy = false
                                                                    }
                                                                } else {
                                                                    val embedding = recognizer.embed(alignedCrop.bitmap)
                                                                    val smoothed = if (alignedCrop.aligned && track.lastEmbedding != null) {
                                                                        FaceProfileStore.averageEmbeddings(listOf(track.lastEmbedding!!, embedding))
                                                                    } else null
                                                                    if (alignedCrop.aligned) {
                                                                        track.lastEmbedding = embedding
                                                                    }

                                                                    val idResult = recognizer.identify(embedding, smoothed)
                                                                    track.bestSimilarity = idResult.bestSimilarity
                                                                    val matched = idResult.match
                                                                    val fid = track.frameId ?: newFrameId().also { track.frameId = it }

                                                                    if (matched != null) {
                                                                        track.unknownFaceHits = 0
                                                                        val sameCandidate = track.candidateProfileId == matched.profileId
                                                                        val streak = if (sameCandidate) track.matchStreak + 1 else 1
                                                                        track.candidateProfileId = matched.profileId
                                                                        track.matchStreak = streak
                                                                        val confirmed = matched.similarity >= FaceIdentityRecognizer.HIGH_CONFIDENCE_THRESHOLD ||
                                                                            streak >= REQUIRED_MATCH_HITS

                                                                        if (confirmed) {
                                                                            track.matchedProfileId = matched.profileId
                                                                            track.matchedName = matched.name
                                                                            track.matchedCategory = matched.category
                                                                            recognizer.store.recordSighting(matched.profileId)

                                                                            if (matched.isOwner) {
                                                                                track.owner = true
                                                                                track.trusted = true
                                                                                track.dismissed = false
                                                                                lastOwnerSeenMs.set(faceNow)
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
                                                                            } else if (matched.category == FaceCategory.TRUSTED) {
                                                                                track.trusted = true
                                                                                track.dismissed = false
                                                                            }
                                                                        }
                                                                    } else {
                                                                        track.matchStreak = 0
                                                                        track.candidateProfileId = null
                                                                        if (!track.owner && !track.trusted) {
                                                                            track.unknownFaceHits += 1
                                                                        } else if (track.owner) {
                                                                            // Keep owner lease alive if already verified on this continuous track.
                                                                            lastOwnerSeenMs.set(faceNow)
                                                                        }
                                                                    }

                                                                    val prevSample = PendingFaceVariants.resolveSample(fid, track.id)
                                                                    val shouldRefreshThumb = prevSample?.thumbJpeg == null ||
                                                                        (alignedCrop.canSaveAsTemplate && alignedCrop.quality > prevSample.quality * 1.05f)
                                                                    val thumbJpeg = if (shouldRefreshThumb) {
                                                                        alignedCrop.bitmap.toFaceThumbnailJpeg()
                                                                    } else {
                                                                        prevSample?.thumbJpeg
                                                                    }
                                                                    if (!PendingFaceVariants.isDismissed(track.id)) {
                                                                        PendingFaceVariants.put(
                                                                            frameId = fid,
                                                                            embedding = embedding,
                                                                            trackId = track.id,
                                                                            quality = alignedCrop.quality,
                                                                            canSaveTemplate = alignedCrop.canSaveAsTemplate,
                                                                            thumbJpeg = thumbJpeg,
                                                                            matchedProfileId = track.matchedProfileId,
                                                                        )
                                                                    }
                                                                    RecentFaceSightings.observe(
                                                                        trackId = track.id,
                                                                        frameId = fid,
                                                                        profileId = track.matchedProfileId ?: if (track.owner) FaceProfileStore.OWNER_ID else null,
                                                                        name = track.matchedName ?: if (track.owner) "Owner" else null,
                                                                        category = track.matchedCategory ?: if (track.owner) FaceCategory.OWNER else null,
                                                                        similarity = track.bestSimilarity,
                                                                        thumbJpeg = thumbJpeg,
                                                                        quality = alignedCrop.quality,
                                                                    )

                                                                    Log.d(
                                                                        TAG,
                                                                        "sim=${"%.3f".format(idResult.bestSimilarity)} threshold=${FaceIdentityRecognizer.MATCH_THRESHOLD} " +
                                                                            "best=${idResult.bestProfileName ?: "none"}[${idResult.bestProfileCategory ?: "-"}] " +
                                                                            "match=${matched?.name ?: "none"} aligned=${alignedCrop.aligned} " +
                                                                            "streak=${track.matchStreak}/$REQUIRED_MATCH_HITS unk=${track.unknownFaceHits} track=${track.id}",
                                                                    )
                                                                }
                                                            } finally {
                                                                alignedCrop.bitmap.recycle()
                                                            }
                                                        }
                                                        val boxesNow = if (livePreviewBoxes.isNotEmpty()) {
                                                            livePreviewBoxes.toList()
                                                        } else {
                                                            faceTracks.mapNotNull(FaceOverlays::fromTrack)
                                                        }
                                                        publishOverlays(frame.width, frame.height, faceNow, boxesNow)
                                                    } finally {
                                                        frame.recycle()
                                                    }
                                                }
                                            } else {
                                                publishOverlays(rotatedW, rotatedH, SystemClock.elapsedRealtime(), emptyList())
                                            }
                                            runAwayGuard(rawFaces.size, faceTracks)
                                        } catch (error: Exception) {
                                            Log.w(TAG, "Face embedding failed", error)
                                            if (collecting.get()) {
                                                enrollmentError = error.message ?: "Could not process this face"
                                                enrollmentBusy = false
                                                collecting.set(false)
                                            }
                                            runAwayGuard(0, emptyList())
                                        }
                                    }
                                    .addOnFailureListener(executor) { error ->
                                        Log.w(TAG, "On-device face detection failed", error)
                                        runAwayGuard(0, emptyList())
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
                lastFrameMs.set(SystemClock.elapsedRealtime())
                cameraBound = true
                reportTracking("active")
                Log.i(TAG, "Bound front camera for aligned multi-person face recognition")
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
        val watchdog = object : Runnable {
            override fun run() {
                if (disposed.get()) return
                val nowMs = SystemClock.elapsedRealtime()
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
        pendingThumbJpeg = null
        samplePreviews = emptyList()
        previewOverlay = null
        enrollCategory = FaceCategory.OWNER
        enrollName = ""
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
                            FacePreviewOverlay(
                                snapshot = previewOverlay,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            Text(
                                "Camera preview unavailable.\nCheck camera permission and tracking state.",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }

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
                                "Aligned Face Recognition",
                                style = MaterialTheme.typography.titleLarge,
                            )
                            Text(
                                when {
                                    pendingEnrollment.isNotEmpty() -> "Samples are landmark-aligned. Choose who this is below and save, or retake."
                                    enrollmentBusy -> "Capturing $enrollmentCount of $ENROLLMENT_SAMPLES aligned samples. Look toward the phone and your usual monitor angles."
                                    isEnrolled || otherProfileCount > 0 ->
                                        "Owner: $variantCount ${if (variantCount == 1) "variant" else "variants"} • Others: $otherProfileCount remembered ${if (otherProfileCount == 1) "person" else "people"}. Manage & sort all faces in Telegram with /faces."
                                    else -> "Position your face clearly in the preview and capture aligned samples (try normal + dim lighting or glasses variants)."
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )

                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                FaceCategory.ALL.forEach { cat ->
                                    FilterChip(
                                        selected = enrollCategory == cat,
                                        onClick = { enrollCategory = cat },
                                        label = { Text("${FaceCategory.badge(cat)} ${FaceCategory.label(cat)}") },
                                    )
                                }
                            }
                            if (enrollCategory != FaceCategory.OWNER) {
                                OutlinedTextField(
                                    value = enrollName,
                                    onValueChange = { enrollName = it.take(32) },
                                    label = { Text("Name (e.g. Siya, Roommate)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }

                            if (samplePreviews.isNotEmpty()) {
                                Text(
                                    "Aligned 128x128 previews • temporary",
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
                                val savingOwner = enrollCategory == FaceCategory.OWNER
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = {
                                            try {
                                                FaceIdentityRecognizer(context).use {
                                                    it.enroll(
                                                        samples = pendingEnrollment,
                                                        append = true,
                                                        category = enrollCategory,
                                                        name = enrollName.takeIf { n -> n.isNotBlank() },
                                                        thumbJpeg = pendingThumbJpeg,
                                                    )
                                                }
                                                refreshProfileCounts()
                                                enrollmentError = null
                                                closeEnrollment()
                                            } catch (error: Exception) {
                                                enrollmentError = error.message ?: "Could not save these samples"
                                            }
                                        },
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Text(
                                            when {
                                                savingOwner && isEnrolled -> "Add my variant"
                                                savingOwner -> "Save as me"
                                                else -> "Save ${FaceCategory.label(enrollCategory)}"
                                            },
                                        )
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            pendingEnrollment = emptyList()
                                            pendingThumbJpeg = null
                                            samplePreviews = emptyList()
                                            enrollmentCount = 0
                                            enrollmentError = null
                                            enrollmentBusy = true
                                        },
                                        modifier = Modifier.weight(1f),
                                    ) { Text("Retake") }
                                }
                                if (savingOwner && isEnrolled) {
                                    OutlinedButton(
                                        onClick = {
                                            try {
                                                FaceIdentityRecognizer(context).use {
                                                    it.enroll(
                                                        samples = pendingEnrollment,
                                                        append = false,
                                                        category = FaceCategory.OWNER,
                                                        thumbJpeg = pendingThumbJpeg,
                                                    )
                                                }
                                                refreshProfileCounts()
                                                enrollmentError = null
                                                closeEnrollment()
                                            } catch (error: Exception) {
                                                enrollmentError = error.message ?: "Could not replace saved templates"
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) { Text("Replace my variants") }
                                }
                            } else {
                                Button(
                                    enabled = cameraEnabled && hasPermission && !enrollmentBusy,
                                    onClick = {
                                        enrollmentError = null
                                        enrollmentCount = 0
                                        samplePreviews = emptyList()
                                        pendingEnrollment = emptyList()
                                        pendingThumbJpeg = null
                                        enrollmentBusy = true
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        when {
                                            enrollmentBusy -> "Capturing…"
                                            enrollCategory == FaceCategory.OWNER && isEnrolled -> "Add my variant"
                                            enrollCategory != FaceCategory.OWNER -> "Capture ${FaceCategory.label(enrollCategory)} face"
                                            else -> "Capture samples"
                                        },
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (isEnrolled && !enrollmentBusy && pendingEnrollment.isEmpty() && enrollCategory == FaceCategory.OWNER) {
                                    OutlinedButton(
                                        onClick = {
                                            FaceIdentityRecognizer(context).use { it.clearEnrollment() }
                                            refreshProfileCounts()
                                            enrollmentError = null
                                        },
                                        modifier = Modifier.weight(1f),
                                    ) { Text("Forget my face") }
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

private fun newFrameId(): String =
    "f-" + UUID.randomUUID().toString().replace("-", "").take(8)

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
    val opts = BitmapFactory.Options().apply { inMutable = true }
    val bitmap = BitmapFactory.decodeByteArray(jpeg.toByteArray(), 0, jpeg.size(), opts) ?: return null
    if (rotationDegrees == 0) return bitmap
    val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true).also { bitmap.recycle() }
}

private data class GuardFrame(val motion: Boolean, val dark: Boolean, val meanLuma: Float)

private class MotionDetector {
    private var previous: FloatArray? = null
    private var noiseFloor = 1.0f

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

@Composable
private fun FacePreviewOverlay(
    snapshot: OverlaySnapshot?,
    modifier: Modifier = Modifier,
) {
    val active = snapshot?.takeIf {
        it.boxes.isNotEmpty() && SystemClock.elapsedRealtime() - it.updatedAtElapsedMs <= OVERLAY_TTL_MS
    } ?: return

    Canvas(modifier = modifier) {
        val viewW = size.width
        val viewH = size.height
        if (viewW <= 0f || viewH <= 0f) return@Canvas
        val minDim = kotlin.math.min(viewW, viewH)
        val strokePx = kotlin.math.max(3f, minDim * 0.006f)
        val cornerRadius = kotlin.math.max(8f, minDim * 0.018f)
        val textSizePx = (minDim * 0.038f).coerceIn(18f, 34f)
        val padH = textSizePx * 0.48f
        val padV = textSizePx * 0.28f

        val haloPaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            style = AndroidPaint.Style.STROKE
            strokeWidth = strokePx + 3f
            color = FaceOverlays.COLOR_HALO
        }
        val boxPaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            style = AndroidPaint.Style.STROKE
            strokeWidth = strokePx
        }
        val pillFillPaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            style = AndroidPaint.Style.FILL
            color = FaceOverlays.COLOR_PILL_BG
        }
        val pillStrokePaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            style = AndroidPaint.Style.STROKE
            strokeWidth = kotlin.math.max(1.5f, strokePx * 0.55f)
        }
        val textPaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textSize = textSizePx
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        val fm = textPaint.fontMetrics
        val textHeight = fm.descent - fm.ascent

        val native = drawContext.canvas.nativeCanvas
        for (item in active.boxes) {
            val mapped = FaceOverlays.mapToFillCenterPreview(
                box = item,
                srcWidth = active.frameWidth,
                srcHeight = active.frameHeight,
                viewWidth = viewW,
                viewHeight = viewH,
                mirrorX = true,
            )
            val rect = RectF(
                mapped.left.coerceIn(2f, viewW - 4f),
                mapped.top.coerceIn(2f, viewH - 4f),
                mapped.right.coerceIn(4f, viewW - 2f),
                mapped.bottom.coerceIn(4f, viewH - 2f),
            )
            if (rect.width() < 6f || rect.height() < 6f) continue

            val accent = FaceOverlays.colorArgb(item.category, item.isBodyOnly)
            boxPaint.color = accent
            pillStrokePaint.color = accent

            native.drawRoundRect(rect, cornerRadius, cornerRadius, haloPaint)
            native.drawRoundRect(rect, cornerRadius, cornerRadius, boxPaint)

            val pillLabel = item.displayLabel
            val textWidth = textPaint.measureText(pillLabel)
            val pillW = textWidth + padH * 2f
            val pillH = textHeight + padV * 2f
            val origin = FaceOverlays.computePillOrigin(
                boxLeft = rect.left,
                boxTop = rect.top,
                boxBottom = rect.bottom,
                pillWidth = pillW,
                pillHeight = pillH,
                canvasWidth = viewW,
                canvasHeight = viewH,
            )
            val pillRect = RectF(origin.x, origin.y, origin.x + pillW, origin.y + pillH)
            val pillRadius = kotlin.math.min(cornerRadius, pillH * 0.38f)
            native.drawRoundRect(pillRect, pillRadius, pillRadius, pillFillPaint)
            native.drawRoundRect(pillRect, pillRadius, pillRadius, pillStrokePaint)
            native.drawText(
                pillLabel,
                pillRect.left + padH,
                pillRect.top + padV - fm.ascent,
                textPaint,
            )
        }
    }
}

private const val TAG = "FacePresenceCamera"
private const val ENROLLMENT_SAMPLES = 5
private const val MAX_FACES_PER_FRAME = 4
private const val REQUIRED_MATCH_HITS = 2
private const val REQUIRED_UNKNOWN_FACE_HITS = 2
private const val BODY_ONLY_ALERT_GRACE_MS = 2_000L
private const val RECENT_OWNER_GRACE_WINDOW_MS = 15_000L
private const val CLEAR_STRANGER_MAX_SIM = 0.35f
private const val ENROLL_ANALYSIS_INTERVAL_MS = 550L
private const val LIVE_OVERLAY_ANALYSIS_INTERVAL_MS = 350L
private const val GUARD_ANALYSIS_INTERVAL_MS = 750L
private const val STREAM_ANALYSIS_INTERVAL_MS = 110L
private const val OVERLAY_TTL_MS = 2_400L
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
