package fr.neezer.mobile.feature.remote

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Size
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.compose.CameraXViewfinder
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BinaryBitmap
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.Sillon
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation

/** Where the scan is: what is on screen follows from it alone. */
internal enum class ScanPhase { Asking, Looking, Refused, Blocked, Broken }

/**
 * The camera, looking for one QR code (`components/QrScan.svelte`, ported):
 * [read] says whether what it reads is the one awaited, the first that is closes
 * the scan, any other is named by [wrong] and passed.
 *
 * CameraX and ZXing, not Google's code scanner: that one needs Play services and
 * downloads its module, and this app installs without a store.
 */
@Composable
internal fun QrScanner(title: String, wrong: String, read: (String) -> Boolean, onClose: () -> Unit) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val owner = LocalLifecycleOwner.current
    var phase by remember { mutableStateOf(if (context.mayFilm()) ScanPhase.Looking else ScanPhase.Asking) }
    var other by remember { mutableStateOf(false) }
    var surface by remember { mutableStateOf<SurfaceRequest?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    val reading by rememberUpdatedState(read)
    val closing by rememberUpdatedState(onClose)

    val asked = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { yes ->
        phase = when {
            yes -> ScanPhase.Looking
            // Android asks twice; after that only its settings can say yes.
            activity?.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) == true -> ScanPhase.Refused
            else -> ScanPhase.Blocked
        }
    }
    LaunchedEffect(Unit) { if (phase == ScanPhase.Asking) asked.launch(Manifest.permission.CAMERA) }
    // Back from Android's settings with the permission given.
    LifecycleResumeEffect(Unit) {
        if (phase == ScanPhase.Blocked && context.mayFilm()) phase = ScanPhase.Looking
        onPauseOrDispose { }
    }

    if (phase == ScanPhase.Looking) {
        LaunchedEffect(owner, attempt) {
            var done = false
            try {
                film(context, owner, onSurface = { surface = it }) { said ->
                    if (!done) {
                        done = reading(said)
                        if (done) closing() else other = true
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                phase = ScanPhase.Broken
            }
        }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        ScanView(
            title = title,
            phase = phase,
            note = if (other) wrong else "",
            onClose = onClose,
            onAct = {
                when (phase) {
                    ScanPhase.Refused -> asked.launch(Manifest.permission.CAMERA)
                    ScanPhase.Blocked -> context.openAppSettings()
                    else -> {
                        attempt += 1
                        phase = ScanPhase.Looking
                    }
                }
            },
        ) {
            surface?.let { CameraXViewfinder(surfaceRequest = it, modifier = Modifier.fillMaxSize()) }
        }
    }
}

/** What the scanner shows, without the camera: what a golden draws. */
@Composable
internal fun ScanView(
    title: String,
    phase: ScanPhase,
    note: String,
    onClose: () -> Unit,
    onAct: () -> Unit,
    picture: @Composable () -> Unit,
) {
    Box(Modifier.fillMaxSize().background(GROUND)) {
        // The frame's place, for the veil around it: white words on a white wall
        // were not there at all (seen on CI's emulator).
        var hole by remember { mutableStateOf(Rect.Zero) }
        if (phase == ScanPhase.Looking) {
            picture()
            Canvas(Modifier.fillMaxSize()) {
                clipRect(hole.left, hole.top, hole.right, hole.bottom, ClipOp.Difference) { drawRect(VEIL) }
            }
        }
        Column(
            Modifier.fillMaxSize().safeDrawingPadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                Modifier.fillMaxWidth().padding(start = NzSpacing.l, end = NzSpacing.xs, top = NzSpacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    title,
                    style = Sillon.type.title,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                NzIconButton(glyph = NzGlyph.Close, contentDescription = "Fermer", onClick = onClose, tint = Color.White)
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                NzSwap(targetState = phase, label = "scan-phase") { at ->
                    val (why, act) = when (at) {
                        ScanPhase.Refused -> "L'accès à la caméra est refusé." to "Autoriser"
                        ScanPhase.Blocked -> "L'accès à la caméra est refusé." to "Ouvrir les réglages"
                        ScanPhase.Broken -> "La caméra ne répond pas." to "Réessayer"
                        else -> null to null
                    }
                    if (why == null || act == null) {
                        Aim(Modifier.size(240.dp).onGloballyPositioned { hole = it.boundsInRoot() })
                    } else {
                        Column(
                            Modifier.widthIn(max = 320.dp).padding(NzSpacing.l),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(NzSpacing.l),
                        ) {
                            Text(why, style = Sillon.type.body, color = Color.White, textAlign = TextAlign.Center)
                            NzButton(text = act, kind = NzButtonKind.Primary, onClick = onAct)
                        }
                    }
                }
            }
            // Its place is kept: the frame does not move when it says something.
            Box(Modifier.padding(NzSpacing.l), contentAlignment = Alignment.Center) {
                NzSwap(targetState = if (phase == ScanPhase.Looking) note else "", label = "scan-note") { said ->
                    Text(
                        "$said",
                        style = Sillon.type.bodySmall,
                        color = Color.White,
                        modifier = Modifier
                            .background(if ("$said".isEmpty()) Color.Transparent else GROUND.copy(alpha = 0.78f), RoundedCornerShape(50))
                            .padding(horizontal = NzSpacing.m, vertical = NzSpacing.s)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        }
    }
}

private val GROUND = Color(0xFF0C0C0B)
private val VEIL = GROUND.copy(alpha = 0.6f)

/** Four corners, where the code goes. */
@Composable
private fun Aim(modifier: Modifier) {
    Canvas(modifier) {
        val arm = 34.dp.toPx()
        val width = 4.dp.toPx()
        for (x in listOf(0f, size.width)) {
            for (y in listOf(0f, size.height)) {
                val corner = Offset(x, y)
                val inX = if (x == 0f) arm else -arm
                val inY = if (y == 0f) arm else -arm
                drawLine(Color.White, corner, corner + Offset(inX, 0f), width, StrokeCap.Round)
                drawLine(Color.White, corner, corner + Offset(0f, inY), width, StrokeCap.Round)
            }
        }
    }
}

private fun Context.mayFilm(): Boolean =
    ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

private fun Context.openAppSettings() {
    startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
}

/** Films until cancelled; every QR code read is [seen] on the main thread. */
private suspend fun film(
    context: Context,
    owner: LifecycleOwner,
    onSurface: (SurfaceRequest?) -> Unit,
    seen: (String) -> Unit,
) {
    val provider = ProcessCameraProvider.awaitInstance(context)
    val preview = Preview.Builder().build().apply { setSurfaceProvider { onSurface(it) } }
    val analysis = ImageAnalysis.Builder()
        .setResolutionSelector(
            ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
                )
                .build(),
        )
        .build()
    val worker = Executors.newSingleThreadExecutor()
    val main = ContextCompat.getMainExecutor(context)
    analysis.setAnalyzer(worker) { image ->
        val said = image.use { it.luminance()?.let(::readQr) }
        if (said != null) main.execute { seen(said) }
    }
    try {
        val back = CameraSelector.DEFAULT_BACK_CAMERA
        provider.bindToLifecycle(
            owner,
            if (provider.hasCamera(back)) back else CameraSelector.DEFAULT_FRONT_CAMERA,
            preview,
            analysis,
        )
        awaitCancellation()
    } finally {
        analysis.clearAnalyzer()
        provider.unbind(preview, analysis)
        onSurface(null)
        worker.shutdown()
    }
}

/** The grey plane of a frame: a QR code needs no colour. */
private fun ImageProxy.luminance(): LuminanceSource? {
    val plane = planes.firstOrNull() ?: return null
    // The last row may stop at the picture's own width.
    val grey = ByteArray(plane.rowStride * height)
    plane.buffer.rewind()
    plane.buffer.get(grey, 0, minOf(grey.size, plane.buffer.remaining()))
    return PlanarYUVLuminanceSource(grey, plane.rowStride, height, 0, 0, width, height, false)
}

/** What the QR code in [picture] says, whichever way up, or null. */
internal fun readQr(picture: LuminanceSource): String? = try {
    QRCodeReader().decode(BinaryBitmap(HybridBinarizer(picture))).text
} catch (_: ReaderException) {
    null
}
