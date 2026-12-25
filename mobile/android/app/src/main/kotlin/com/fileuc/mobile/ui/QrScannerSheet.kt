package com.fileuc.mobile.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.EnumMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@Composable
fun QrScannerPanel(
    instruction: String,
    onQrScanned: (String) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    cancelLabel: String = "Close",
    isLoading: Boolean = false,
    loadingText: String = "Connecting to PC portal..."
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var hasCameraPerm by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPerm = granted
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPerm) {
            permLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = instruction,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(12.dp))

        if (!hasCameraPerm) {
            Button(onClick = { permLauncher.launch(Manifest.permission.CAMERA) }) {
                Text("Grant Camera Access")
            }
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onCancel) { Text(cancelLabel) }
            return
        }

        val handled = remember { AtomicBoolean(false) }
        val isLoadingRef = rememberUpdatedState(isLoading)
        LaunchedEffect(isLoading) {
            if (!isLoading) {
                handled.set(false)
            }
        }
        val disposed = remember { AtomicBoolean(false) }
        val executor = remember { Executors.newSingleThreadExecutor() }
        val qrReader = remember { QRCodeReader() }
        val frameBuffers = remember { CameraFrameBuffers() }
        val decodeHints = remember {
            EnumMap<DecodeHintType, Any>(DecodeHintType::class.java).apply {
                put(DecodeHintType.TRY_HARDER, true)
                put(DecodeHintType.CHARACTER_SET, "UTF-8")
            }
        }
        var boundProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
        var attachedPreviewView by remember { mutableStateOf<PreviewView?>(null) }
        var streamObserver by remember { mutableStateOf<androidx.lifecycle.Observer<PreviewView.StreamState>?>(null) }
        var isStreaming by remember { mutableStateOf(false) }
        val previewAlpha by animateFloatAsState(
            targetValue = if (isStreaming) 1f else 0f,
            animationSpec = tween(durationMillis = 220),
            label = "cameraPreviewAlpha"
        )

        DisposableEffect(Unit) {
            onDispose {
                disposed.set(true)
                streamObserver?.let { obs ->
                    attachedPreviewView?.previewStreamState?.removeObserver(obs)
                }
                attachedPreviewView = null
                streamObserver = null
                runCatching { boundProvider?.unbindAll() }
                runCatching { executor.shutdown() }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(270.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFF111216))
        ) {
            AndroidView(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = previewAlpha },
                factory = { ctx ->
                    val previewView = PreviewView(ctx).apply {
                        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                        scaleType = PreviewView.ScaleType.FILL_CENTER
                    }
                    val obs = androidx.lifecycle.Observer<PreviewView.StreamState> { streamState ->
                        if (!disposed.get()) {
                            isStreaming = (streamState == PreviewView.StreamState.STREAMING)
                        }
                    }
                    attachedPreviewView = previewView
                    streamObserver = obs
                    previewView.previewStreamState.observe(lifecycleOwner, obs)
                    val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                    var frameCount = 0
                    cameraProviderFuture.addListener({
                        if (disposed.get()) return@addListener
                        val cameraProvider = runCatching { cameraProviderFuture.get() }.getOrNull()
                            ?: return@addListener
                        boundProvider = cameraProvider

                        val preview = Preview.Builder().build().apply {
                            setSurfaceProvider(previewView.surfaceProvider)
                        }
                        val analysis = ImageAnalysis.Builder()
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .build()
                        analysis.setAnalyzer(executor) { imageProxy ->
                            try {
                                if (disposed.get() || handled.get() || isLoadingRef.value) return@setAnalyzer
                                val tryInverted = (frameCount++ and 1) == 1
                                val decoded = decodeQrFromImage(imageProxy, qrReader, decodeHints, frameBuffers, tryInverted)
                                if (!decoded.isNullOrBlank() && handled.compareAndSet(false, true)) {
                                    previewView.post {
                                        if (!disposed.get()) {
                                            onQrScanned(decoded)
                                        }
                                    }
                                }
                            } finally {
                                imageProxy.close()
                            }
                        }

                        runCatching {
                            cameraProvider.unbindAll()
                            cameraProvider.bindToLifecycle(
                                lifecycleOwner,
                                CameraSelector.DEFAULT_BACK_CAMERA,
                                preview,
                                analysis
                            )
                        }
                    }, ContextCompat.getMainExecutor(ctx))
                    previewView
                }
            )

            if (!isStreaming && !isLoading) {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(26.dp),
                        strokeWidth = 2.5.dp,
                        color = FileUCViolet
                    )
                    Text(
                        text = "Starting camera...",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.72f)
                    )
                }
            }

            if (isLoading) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.62f)),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.padding(horizontal = 24.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(30.dp),
                            strokeWidth = 3.dp,
                            color = Color.White
                        )
                        Text(
                            text = loadingText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.White
                        )
                    }
                }
            } else {
                Box(
                    modifier = Modifier
                        .size(180.dp)
                        .align(Alignment.Center)
                        .border(2.dp, FileUCViolet, RoundedCornerShape(16.dp))
                )
            }
        }

        Spacer(Modifier.height(10.dp))
        TextButton(onClick = onCancel) {
            Text(cancelLabel)
        }
    }
}

private class CameraFrameBuffers {
    var yData: ByteArray = ByteArray(0)
    var rowBuf: ByteArray = ByteArray(0)

    fun ensureY(size: Int): ByteArray {
        if (yData.size != size) yData = ByteArray(size)
        return yData
    }

    fun ensureRow(size: Int): ByteArray {
        if (rowBuf.size < size) rowBuf = ByteArray(size)
        return rowBuf
    }
}

private fun decodeQrFromImage(
    imageProxy: ImageProxy,
    reader: QRCodeReader,
    hints: Map<DecodeHintType, Any>,
    buffers: CameraFrameBuffers,
    tryInverted: Boolean
): String? {
    val plane = imageProxy.planes.firstOrNull() ?: return null
    val width = imageProxy.width
    val height = imageProxy.height
    if (width <= 0 || height <= 0) return null

    val buffer = plane.buffer
    val rowStride = plane.rowStride
    val pixelStride = plane.pixelStride

    val yData = buffers.ensureY(width * height)
    if (pixelStride == 1 && rowStride == width) {
        buffer.rewind()
        buffer.get(yData, 0, yData.size.coerceAtMost(buffer.remaining()))
    } else {
        val rowBuf = buffers.ensureRow(rowStride)
        buffer.rewind()
        for (y in 0 until height) {
            val remaining = buffer.remaining()
            if (remaining <= 0) break
            val toRead = if (y == height - 1) ((width - 1) * pixelStride + 1).coerceAtMost(remaining) else rowStride.coerceAtMost(remaining)
            buffer.get(rowBuf, 0, toRead)
            val rowOffset = y * width
            if (pixelStride == 1) {
                System.arraycopy(rowBuf, 0, yData, rowOffset, width.coerceAtMost(toRead))
            } else {
                var srcIdx = 0
                for (x in 0 until width) {
                    if (srcIdx >= toRead) break
                    yData[rowOffset + x] = rowBuf[srcIdx]
                    srcIdx += pixelStride
                }
            }
        }
    }

    val baseSource = PlanarYUVLuminanceSource(yData, width, height, 0, 0, width, height, false)
    val source = if (tryInverted) baseSource.invert() else baseSource
    val bitmap = BinaryBitmap(HybridBinarizer(source))
    return try {
        reader.decode(bitmap, hints).text
    } catch (_: Exception) {
        null
    } finally {
        reader.reset()
    }
}
