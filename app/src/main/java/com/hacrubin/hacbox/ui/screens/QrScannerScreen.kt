package com.hacrubin.hacbox.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size as ComposeSize
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacHaptics
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.prismPressable
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Full-screen QR code scanner powered by CameraX + offline ZXing, with a bottom bar
 * action to pick & decode QR codes from local device images (zero storage permission required).
 *
 * Defers CameraX HAL binding until the NavHost enter transition settles (~240ms) and fades the
 * live preview in on `StreamState.STREAMING`, eliminating main-thread stall on flagship OIS /
 * variable-aperture camera modules during navigation.
 */
@Composable
fun QrScannerScreen(
    onBack: () -> Unit,
    onQrDecoded: (String) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val view = LocalView.current
    val strings = LocalStrings.current
    val scope = rememberCoroutineScope()
    val latestOnDecoded by rememberUpdatedState(onQrDecoded)
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val decodedOnce = remember { AtomicBoolean(false) }

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    var permissionRequestedOnce by remember { mutableStateOf(false) }
    var cameraReadyToBind by remember { mutableStateOf(false) }
    var isPreviewStreaming by remember { mutableStateOf(false) }
    var boundCamera by remember { mutableStateOf<Camera?>(null) }
    var hasFlashUnit by remember { mutableStateOf(false) }
    var torchEnabled by remember { mutableStateOf(false) }
    var isDecodingImage by remember { mutableStateOf(false) }
    var statusNotice by remember { mutableStateOf<String?>(null) }
    val decodingGalleryFlag = remember { AtomicBoolean(false) }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        permissionRequestedOnce = true
        hasCameraPermission = granted
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri: Uri? ->
        if (uri == null || decodedOnce.get()) return@rememberLauncherForActivityResult
        decodingGalleryFlag.set(true)
        isDecodingImage = true
        statusNotice = null
        scope.launch {
            val result = withContext(Dispatchers.Default) {
                QrCodeDecoder.decodeUri(context, uri)
            }
            isDecodingImage = false
            decodingGalleryFlag.set(false)
            if (!result.isNullOrBlank()) {
                if (decodedOnce.compareAndSet(false, true)) {
                    HacHaptics.actionConfirm(view)
                    latestOnDecoded(result)
                }
            } else {
                statusNotice = strings.qrNoCodeFound
            }
        }
    }

    // Let the NavHost slide-in animation finish cleanly before touching Camera2 HAL or permission dialog
    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            delay(180L)
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    LaunchedEffect(hasCameraPermission) {
        if (hasCameraPermission) {
            delay(240L)
            cameraReadyToBind = true
        } else {
            cameraReadyToBind = false
            isPreviewStreaming = false
        }
    }

    // Auto-clear transient gallery error pill
    LaunchedEffect(statusNotice) {
        if (statusNotice != null) {
            delay(3000L)
            statusNotice = null
        }
    }

    // Ensure light status/nav bar icons while over the dark camera viewport
    DisposableEffect(view) {
        val window = (view.context as? Activity)?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        val prevLightStatus = controller?.isAppearanceLightStatusBars
        val prevLightNav = controller?.isAppearanceLightNavigationBars
        controller?.isAppearanceLightStatusBars = false
        controller?.isAppearanceLightNavigationBars = false
        onDispose {
            if (prevLightStatus != null) controller.isAppearanceLightStatusBars = prevLightStatus
            if (prevLightNav != null) controller.isAppearanceLightNavigationBars = prevLightNav
        }
    }

    val previewView = remember(context) {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }

    // Observe PreviewView first-frame streaming state so camera preview fades in smoothly
    DisposableEffect(previewView, lifecycleOwner) {
        val observer = Observer<PreviewView.StreamState> { state ->
            isPreviewStreaming = (state == PreviewView.StreamState.STREAMING)
        }
        previewView.previewStreamState.observe(lifecycleOwner, observer)
        onDispose {
            previewView.previewStreamState.removeObserver(observer)
        }
    }

    val previewAlpha by animateFloatAsState(
        targetValue = if (isPreviewStreaming) 1f else 0f,
        animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing),
        label = "qr_preview_fade",
    )

    // Lifecycle-safe deferred CameraX binding
    DisposableEffect(hasCameraPermission, cameraReadyToBind, lifecycleOwner) {
        if (!hasCameraPermission || !cameraReadyToBind) {
            boundCamera = null
            hasFlashUnit = false
            torchEnabled = false
            return@DisposableEffect onDispose {}
        }

        val executor = Executors.newSingleThreadExecutor()
        val disposed = AtomicBoolean(false)
        var providerRef: ProcessCameraProvider? = null
        val providerFuture = ProcessCameraProvider.getInstance(context)

        providerFuture.addListener(
            {
                if (disposed.get()) return@addListener
                runCatching {
                    val provider = providerFuture.get()
                    providerRef = provider

                    val preview = Preview.Builder().build().also {
                        it.surfaceProvider = previewView.surfaceProvider
                    }

                    val resolutionSelector = ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                Size(1280, 720),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                            ),
                        )
                        .build()

                    val analysis = ImageAnalysis.Builder()
                        .setResolutionSelector(resolutionSelector)
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()

                    analysis.setAnalyzer(executor) { imageProxy ->
                        try {
                            if (disposed.get() || decodedOnce.get() || decodingGalleryFlag.get()) {
                                return@setAnalyzer
                            }
                            val plane = imageProxy.planes.firstOrNull() ?: return@setAnalyzer
                            val yBytes = QrCodeDecoder.extractLuminancePlane(
                                buffer = plane.buffer,
                                width = imageProxy.width,
                                height = imageProxy.height,
                                rowStride = plane.rowStride,
                                pixelStride = plane.pixelStride,
                            )
                            val decoded = QrCodeDecoder.decodeYuvLuminance(
                                yBytes = yBytes,
                                width = imageProxy.width,
                                height = imageProxy.height,
                            )
                            if (!decoded.isNullOrBlank() && decodedOnce.compareAndSet(false, true)) {
                                mainHandler.post {
                                    HacHaptics.actionConfirm(view)
                                    latestOnDecoded(decoded)
                                }
                            }
                        } finally {
                            imageProxy.close()
                        }
                    }

                    provider.unbindAll()
                    val camera = provider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        analysis,
                    )
                    boundCamera = camera
                    hasFlashUnit = camera.cameraInfo.hasFlashUnit()
                    torchEnabled = false
                }
            },
            ContextCompat.getMainExecutor(context),
        )

        onDispose {
            disposed.set(true)
            runCatching { boundCamera?.cameraControl?.enableTorch(false) }
            runCatching { providerRef?.unbindAll() }
            boundCamera = null
            hasFlashUnit = false
            torchEnabled = false
            executor.shutdown()
        }
    }

    val accentColor = MaterialTheme.colorScheme.primary

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0D14)),
    ) {
        if (hasCameraPermission) {
            AndroidView(
                factory = { previewView },
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = previewAlpha },
            )
            QrViewfinderOverlay(
                accentColor = accentColor,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            val activity = context as? Activity
            val permanentlyDenied = permissionRequestedOnce &&
                activity != null &&
                !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.CAMERA)

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xFF0B0F17))
                    .padding(horizontal = 28.dp),
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    shape = RoundedCornerShape(26.dp),
                    color = Color(0xFF151C28),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(26.dp)),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = accentColor.copy(alpha = 0.16f),
                            modifier = Modifier.size(52.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                HacIcon(
                                    glyph = HacGlyph.QrCode,
                                    size = 24.dp,
                                    tint = accentColor,
                                )
                            }
                        }
                        Spacer(Modifier.height(16.dp))
                        Text(
                            text = strings.qrCameraPermissionTitle,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = strings.qrCameraPermissionBody,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.72f),
                            textAlign = TextAlign.Center,
                            lineHeight = 19.sp,
                        )
                        Spacer(Modifier.height(20.dp))
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = accentColor,
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .prismPressable(scaleDown = 0.95f) {
                                    if (permanentlyDenied) {
                                        val intent = Intent(
                                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                            Uri.fromParts("package", context.packageName, null),
                                        )
                                        context.startActivity(intent)
                                    } else {
                                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                                    }
                                },
                        ) {
                            Text(
                                text = if (permanentlyDenied) strings.qrOpenSettings else strings.qrGrantCameraPermission,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 11.dp),
                            )
                        }
                    }
                }
            }
        }

        // Top Bar: Back + Title + Flashlight
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Surface(
                shape = CircleShape,
                color = Color.Black.copy(alpha = 0.45f),
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .border(1.dp, Color.White.copy(alpha = 0.14f), CircleShape)
                    .prismPressable(scaleDown = 0.90f) {
                        HacHaptics.tabTick(view)
                        onBack()
                    },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    HacIcon(
                        glyph = HacGlyph.Back,
                        size = 20.dp,
                        tint = Color.White,
                    )
                }
            }

            Text(
                text = strings.qrScannerTitle,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = Color.White,
            )

            if (hasCameraPermission && hasFlashUnit) {
                Surface(
                    shape = CircleShape,
                    color = if (torchEnabled) accentColor.copy(alpha = 0.88f) else Color.Black.copy(alpha = 0.45f),
                    modifier = Modifier
                        .size(42.dp)
                        .clip(CircleShape)
                        .border(
                            1.dp,
                            if (torchEnabled) accentColor else Color.White.copy(alpha = 0.14f),
                            CircleShape,
                        )
                        .prismPressable(scaleDown = 0.90f) {
                            HacHaptics.tabTick(view)
                            val next = !torchEnabled
                            torchEnabled = next
                            boundCamera?.cameraControl?.enableTorch(next)
                        },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        HacIcon(
                            glyph = HacGlyph.Flash,
                            size = 20.dp,
                            tint = Color.White,
                            filled = torchEnabled,
                        )
                    }
                }
            } else {
                Spacer(Modifier.size(42.dp))
            }
        }

        // Bottom Controls: Hint + Status Pill + Local Gallery Image Picker Button
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AnimatedVisibility(
                visible = statusNotice != null || isDecodingImage,
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (isDecodingImage) {
                        Color.Black.copy(alpha = 0.72f)
                    } else {
                        Color(0xFFE11D48).copy(alpha = 0.88f)
                    },
                    modifier = Modifier.padding(bottom = 14.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (isDecodingImage) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(15.dp),
                                strokeWidth = 2.dp,
                                color = Color.White,
                            )
                        }
                        Text(
                            text = if (isDecodingImage) strings.qrDecodingImage else statusNotice.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = Color.White,
                        )
                    }
                }
            }

            if (hasCameraPermission) {
                Text(
                    text = strings.qrScannerHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.78f),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(bottom = 20.dp),
                )
            }

            // Local device image QR picker (works with or without camera permission)
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = Color.White.copy(alpha = 0.16f),
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .border(1.dp, Color.White.copy(alpha = 0.24f), RoundedCornerShape(999.dp))
                    .prismPressable(
                        scaleDown = 0.94f,
                        enabled = !isDecodingImage,
                    ) {
                        HacHaptics.tabTick(view)
                        photoPickerLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                        )
                    },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 22.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HacIcon(
                        glyph = HacGlyph.Gallery,
                        size = 19.dp,
                        tint = Color.White,
                    )
                    Spacer(Modifier.width(9.dp))
                    Text(
                        text = strings.pickQrFromGallery,
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = Color.White,
                    )
                }
            }
        }
    }
}

