@file:OptIn(ExperimentalMaterial3Api::class)

package sh.hnet.secondos.ui.add

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.compose.CameraXViewfinder
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import kotlinx.coroutines.launch
import sh.hnet.secondos.R
import sh.hnet.secondos.SecondOSApplication
import sh.hnet.secondos.link.PairingCode
import sh.hnet.secondos.protocol.pairing.QrPayload
import sh.hnet.secondos.ui.components.launchSnackbar
import java.util.concurrent.Executors

/**
 * The scanner (SPEC §4.2): the back camera full screen in the dark scheme, the frame, one line, "Type the code".
 * Only QR codes; a SecondOS code starts adding the watch, anything else gets a snackbar once and is never opened.
 */
@Composable
fun ScannerScreen(onBack: () -> Unit, onTypeCode: () -> Unit, onScanned: () -> Unit, snackbars: SnackbarHostState) {
    val context = LocalContext.current
    val app = context.applicationContext as SecondOSApplication
    var granted by remember { mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    var refused by remember { mutableStateOf(false) }
    var broken by remember { mutableStateOf(false) }
    val scanning = granted && !broken
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        granted = ok
        refused = !ok
    }
    LaunchedEffect(Unit) { if (!granted) ask.launch(Manifest.permission.CAMERA) }
    val scope = rememberCoroutineScope()
    val notOurs = stringResource(R.string.error_not_secondos_code)
    val haptics = LocalHapticFeedback.current
    var found by remember { mutableStateOf(false) }
    val closing = remember { Animatable(0f) }
    val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    // Back on the scanner after a failure ("Scan again"): it reads codes again
    LifecycleResumeEffect(Unit) {
        found = false
        scope.launch { closing.snapTo(0f) }
        onPauseOrDispose { }
    }

    // The camera draws in the dark scheme of the user's theme, as cameras do (SPEC §2)
    MaterialTheme(colorScheme = dynamicDarkColorScheme(context)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Box(Modifier.fillMaxSize()) {
                if (scanning) {
                    CameraPreview(enabled = !found, onBroken = { broken = true }, onText = { text ->
                        val payload = QrPayload.decode(text)
                        if (payload == null) {
                            scope.launchSnackbar(snackbars, notOurs)
                        } else if (!found) {
                            found = true
                            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                            scope.launch {
                                closing.animateTo(1f, spatial)
                                app.pairing.start(PairingCode.Qr(payload))
                                onScanned()
                            }
                        }
                    })
                }
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val top = maxHeight * 0.45f - FRAME_SIZE / 2
                    if (scanning) {
                        ScannerFrame(closing.value, Modifier.align(Alignment.TopCenter).offset(y = top).size(FRAME_SIZE))
                    } else if (refused || broken) {
                        NoCamera(refused = !granted, Modifier.align(Alignment.TopCenter).offset(y = top).width(FRAME_SIZE))
                    }
                    if (scanning) {
                        Box(
                            Modifier
                                .align(Alignment.TopCenter)
                                .offset(y = top + FRAME_SIZE + 16.dp)
                                .height(36.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                .padding(horizontal = 16.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(stringResource(R.string.label_scanner_hint), style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
                TopAppBar(
                    title = { Text(stringResource(R.string.title_add_watch)) },
                    navigationIcon = {
                        FilledTonalIconButton(onClick = onBack, modifier = Modifier.padding(start = 4.dp)) {
                            Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.content_description_back))
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                )
                FilledTonalButton(
                    onClick = onTypeCode,
                    modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(16.dp).fillMaxWidth().height(56.dp),
                ) {
                    Icon(painterResource(R.drawable.ic_dialpad), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(stringResource(R.string.button_type_code))
                }
            }
        }
    }
}

/** No camera – [refused], or one that doesn't start: the preview's place says so, and offers the app's system page where that helps; typing the code stays. */
@Composable
private fun NoCamera(refused: Boolean, modifier: Modifier) {
    val context = LocalContext.current
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(88.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_no_photography), contentDescription = null, modifier = Modifier.size(44.dp))
        }
        Text(stringResource(R.string.label_no_camera_access), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))
        if (refused) FilledTonalButton(
            onClick = { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())) },
            modifier = Modifier.padding(top = 16.dp),
        ) {
            Text(stringResource(R.string.button_open_settings))
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Icon(painterResource(R.drawable.ic_open_in_new), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
        }
    }
}

/**
 * `ScannerFrame`, the one custom component (SPEC §2.3): four rounded corners in the dark scheme's primary; found,
 * they grow into the whole rounded square ([closed] from 0 to 1). No dimming outside the frame.
 */
