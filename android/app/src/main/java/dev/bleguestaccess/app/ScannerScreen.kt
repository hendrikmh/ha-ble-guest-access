package dev.bleguestaccess.app

import android.content.Context
import android.util.Size
import android.view.ViewGroup.LayoutParams
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BinaryBitmap
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/** Shows the camera and reports the first QR code it sees. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScannerScreen(onCode: (String) -> Unit, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val currentOnCode by rememberUpdatedState(onCode)
    var problem by remember { mutableStateOf<Int?>(null) }
    val scanner = remember {
        Scanner(context, onCode = { currentOnCode(it) }, onProblem = { problem = it })
    }
    DisposableEffect(owner) {
        scanner.start(owner)
        onDispose { scanner.stop() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.scan_title)) },
                actions = {
                    IconButton(onClick = onClose) {
                        Icon(painterResource(R.drawable.close), stringResource(R.string.cancel))
                    }
                })
        }
    ) { padding ->
        Box(
            Modifier.fillMaxSize().padding(padding).background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            AndroidView(
                factory = {
                    PreviewView(it).apply {
                        layoutParams =
                            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
                        controller = scanner.controller
                    }
                },
                modifier = Modifier.fillMaxSize())
            problem?.let {
                Text(
                    stringResource(it), Modifier.padding(24.dp), color = Color.White,
                    textAlign = TextAlign.Center)
            }
        }
    }
}

private class Scanner(
    private val context: Context,
    private val onCode: (String) -> Unit,
    private val onProblem: (Int?) -> Unit,
) {
    val controller = LifecycleCameraController(context)
    private val mainThread = ContextCompat.getMainExecutor(context)
    private val analysisThread = Executors.newSingleThreadExecutor()
    private var isFinished = false

    fun start(owner: LifecycleOwner) {
        controller.setEnabledUseCases(CameraController.IMAGE_ANALYSIS)
        controller.imageAnalysisResolutionSelector = ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
            .build()
        controller.setImageAnalysisAnalyzer(analysisThread, ::analyze)
        controller.initializationFuture.addListener({ open(owner) }, mainThread)
    }

    fun stop() {
        isFinished = true
        controller.unbind()
        analysisThread.shutdown()
    }

    private fun open(owner: LifecycleOwner) {
        if (isFinished) return
        try {
            controller.initializationFuture.get()
        } catch (_: ExecutionException) {
            return onProblem(R.string.camera_not_opened)
        }
        // Some tablets only have a camera on the front.
        val camera = listOf(
            CameraSelector.DEFAULT_BACK_CAMERA, CameraSelector.DEFAULT_FRONT_CAMERA
        ).firstOrNull(controller::hasCamera) ?: return onProblem(R.string.camera_not_opened)
        controller.cameraSelector = camera
        controller.bindToLifecycle(owner)
        controller.cameraInfo?.cameraState?.observe(owner) { onProblem(it.problem()) }
    }

    @StringRes
    private fun CameraState.problem(): Int? = when (error?.code ?: return null) {
        CameraState.ERROR_CAMERA_IN_USE, CameraState.ERROR_MAX_CAMERAS_IN_USE ->
            R.string.camera_in_use
        CameraState.ERROR_CAMERA_DISABLED, CameraState.ERROR_DO_NOT_DISTURB_MODE_ENABLED ->
            R.string.camera_paused
        CameraState.ERROR_OTHER_RECOVERABLE_ERROR -> null
        else -> R.string.camera_stopped
    }

    private fun analyze(image: ImageProxy) {
        val text = image.use { readQrCode(it.brightness()) } ?: return
        mainThread.execute {
            if (isFinished) return@execute
            isFinished = true
            onCode(text)
        }
    }

    private fun ImageProxy.brightness(): LuminanceSource {
        val plane = planes[0]
        // The last row may be shorter than the others.
        val data = ByteArray(plane.rowStride * height)
        plane.buffer.get(data, 0, minOf(plane.buffer.remaining(), data.size))
        return PlanarYUVLuminanceSource(
            data, plane.rowStride, height, 0, 0, width, height, false)
    }
}

/** Returns the text of the QR code in a picture, or null if there is none. */
fun readQrCode(picture: LuminanceSource): String? = try {
    QRCodeReader().decode(BinaryBitmap(HybridBinarizer(picture))).text
} catch (_: ReaderException) {
    null
}