/**
 * Sleek continuous rounded-rect Prism viewfinder with a luminous full-perimeter accent stroke,
 * soft outer halo, and a smooth clipped scanning light curtain (no disconnected corner dashes).
 */
@Composable
private fun QrViewfinderOverlay(
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    val infiniteTransition = rememberInfiniteTransition(label = "qr_scan_beam")
    val beamProgress by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2300, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "beam_y",
    )

    Canvas(
        modifier = modifier.graphicsLayer {
            compositingStrategy = CompositingStrategy.Offscreen
        },
    ) {
        val frameSize = minOf(size.width * 0.68f, 272.dp.toPx())
        val left = (size.width - frameSize) / 2f
        val top = (size.height - frameSize) * 0.42f
        val cornerRadius = 24.dp.toPx()
        val cr = CornerRadius(cornerRadius, cornerRadius)

        // Dimmed backdrop
        drawRect(color = Color.Black.copy(alpha = 0.56f))

        // Clear rounded viewfinder cutout
        drawRoundRect(
            color = Color.Transparent,
            topLeft = Offset(left, top),
            size = ComposeSize(frameSize, frameSize),
            cornerRadius = cr,
            blendMode = BlendMode.Clear,
        )

        // Soft clipped scanning curtain + luminous edge inside cutout
        val clipRoundPath = Path().apply {
            addRoundRect(
                RoundRect(
                    rect = Rect(left, top, left + frameSize, top + frameSize),
                    cornerRadius = cr,
                ),
            )
        }
        val beamAlpha = when {
            beamProgress < 0.12f -> beamProgress / 0.12f
            beamProgress > 0.86f -> (1f - beamProgress) / 0.14f
            else -> 1f
        }.coerceIn(0f, 1f)
        val beamY = top + frameSize * beamProgress
        val trailH = 44.dp.toPx()

        clipPath(clipRoundPath) {
            drawRect(
                brush = Brush.verticalGradient(
                    colors = listOf(
                        Color.Transparent,
                        accentColor.copy(alpha = 0.22f * beamAlpha),
                    ),
                    startY = beamY - trailH,
                    endY = beamY,
                ),
                topLeft = Offset(left, beamY - trailH),
                size = ComposeSize(frameSize, trailH),
            )
            drawRect(
                brush = Brush.horizontalGradient(
                    colors = listOf(
                        Color.Transparent,
                        accentColor.copy(alpha = 0.85f * beamAlpha),
                        Color.White.copy(alpha = 0.90f * beamAlpha),
                        accentColor.copy(alpha = 0.85f * beamAlpha),
                        Color.Transparent,
                    ),
                    startX = left + 10.dp.toPx(),
                    endX = left + frameSize - 10.dp.toPx(),
                ),
                topLeft = Offset(left + 10.dp.toPx(), beamY - 1.dp.toPx()),
                size = ComposeSize(frameSize - 20.dp.toPx(), 2.dp.toPx()),
            )
        }

        // Soft outer luminous halo tracing the entire rounded border
        drawRoundRect(
            color = accentColor.copy(alpha = 0.22f),
            topLeft = Offset(left, top),
            size = ComposeSize(frameSize, frameSize),
            cornerRadius = cr,
            style = Stroke(width = 6.dp.toPx()),
        )

        // Crisp continuous full-perimeter rounded-rect Prism blue stroke
        drawRoundRect(
            brush = Brush.linearGradient(
                colors = listOf(
                    accentColor.copy(alpha = 0.92f),
                    Color.White.copy(alpha = 0.82f),
                    accentColor.copy(alpha = 0.95f),
                    accentColor.copy(alpha = 0.78f),
                ),
                start = Offset(left, top),
                end = Offset(left + frameSize, top + frameSize),
            ),
            topLeft = Offset(left, top),
            size = ComposeSize(frameSize, frameSize),
            cornerRadius = cr,
            style = Stroke(width = 2.4.dp.toPx()),
        )
    }
}
