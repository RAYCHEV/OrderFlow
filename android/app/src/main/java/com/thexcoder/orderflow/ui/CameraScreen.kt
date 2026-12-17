package com.thexcoder.orderflow.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.view.HapticFeedbackConstants
import android.util.Size
import androidx.camera.core.ExperimentalZeroShutterLag
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.common.InputImage
import com.thexcoder.orderflow.data.PhotoTiming
import java.io.File
import com.thexcoder.orderflow.data.PHOTO_QUEUE_LIMIT
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/** CameraX preview, offline barcode analysis, and JPEG capture. No public file is exposed. */
@androidx.annotation.OptIn(ExperimentalGetImage::class, ExperimentalZeroShutterLag::class)
@Composable
fun CameraScreen(
    scanning: Boolean,
    busy: Boolean,
    onBarcode: (String) -> Unit,
    onCancel: () -> Unit,
    singleBarcode: Boolean = false,
    barcodeSubject: String = "employee barcode",
    queueSize: Int = 0,
    onCapture: ((File, (Exception?) -> Unit) -> Unit, (String?) -> Unit) -> Unit = { _, _ -> },
    barcodeFormats: List<Int> = emptyList(),
    photoStatus: @Composable () -> Unit = {}
) {
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var granted by remember { mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    var permissionDenied by remember { mutableStateOf(false) }
    val requestPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
        permissionDenied = !it
    }
    var error by remember { mutableStateOf<String?>(null) }
    var takingPhoto by remember { mutableStateOf(false) }
    var capture by remember { mutableStateOf<ImageCapture?>(null) }
    val currentBarcode by rememberUpdatedState(onBarcode)
    var capturedLocally by remember { mutableStateOf(false) }
    var captureFeedback by remember { mutableIntStateOf(0) }
    LaunchedEffect(captureFeedback) {
        if (captureFeedback > 0) {
            kotlinx.coroutines.delay(900)
            capturedLocally = false
        }
    }
    val currentBusy by rememberUpdatedState(busy)
    val previewView = remember(context) { PreviewView(context).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE } }

    BackHandler(enabled = !scanning) {
        if (!takingPhoto) onCancel()
    }

    if (!granted) {
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Camera permission", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(12.dp))
            Text(when {
                singleBarcode && permissionDenied -> "Camera permission was denied. Cancel to enter the barcode manually."
                scanning -> "Allow the camera to scan an $barcodeSubject. Barcode recognition runs on this device."
                else -> "Allow the camera to photograph this order."
            })
            Spacer(Modifier.height(24.dp))
            Button(onClick = { requestPermission.launch(Manifest.permission.CAMERA) }) { Text("Allow camera") }
            TextButton(onClick = onCancel) { Text(if (singleBarcode) "Cancel" else "Back") }
        }
        return
    }

    DisposableEffect(lifecycleOwner, previewView, scanning, singleBarcode, barcodeFormats) {
        val executor = Executors.newSingleThreadExecutor()
        val mainExecutor = ContextCompat.getMainExecutor(context)
        val initializing = PhotoTiming.now()
        val streamObserver = androidx.lifecycle.Observer<PreviewView.StreamState> {
            if (!scanning && it == PreviewView.StreamState.STREAMING) PhotoTiming.log("preview_streaming", initializing)
        }
        previewView.previewStreamState.observe(lifecycleOwner, streamObserver)
        val providerFuture = ProcessCameraProvider.getInstance(context)
        val scanner = if (!scanning) null else if (barcodeFormats.isEmpty()) BarcodeScanning.getClient() else {
            val options = BarcodeScannerOptions.Builder()
                .setBarcodeFormats(barcodeFormats.first(), *barcodeFormats.drop(1).toIntArray()).build()
            BarcodeScanning.getClient(options)
        }
        val nextBarcodeAt = AtomicLong(0L)
        var disposed = false
        var boundProvider: ProcessCameraProvider? = null
        val preview = Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
        val imageCapture = if (!scanning) ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setJpegQuality(92)
            .setResolutionSelector(ResolutionSelector.Builder().setResolutionStrategy(
                ResolutionStrategy(Size(3264, 2448), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
            ).build())
            .build() else null
        val analysis = if (scanning) ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build() else null
        analysis?.setAnalyzer(executor) { proxy ->
            val image = proxy.image
            if (image == null || currentBusy || android.os.SystemClock.elapsedRealtime() < nextBarcodeAt.get()) {
                proxy.close()
            } else {
                try {
                    scanner!!.process(InputImage.fromMediaImage(image, proxy.imageInfo.rotationDegrees))
                        .addOnSuccessListener(mainExecutor) { codes ->
                            val value = codes.firstOrNull { !it.rawValue.isNullOrBlank() }?.rawValue
                            if (!disposed && !currentBusy && value != null) {
                                val now = android.os.SystemClock.elapsedRealtime()
                                val previous = nextBarcodeAt.get()
                                val next = if (singleBarcode) Long.MAX_VALUE else now + 2500L
                                if (now >= previous && nextBarcodeAt.compareAndSet(previous, next)) {
                                    if (singleBarcode) {
                                        analysis.clearAnalyzer()
                                        val feedback = if (Build.VERSION.SDK_INT >= 30) {
                                            HapticFeedbackConstants.CONFIRM
                                        } else HapticFeedbackConstants.VIRTUAL_KEY
                                        view.performHapticFeedback(feedback)
                                    }
                                    currentBarcode(value)
                                }
                            }
                        }
                        .addOnFailureListener(mainExecutor) { failure ->
                            if (!disposed) error = failure.localizedMessage ?: "Barcode could not be read. Try again."
                        }
                        .addOnCompleteListener { proxy.close() }
                } catch (failure: Exception) {
                    proxy.close()
                    mainExecutor.execute { if (!disposed) error = failure.localizedMessage ?: "Camera analysis failed." }
                }
            }
        }
        providerFuture.addListener({
            if (!disposed) {
                try {
                    val provider = providerFuture.get()
                    val useCases = listOfNotNull(preview, imageCapture, analysis).toTypedArray()
                    val camera = provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, *useCases)
                    boundProvider = provider
                    capture = imageCapture
                    if (!scanning) {
                        PhotoTiming.log("camera_bound", initializing)
                        PhotoTiming.cameraInfo(camera.cameraInfo.isZslSupported, imageCapture?.resolutionInfo?.resolution)
                    }
                } catch (failure: Exception) {
                    error = failure.localizedMessage ?: "Unable to open the camera."
                }
            }
        }, mainExecutor)
        onDispose {
            disposed = true
            previewView.previewStreamState.removeObserver(streamObserver)
            capture = null
            analysis?.clearAnalyzer()
            boundProvider?.unbind(*listOfNotNull(preview, imageCapture, analysis).toTypedArray())
            scanner?.close()
            executor.shutdown()
        }
    }

    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black)) {
            AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
            Surface(color = Color.Black.copy(alpha = 0.72f), contentColor = Color.White, modifier = Modifier.align(Alignment.TopCenter).padding(16.dp)) {
                Text(if (scanning) "Place the $barcodeSubject inside the camera view" else "Photograph the order clearly", modifier = Modifier.padding(14.dp))
            }
        }
        Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(bottom = 12.dp)) }
            if (!scanning) {
                photoStatus()
                if (capturedLocally) Text("Photo captured locally", style = MaterialTheme.typography.labelMedium)
                val bufferFull = queueSize >= PHOTO_QUEUE_LIMIT
                if (bufferFull) Text("Photo queue full. Wait for photos to save or retry failed photos.")
                Button(
                    enabled = capture != null && !takingPhoto && !busy && !bufferFull,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        if (takingPhoto || currentBusy || bufferFull) return@Button
                        val camera = capture ?: return@Button
                        val shutter = PhotoTiming.now()
                        takingPhoto = true
                        error = null
                        onCapture({ photo, complete ->
                            val submitted = PhotoTiming.now()
                            try {
                                check(capture === camera) { "Camera closed before capture. Try again." }
                                camera.targetRotation = previewView.display?.rotation ?: android.view.Surface.ROTATION_0
                                camera.takePicture(ImageCapture.OutputFileOptions.Builder(photo).build(),
                                    ContextCompat.getMainExecutor(context), object : ImageCapture.OnImageSavedCallback {
                                        override fun onCaptureStarted() {
                                            PhotoTiming.log("shutter_to_exposure_start", shutter)
                                        }
                                        override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                                            PhotoTiming.log("shutter_to_jpeg_file", shutter)
                                            PhotoTiming.log("camera_request_to_jpeg_file", submitted)
                                            complete(null)
                                        }
                                        override fun onError(exception: ImageCaptureException) = complete(exception)
                                    })
                            } catch (failure: Exception) {
                                complete(failure)
                            }
                        }, { failure ->
                            takingPhoto = false
                            error = failure
                            if (failure == null && capture === camera) {
                                capturedLocally = true
                                captureFeedback++
                                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                PhotoTiming.log("shutter_to_ready", shutter)
                            }
                        })
                    }
                ) {
                    Text(if (takingPhoto) "Capturing…" else "Take photo")
                }
            }
            TextButton(onClick = {
                if (!takingPhoto) onCancel()
            }, enabled = !takingPhoto && (!scanning || !busy)) { Text(if (scanning) "Cancel" else "Done") }
        }
    }
}
