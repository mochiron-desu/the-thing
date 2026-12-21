package com.thething.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.util.Log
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
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicInteger

@Composable
fun FacePresenceCamera(
    enabled: Boolean,
    trackingPaused: Boolean,
    enrollmentDialogOpen: Boolean,
    onEnrollmentDialogClose: () -> Unit,
    onFaceRecognized: () -> Unit,
    onTrackingState: (String) -> Unit,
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
    val latestTrackingState by rememberUpdatedState(onTrackingState)
    val latestEnrollmentBusy = rememberUpdatedState(enrollmentBusy)

    LaunchedEffect(cameraEnabled, hasPermission, trackingPaused) {
        when {
            trackingPaused -> latestTrackingState("paused")
            !hasPermission && enabled -> {
                permissionLauncher.launch(Manifest.permission.CAMERA)
                latestTrackingState("unavailable")
            }
            !cameraEnabled -> latestTrackingState("unavailable")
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

    DisposableEffect(cameraEnabled, hasPermission, lifecycleOwner, previewView) {
        if (!cameraEnabled || !hasPermission) return@DisposableEffect onDispose { }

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
        val listener = Runnable {
            try {
                val cameraProvider = providerFuture.get()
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
                    if (now - lastAnalysisMs.get() < 1800L) {
                        proxy.close()
                    } else {
                        lastAnalysisMs.set(now)
                        val mediaImage = proxy.image
                        if (mediaImage == null) proxy.close() else {
                            val rotation = proxy.imageInfo.rotationDegrees
                            detector.process(InputImage.fromMediaImage(mediaImage, rotation))
                                .addOnSuccessListener(executor) { faces ->
                                    try {
                                        val face = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
                                        if (face == null) {
                                            matchingHits.set(0)
                                            return@addOnSuccessListener
                                        }
                                        if (!latestEnrollmentBusy.value && collecting.get()) {
                                            collecting.set(false)
                                            synchronized(samples) { samples.clear() }
                                        } else if (latestEnrollmentBusy.value && !collecting.get()) {
                                            synchronized(samples) { samples.clear() }
                                            collecting.set(true)
                                        }
                                        val frame = mediaImage.toBitmap(rotation) ?: return@addOnSuccessListener
                                        try {
                                            val crop = frame.faceCrop(face.boundingBox) ?: return@addOnSuccessListener
                                            try {
                                                if (collecting.get() || recognizer.isEnrolled()) {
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
                                                        val streak = if (matched) {
                                                            matchingHits.incrementAndGet()
                                                        } else {
                                                            matchingHits.set(0)
                                                            0
                                                        }
                                                        Log.d(
                                                            TAG,
                                                            "sim=${"%.3f".format(sim)} threshold=$MATCH_THRESHOLD match=$matched streak=$streak/$REQUIRED_MATCH_HITS",
                                                        )
                                                        if (streak >= REQUIRED_MATCH_HITS) {
                                                            matchingHits.set(0)
                                                            if (latestTrackingActive.value) latestRecognized()
                                                        }
                                                    }
                                                }
                                            } finally {
                                                crop.recycle()
                                            }
                                        } finally {
                                            frame.recycle()
                                        }
                                    } catch (error: Exception) {
                                        Log.w(TAG, "Face embedding failed", error)
                                        if (collecting.get()) {
                                            enrollmentError = error.message ?: "Could not process this face"
                                            enrollmentBusy = false
                                            collecting.set(false)
                                        }
                                    }
                                }
                                .addOnFailureListener { error -> Log.w(TAG, "On-device face detection failed", error) }
                                .addOnCompleteListener(executor) { proxy.close() }
                        }
                    }
                }
                cameraProvider.unbindAll()
                if (preview == null) {
                    cameraProvider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
                } else {
                    cameraProvider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_FRONT_CAMERA, preview, analysis)
                }
                cameraBound = true
                latestTrackingState("active")
                Log.i(TAG, "Bound front camera for enrolled face recognition")
            } catch (error: Exception) {
                Log.w(TAG, "Front camera bind failed", error)
                cameraBound = false
                latestTrackingState("unavailable")
            }
        }
        providerFuture.addListener(listener, ContextCompat.getMainExecutor(context))

        onDispose {
            collecting.set(false)
            provider?.unbindAll()
            cameraBound = false
            latestTrackingState("unavailable")
            detector.close()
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

private const val TAG = "FacePresenceCamera"
private const val ENROLLMENT_SAMPLES = 5
private const val MATCH_THRESHOLD = 0.52f
private const val REQUIRED_MATCH_HITS = 2
