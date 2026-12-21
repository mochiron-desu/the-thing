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
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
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
    var isEnrolled by remember { mutableStateOf(FaceIdentityRecognizer(context).use { it.isEnrolled() }) }
    var enrollmentCount by remember { mutableIntStateOf(0) }
    var enrollmentBusy by remember { mutableStateOf(false) }
    var enrollmentError by remember { mutableStateOf<String?>(null) }
    var cameraBound by remember { mutableStateOf(false) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        hasPermission = it
    }
    val latestRecognized by rememberUpdatedState(onFaceRecognized)
    val latestTrackingActive = rememberUpdatedState(cameraEnabled)
    val latestEnrollmentClose by rememberUpdatedState(onEnrollmentDialogClose)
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

    DisposableEffect(cameraEnabled, hasPermission, lifecycleOwner) {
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
                                                        val complete = synchronized(samples) {
                                                            samples += embedding
                                                            enrollmentCount = samples.size
                                                            if (samples.size >= ENROLLMENT_SAMPLES) {
                                                                recognizer.enroll(samples.toList())
                                                                samples.clear()
                                                                collecting.set(false)
                                                                true
                                                            } else false
                                                        }
                                                        if (complete) {
                                                            isEnrolled = true
                                                            enrollmentBusy = false
                                                            enrollmentError = null
                                                            latestEnrollmentClose()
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
                cameraProvider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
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

    if (enrollmentDialogOpen) {
        AlertDialog(
            onDismissRequest = {
                enrollmentBusy = false
                onEnrollmentDialogClose()
            },
            title = { Text("Recognize me at the desk") },
            text = {
                Column {
                    Text(
                        when {
                            enrollmentBusy -> "Look at the front camera. Capturing $enrollmentCount of $ENROLLMENT_SAMPLES samples…"
                            isEnrolled -> "Your face template is stored only on this phone. Camera frames are processed locally and discarded."
                            else -> "Enroll a few camera samples so The Thing can recognize you instead of reacting to any face."
                        },
                    )
                    enrollmentError?.let { Text("Setup issue: $it") }
                }
            },
            confirmButton = {
                Button(
                    enabled = cameraEnabled && hasPermission && !enrollmentBusy,
                    onClick = {
                        enrollmentError = null
                        enrollmentCount = 0
                        enrollmentBusy = true
                    },
                ) { Text(if (isEnrolled) "Re-enroll" else "Enroll me") }
            },
            dismissButton = {
                Column {
                    if (isEnrolled && !enrollmentBusy) {
                        OutlinedButton(
                            onClick = {
                                FaceIdentityRecognizer(context).use { it.clearEnrollment() }
                                isEnrolled = false
                                enrollmentError = null
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Forget enrolled face") }
                    }
                    TextButton(onClick = {
                        enrollmentBusy = false
                        onEnrollmentDialogClose()
                    }) { Text("Close") }
                }
            },
        )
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