@Composable
private fun ScannerFrame(closed: Float, modifier: Modifier) {
    val color = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        val stroke = (6 - 2 * closed).dp.toPx()
        val radius = 24.dp.toPx()
        val inset = stroke / 2
        val side = size.width - stroke
        val arm = 40.dp.toPx() + (side / 2 - 40.dp.toPx()) * closed
        val style = Stroke(width = stroke, cap = StrokeCap.Round)
        if (closed >= 1f) {
            drawRoundRect(color, Offset(inset, inset), Size(side, side), CornerRadius(radius), style = style)
            return@Canvas
        }
        // Each corner: its arc and two arms along the sides
        val corners = listOf(Offset(inset, inset) to 180f, Offset(inset + side - 2 * radius, inset) to 270f, Offset(inset + side - 2 * radius, inset + side - 2 * radius) to 0f, Offset(inset, inset + side - 2 * radius) to 90f)
        for ((topLeft, start) in corners) drawArc(color, start, 90f, false, topLeft, Size(2 * radius, 2 * radius), style = style)
        val far = inset + side
        val reach = arm - radius
        fun line(a: Offset, b: Offset) = drawLine(color, a, b, stroke, StrokeCap.Round)
        line(Offset(inset + radius, inset), Offset(inset + radius + reach, inset))
        line(Offset(inset, inset + radius), Offset(inset, inset + radius + reach))
        line(Offset(far - radius, inset), Offset(far - radius - reach, inset))
        line(Offset(far, inset + radius), Offset(far, inset + radius + reach))
        line(Offset(far - radius, far), Offset(far - radius - reach, far))
        line(Offset(far, far - radius), Offset(far, far - radius - reach))
        line(Offset(inset + radius, far), Offset(inset + radius + reach, far))
        line(Offset(inset, far - radius), Offset(inset, far - radius - reach))
    }
}

/** The back camera's preview and a QR decoder on its frames (ZXing, on the phone; no Google ML Kit). [onBroken]: the camera didn't start. */
@Composable
private fun CameraPreview(enabled: Boolean, onBroken: () -> Unit, onText: (String) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var request by remember { mutableStateOf<SurfaceRequest?>(null) }
    val current by androidx.compose.runtime.rememberUpdatedState(onText)
    val active by androidx.compose.runtime.rememberUpdatedState(enabled)
    val broke by androidx.compose.runtime.rememberUpdatedState(onBroken)
    DisposableEffect(owner) {
        val executor = Executors.newSingleThreadExecutor()
        val reader = MultiFormatReader().apply { setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE))) }
        var lastText: String? = null
        val main = ContextCompat.getMainExecutor(context)
        val preview = Preview.Builder().build().apply { setSurfaceProvider { request = it } }
        val analysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
        analysis.setAnalyzer(executor) { image ->
            val text = image.use { decode(reader, it) }
            // Each distinct code reported once: a foreign code doesn't repeat its snackbar while it stays in view
            if (text != null && text != lastText && active) {
                lastText = text
                main.execute { current(text) }
            }
        }
        var provider: ProcessCameraProvider? = null
        val future = ProcessCameraProvider.getInstance(context)
        var left = false
        future.addListener({
            if (left) return@addListener
            try {
                provider = future.get().also { it.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis) }
            } catch (e: Exception) {
                // CameraX says it with several: no such camera, one that another app won't let go of, a camera service that died
                Log.w("Scanner", "The camera didn't start: ${e.javaClass.simpleName}")
                broke()
            }
        }, main)
        onDispose {
            left = true
            provider?.unbind(preview, analysis)
            analysis.clearAnalyzer()
            executor.shutdown()
        }
    }
    request?.let { CameraXViewfinder(surfaceRequest = it, modifier = Modifier.fillMaxSize()) }
}

/**
 * A QR code in the frame's area: the middle square of the picture (the frame's share of the screen), so a code
 * elsewhere in view isn't taken (SPEC §2.3).
 */
private fun decode(reader: MultiFormatReader, image: ImageProxy): String? {
    val plane = image.planes[0]
    val buffer = plane.buffer
    val data = ByteArray(buffer.remaining()).also { buffer.get(it) }
    val side = (minOf(image.width, image.height) * 0.8f).toInt()
    val left = (image.width - side) / 2
    val top = (image.height - side) / 2
    return try {
        val source = PlanarYUVLuminanceSource(data, plane.rowStride, image.height, left, top, side, side, false)
        reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
    } catch (_: NotFoundException) {
        null
    } catch (_: com.google.zxing.ReaderException) {
        null
    } finally {
        reader.reset()
    }
}

private val FRAME_SIZE = 256.dp
