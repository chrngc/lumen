package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.OrientationEventListener
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.CenterFocusStrong
import androidx.compose.material.icons.outlined.Colorize
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.example.R
import com.example.camera.AwbManualOverride
import com.example.camera.BackgroundProcessingState
import com.example.camera.CameraLensOption
import com.example.camera.CaptureStatus
import com.example.data.WhiteCalibrationProfile
import com.example.ui.LumenRawViewModel
import com.example.ui.components.GlassPill
import com.example.ui.components.GlassSurfaceCard
import com.example.ui.components.LiveHistogramPanel
import com.example.ui.theme.CalibratedEmerald
import com.example.ui.theme.GlassBorder
import com.example.ui.theme.GlassBorderSubtle
import com.example.ui.theme.InkPrimary
import com.example.ui.theme.InkSecondary
import com.example.ui.theme.LavenderDeep
import com.example.ui.theme.LavenderPrimary
import com.example.ui.theme.ObsidianBlack
import com.example.ui.theme.ObsidianGlass
import kotlinx.coroutines.delay
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun CameraViewfinderScreen(
    viewModel: LumenRawViewModel,
    onOpenGallery: () -> Unit,
    onOpenPhotoEditor: (String) -> Unit
) {
    val context = LocalContext.current
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = { granted -> hasCameraPermission = granted }
    )

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    val telemetry by viewModel.telemetry.collectAsStateWithLifecycle()
    val histogram by viewModel.histogram.collectAsStateWithLifecycle()
    val powerSaving by viewModel.powerSavingEnabled.collectAsStateWithLifecycle()
    val smartCacheHit by viewModel.smartCacheHit.collectAsStateWithLifecycle()
    val cachedCount by viewModel.cachedCurveCount.collectAsStateWithLifecycle()
    val awbOverride by viewModel.awbOverride.collectAsStateWithLifecycle()
    val captureStatus by viewModel.captureStatus.collectAsStateWithLifecycle()
    val backgroundState by viewModel.backgroundState.collectAsStateWithLifecycle()
    val deviceOrientationDeg by viewModel.deviceOrientationDeg.collectAsStateWithLifecycle()
    val whiteCalibration by viewModel.whiteCalibration.collectAsStateWithLifecycle()
    val isCalibratingWhite by viewModel.isCalibratingWhite.collectAsStateWithLifecycle()
    val calibrationMessage by viewModel.calibrationMessage.collectAsStateWithLifecycle()
    val latestPhoto by viewModel.latestPhoto.collectAsStateWithLifecycle()
    val autoSaveUltraHdr by viewModel.autoSaveUltraHdr.collectAsStateWithLifecycle()

    var showAwbPopover by remember { mutableStateOf(false) }
    var showWhiteCalibrationOverlay by remember { mutableStateOf(false) }
    var showEvBiasBar by remember { mutableStateOf(false) }
    var showFocusBar by remember { mutableStateOf(false) }
    var tapFocusPoint by remember { mutableStateOf<Offset?>(null) }

    DisposableEffect(context) {
        var lastSnapped = 0
        val listener = object : OrientationEventListener(context) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val snapped = snapOrientationWithHysteresis(orientation, lastSnapped)
                if (snapped != lastSnapped) {
                    lastSnapped = snapped
                    viewModel.updateDeviceOrientation(snapped)
                }
            }
        }
        if (listener.canDetectOrientation()) {
            listener.enable()
        }
        onDispose {
            listener.disable()
        }
    }

    LaunchedEffect(tapFocusPoint) {
        if (tapFocusPoint != null) {
            delay(1100)
            tapFocusPoint = null
        }
    }

    LaunchedEffect(captureStatus) {
        if (captureStatus is CaptureStatus.Completed || captureStatus is CaptureStatus.Error) {
            delay(2200)
            viewModel.clearCaptureStatus()
        }
    }

    LaunchedEffect(backgroundState.lastCompletedPhotoId) {
        if (backgroundState.lastCompletedPhotoId != null) {
            delay(2800)
            viewModel.clearBackgroundCompletedNotice()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBlack)
    ) {
        if (!hasCameraPermission) {
            CameraPermissionGate(
                onRequestPermission = { permissionLauncher.launch(Manifest.permission.CAMERA) }
            )
        } else {

        // 1. Full-bleed live Camera2 TextureView Preview
        Camera2TexturePreview(
            viewModel = viewModel,
            previewAspectWidth = telemetry.sensorProfile?.previewSize?.width ?: 4,
            previewAspectHeight = telemetry.sensorProfile?.previewSize?.height ?: 3,
            sensorOrientation = telemetry.sensorProfile?.sensorOrientation ?: 90,
            onTapFocus = { offset, w, h ->
                tapFocusPoint = offset
                viewModel.tapToFocus(
                    (offset.x / w.coerceAtLeast(1f)).coerceIn(0f, 1f),
                    (offset.y / h.coerceAtLeast(1f)).coerceIn(0f, 1f)
                )
            }
        )

        // Tap-to-focus reticle
        tapFocusPoint?.let { pt ->
            Box(
                modifier = Modifier
                    .offset { IntOffset((pt.x - 36f).roundToInt(), (pt.y - 36f).roundToInt()) }
                    .size(72.dp)
                    .border(1.5.dp, LavenderPrimary, CircleShape)
            )
        }

        // Pure White Target Calibration Alignment Box
        AnimatedVisibility(
            visible = showWhiteCalibrationOverlay,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.Center)
        ) {
            WhiteTargetAlignmentReticle()
        }

        // Subtle vignette gradients so glass overlays stay crisp against bright scenes
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(140.dp)
                .align(Alignment.TopCenter)
                .background(
                    Brush.verticalGradient(
                        listOf(ObsidianBlack.copy(alpha = 0.70f), Color.Transparent)
                    )
                )
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(210.dp)
                .align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Transparent, ObsidianBlack.copy(alpha = 0.86f))
                    )
                )
        )

        // 2. Top Minimalist Glassmorphic Overlay Bar
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Resolution / RAW Status Badge
                val profile = telemetry.sensorProfile
                val mpLabel = if (profile != null) {
                    String.format(Locale.US, "%.1fMP", profile.megapixels)
                } else {
                    "SENSOR"
                }
                val rawTag = when {
                    profile == null -> "INIT"
                    profile.isRawSupported && profile.isMaxResolutionMode -> "MAX RAW"
                    profile.isRawSupported -> "RAW16"
                    else -> "LINEAR"
                }

                GlassPill(
                    modifier = Modifier.testTag("resolution_raw_badge")
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(if (telemetry.cameraReady) CalibratedEmerald else LavenderPrimary)
                        )
                        Text(
                            text = "$rawTag · $mpLabel",
                            style = MaterialTheme.typography.labelMedium,
                            color = InkPrimary
                        )
                    }
                }

                // Power Saving (Smart Calibration) Toggle Pill
                GlassPill(
                    highlighted = powerSaving,
                    onClick = { viewModel.togglePowerSaving() },
                    modifier = Modifier.testTag("power_saving_toggle")
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Bolt,
                            contentDescription = "Power Saving Smart Calibration",
                            tint = if (powerSaving) LavenderPrimary else InkSecondary,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = when {
                                powerSaving && smartCacheHit -> "SMART · HIT"
                                powerSaving -> "SMART ($cachedCount)"
                                else -> "FULL HDR"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = if (powerSaving) LavenderPrimary else InkPrimary
                        )
                    }
                }

                // Auto White Balance & Sensor White Calibration Indicator Pill
                GlassPill(
                    highlighted = awbOverride.isManual || whiteCalibration.isCalibrated,
                    onClick = { showAwbPopover = !showAwbPopover },
                    modifier = Modifier.testTag("awb_indicator_pill")
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.WbSunny,
                            contentDescription = "Auto White Balance and Sensor Calibration",
                            tint = when {
                                whiteCalibration.isCalibrated -> CalibratedEmerald
                                awbOverride.isManual -> LavenderPrimary
                                else -> InkSecondary
                            },
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = if (whiteCalibration.isCalibrated) "${telemetry.awbKelvin}K · CAL" else "${telemetry.awbKelvin}K",
                            style = MaterialTheme.typography.labelMedium,
                            color = InkPrimary
                        )
                    }
                }
            }

            // Sensor Zero-Processing Readout Strip (Shutter · ISO · Orientation + Focus + EV toggles)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val shutterText = formatShutterSpeed(telemetry.currentExposureNs)
                val orientLabel = if (deviceOrientationDeg == 90 || deviceOrientationDeg == 270) "LAND" else "PORT"
                val uhdrLabel = if (autoSaveUltraHdr) " · UHDR" else ""
                Text(
                    text = "$shutterText · ISO ${telemetry.currentIso} · $orientLabel$uhdrLabel",
                    style = MaterialTheme.typography.labelSmall,
                    color = InkSecondary
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val focusDistText = formatFocusDistance(telemetry.focusDistanceDiopters)
                    Text(
                        text = "${telemetry.afStateLabel} $focusDistText",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (telemetry.isManualFocus || showFocusBar) LavenderPrimary else InkPrimary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (showFocusBar) LavenderDeep.copy(alpha = 0.25f) else Color.Transparent)
                            .clickable { showFocusBar = !showFocusBar }
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                            .testTag("focus_pill")
                    )
                    Text(
                        text = String.format(Locale.US, "EV %+.1f", telemetry.evBias),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (showEvBiasBar) LavenderPrimary else InkPrimary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (showEvBiasBar) LavenderDeep.copy(alpha = 0.25f) else Color.Transparent)
                            .clickable { showEvBiasBar = !showEvBiasBar }
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                            .testTag("ev_bias_pill")
                    )
                }
            }

            // Optional Sensor Color & White Target Calibration Popover
            AnimatedVisibility(
                visible = showAwbPopover,
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                AwbCalibrationPopover(
                    currentKelvin = telemetry.awbKelvin,
                    currentTint = telemetry.awbTint,
                    override = awbOverride,
                    whiteCalibration = whiteCalibration,
                    autoSaveUltraHdr = autoSaveUltraHdr,
                    onToggleAutoSaveUltraHdr = { viewModel.toggleAutoSaveUltraHdr() },
                    onUpdateOverride = { viewModel.updateAwbOverride(it) },
                    onOpenWhiteCalibration = {
                        showAwbPopover = false
                        viewModel.clearCalibrationMessage()
                        showWhiteCalibrationOverlay = true
                    },
                    onResetWhiteCalibration = { viewModel.resetWhiteCalibration() },
                    onDismiss = { showAwbPopover = false }
                )
            }
        }

        // Capture / Merge Status Toast Banner
        AnimatedVisibility(
            visible = captureStatus !is CaptureStatus.Idle,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 24.dp)
        ) {
            CaptureStatusBanner(
                status = captureStatus,
                onViewCapture = { photoId ->
                    viewModel.clearCaptureStatus()
                    onOpenPhotoEditor(photoId)
                }
            )
        }

        // Error message banner if camera fails
        telemetry.errorMessage?.let { err ->
            GlassSurfaceCard(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(24.dp)
                    .widthIn(max = 420.dp)
            ) {
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodyMedium,
                    color = InkPrimary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(16.dp)
                )
            }
        }

        // 3. Bottom Glassmorphic Deck (Background Queue Pill + EV slider + Histogram + Shutter + Gallery)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            AnimatedVisibility(
                visible = backgroundState.pendingCount > 0 || backgroundState.lastCompletedPhotoId != null,
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                BackgroundProcessingPill(
                    state = backgroundState,
                    onEditPhoto = { photoId ->
                        viewModel.clearBackgroundCompletedNotice()
                        onOpenPhotoEditor(photoId)
                    }
                )
            }

            AnimatedVisibility(visible = showWhiteCalibrationOverlay) {
                WhiteCalibrationControlCard(
                    whiteCalibration = whiteCalibration,
                    isCapturing = isCalibratingWhite,
                    statusMessage = calibrationMessage,
                    onCaptureWhite = { viewModel.calibrateOnPureWhiteTarget() },
                    onReset = { viewModel.resetWhiteCalibration() },
                    onClose = { showWhiteCalibrationOverlay = false }
                )
            }

            AnimatedVisibility(visible = showFocusBar) {
                val maxDiopters = telemetry.minimumFocusDistance.let { if (it > 0.2f) it else 10f }
                GlassSurfaceCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 480.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.CenterFocusStrong,
                                    contentDescription = null,
                                    tint = if (telemetry.isManualFocus) LavenderPrimary else CalibratedEmerald,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = if (telemetry.isManualFocus) {
                                        "MANUAL FOCUS · ${formatFocusDistance(telemetry.focusDistanceDiopters)}"
                                    } else {
                                        "GOOGLE AF · ${formatFocusDistance(telemetry.focusDistanceDiopters)}"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = InkPrimary
                                )
                            }
                            TextButton(
                                onClick = { viewModel.enableAutoFocus() },
                                modifier = Modifier.testTag("auto_focus_button")
                            ) {
                                Text(
                                    text = if (telemetry.isManualFocus) "Switch to Auto AF" else "Auto AF Active",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (telemetry.isManualFocus) LavenderPrimary else CalibratedEmerald
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text("∞", style = MaterialTheme.typography.labelMedium, color = InkSecondary)
                            Slider(
                                value = telemetry.focusDistanceDiopters.coerceIn(0f, maxDiopters),
                                onValueChange = { viewModel.setManualFocusDistance(it) },
                                valueRange = 0f..maxDiopters,
                                colors = SliderDefaults.colors(
                                    thumbColor = LavenderPrimary,
                                    activeTrackColor = LavenderDeep,
                                    inactiveTrackColor = GlassBorder
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("viewfinder_focus_slider")
                            )
                            Text("MACRO", style = MaterialTheme.typography.labelSmall, color = InkSecondary)
                        }
                    }
                }
            }

            AnimatedVisibility(visible = showEvBiasBar) {
                GlassSurfaceCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 460.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "METER",
                            style = MaterialTheme.typography.labelSmall,
                            color = InkSecondary
                        )
                        Slider(
                            value = telemetry.evBias,
                            onValueChange = { viewModel.setEvBias((it * 2f).roundToInt() / 2f) },
                            valueRange = -2.5f..2.5f,
                            colors = SliderDefaults.colors(
                                thumbColor = LavenderPrimary,
                                activeTrackColor = LavenderDeep,
                                inactiveTrackColor = GlassBorder
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("viewfinder_ev_slider")
                        )
                        Text(
                            text = String.format(Locale.US, "%+.1f", telemetry.evBias),
                            style = MaterialTheme.typography.labelMedium,
                            color = LavenderPrimary
                        )
                    }
                }
            }

            val isShutterBusy = captureStatus is CaptureStatus.Capturing
            AnimatedVisibility(
                visible = telemetry.availableLenses.size > 1 &&
                    !showFocusBar &&
                    !showEvBiasBar &&
                    !showWhiteCalibrationOverlay,
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                LensSwitcherBar(
                    lenses = telemetry.availableLenses,
                    selectedLensId = telemetry.selectedLensId,
                    enabled = !isShutterBusy && !isCalibratingWhite,
                    onSelectLens = { viewModel.switchLens(it) }
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 600.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Live Clipping & Dynamic Range Histogram Indicator
                LiveHistogramPanel(
                    histogram = histogram,
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 14.dp)
                        .testTag("live_histogram_panel")
                )

                // Large Tactile Lavender Shutter Button — only locked during brief RAW burst capture
                val isBusy = captureStatus is CaptureStatus.Capturing
                val progress = (captureStatus as? CaptureStatus.Capturing)?.progress ?: 0f
                TactileShutterButton(
                    isBusy = isBusy,
                    progress = progress,
                    powerSaving = powerSaving,
                    onClick = { viewModel.capturePhoto() }
                )

                // Gallery Thumbnail Button
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 14.dp),
                    contentAlignment = Alignment.CenterEnd
                ) {
                    Surface(
                        modifier = Modifier
                            .size(56.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .clickable(onClick = onOpenGallery)
                            .testTag("open_gallery_button"),
                        shape = RoundedCornerShape(16.dp),
                        color = ObsidianGlass,
                        border = BorderStroke(1.5.dp, GlassBorder)
                    ) {
                        val thumbPath = latestPhoto?.jpegPath
                        if (thumbPath != null && File(thumbPath).exists()) {
                            AsyncImage(
                                model = File(thumbPath),
                                contentDescription = "Open HDR Gallery",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Outlined.PhotoLibrary,
                                    contentDescription = "Open HDR Gallery",
                                    tint = LavenderPrimary,
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun Camera2TexturePreview(
    viewModel: LumenRawViewModel,
    previewAspectWidth: Int,
    previewAspectHeight: Int,
    sensorOrientation: Int,
    onTapFocus: (Offset, Float, Float) -> Unit
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var textureViewRef by remember { mutableStateOf<TextureView?>(null) }

    DisposableEffect(lifecycleOwner) {
        var wasPaused = false
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    if (wasPaused) {
                        wasPaused = false
                        val tv = textureViewRef
                        if (tv != null && tv.isAvailable && tv.surfaceTexture != null) {
                            viewModel.startCameraPreview(tv.surfaceTexture!!)
                        }
                    }
                }
                Lifecycle.Event.ON_PAUSE -> {
                    wasPaused = true
                    viewModel.stopCameraPreview()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.stopCameraPreview()
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    onTapFocus(offset, size.width.toFloat(), size.height.toFloat())
                }
            }
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                TextureView(ctx).apply {
                    textureViewRef = this
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(
                            surface: SurfaceTexture,
                            width: Int,
                            height: Int
                        ) {
                            configurePreviewMatrix(
                                this@apply,
                                width,
                                height,
                                previewAspectWidth,
                                previewAspectHeight,
                                sensorOrientation
                            )
                            viewModel.startCameraPreview(surface)
                        }

                        override fun onSurfaceTextureSizeChanged(
                            surface: SurfaceTexture,
                            width: Int,
                            height: Int
                        ) {
                            configurePreviewMatrix(
                                this@apply,
                                width,
                                height,
                                previewAspectWidth,
                                previewAspectHeight,
                                sensorOrientation
                            )
                        }

                        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                            viewModel.stopCameraPreview()
                            return true
                        }

                        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                    }
                }
            },
            update = { tv ->
                if (tv.width > 0 && tv.height > 0) {
                    configurePreviewMatrix(
                        tv,
                        tv.width,
                        tv.height,
                        previewAspectWidth,
                        previewAspectHeight,
                        sensorOrientation
                    )
                }
            }
        )
    }
}

private fun configurePreviewMatrix(
    textureView: TextureView,
    viewWidth: Int,
    viewHeight: Int,
    bufferWidth: Int,
    bufferHeight: Int,
    sensorOrientation: Int
) {
    if (viewWidth == 0 || viewHeight == 0 || bufferWidth == 0 || bufferHeight == 0) return
    val matrix = Matrix()
    val cx = viewWidth / 2f
    val cy = viewHeight / 2f

    // Center-crop preview aspect ratio without stretching
    val orientedW = if (sensorOrientation % 180 == 90) bufferHeight.toFloat() else bufferWidth.toFloat()
    val orientedH = if (sensorOrientation % 180 == 90) bufferWidth.toFloat() else bufferHeight.toFloat()

    val viewRatio = viewWidth.toFloat() / viewHeight.toFloat()
    val bufRatio = orientedW / orientedH
    val scaleX: Float
    val scaleY: Float
    if (bufRatio > viewRatio) {
        scaleX = bufRatio / viewRatio
        scaleY = 1f
    } else {
        scaleX = 1f
        scaleY = viewRatio / bufRatio
    }
    matrix.setScale(scaleX, scaleY, cx, cy)
    textureView.setTransform(matrix)
}

@Composable
private fun TactileShutterButton(
    isBusy: Boolean,
    progress: Float,
    powerSaving: Boolean,
    onClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.90f else 1f,
        animationSpec = spring(dampingRatio = 0.6f, stiffness = 450f),
        label = "shutter_scale"
    )

    Box(
        modifier = Modifier
            .size(84.dp)
            .scale(scale)
            .clip(CircleShape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = !isBusy,
                onClick = onClick
            )
            .testTag("shutter_button"),
        contentAlignment = Alignment.Center
    ) {
        // Outer translucent lavender halo ring
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawCircle(
                color = if (powerSaving) LavenderPrimary.copy(alpha = 0.85f) else Color.White.copy(alpha = 0.85f),
                style = Stroke(width = 3.dp.toPx())
            )
            if (isBusy) {
                drawArc(
                    color = LavenderPrimary,
                    startAngle = -90f,
                    sweepAngle = 360f * progress.coerceIn(0.08f, 1f),
                    useCenter = false,
                    style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round)
                )
            }
        }

        // Inner tactile disc
        Box(
            modifier = Modifier
                .size(66.dp)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = if (isBusy) {
                            listOf(LavenderDeep, LavenderDeep.copy(alpha = 0.55f))
                        } else {
                            listOf(Color(0xFFF7F5FC), LavenderPrimary)
                        }
                    )
                ),
            contentAlignment = Alignment.Center
        ) {
            if (isBusy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(26.dp),
                    color = InkPrimary,
                    strokeWidth = 2.5.dp
                )
            }
        }
    }
}

@Composable
private fun LensSwitcherBar(
    lenses: List<CameraLensOption>,
    selectedLensId: String?,
    enabled: Boolean,
    onSelectLens: (String) -> Unit
) {
    Surface(
        shape = RoundedCornerShape(26.dp),
        color = ObsidianGlass,
        border = BorderStroke(1.dp, GlassBorderSubtle),
        modifier = Modifier.testTag("lens_switcher_bar")
    ) {
        Row(
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 6.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            lenses.forEach { lens ->
                val isSelected = lens.id == selectedLensId
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .widthIn(min = 48.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(
                            if (isSelected) LavenderDeep.copy(alpha = 0.55f) else Color.Transparent
                        )
                        .border(
                            width = if (isSelected) 1.dp else 0.dp,
                            color = if (isSelected) LavenderPrimary.copy(alpha = 0.7f) else Color.Transparent,
                            shape = RoundedCornerShape(20.dp)
                        )
                        .clickable(enabled = enabled && !isSelected) {
                            onSelectLens(lens.id)
                        }
                        .padding(horizontal = 10.dp)
                        .testTag("lens_option_${lens.label}")
                ) {
                    Text(
                        text = lens.label,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        color = when {
                            isSelected -> LavenderPrimary
                            enabled -> InkPrimary
                            else -> InkSecondary
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun AwbCalibrationPopover(
    currentKelvin: Int,
    currentTint: Int,
    override: AwbManualOverride,
    whiteCalibration: WhiteCalibrationProfile,
    autoSaveUltraHdr: Boolean,
    onToggleAutoSaveUltraHdr: () -> Unit,
    onUpdateOverride: (AwbManualOverride) -> Unit,
    onOpenWhiteCalibration: () -> Unit,
    onResetWhiteCalibration: () -> Unit,
    onDismiss: () -> Unit
) {
    GlassSurfaceCard(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 460.dp)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Tune,
                        contentDescription = null,
                        tint = LavenderPrimary,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "Sensor Color & Capture",
                        style = MaterialTheme.typography.titleMedium,
                        color = InkPrimary
                    )
                }
                TextButton(
                    onClick = {
                        onUpdateOverride(AwbManualOverride(isManual = false))
                        onDismiss()
                    },
                    modifier = Modifier.testTag("reset_awb_button")
                ) {
                    Text(
                        text = "Auto Physical",
                        style = MaterialTheme.typography.labelMedium,
                        color = LavenderPrimary
                    )
                }
            }

            // Auto-Save Ultra HDR JPG toggle row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(ObsidianBlack.copy(alpha = 0.45f))
                    .border(
                        1.dp,
                        if (autoSaveUltraHdr) LavenderPrimary.copy(alpha = 0.45f) else GlassBorderSubtle,
                        RoundedCornerShape(12.dp)
                    )
                    .clickable(onClick = onToggleAutoSaveUltraHdr)
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .testTag("auto_save_ultrahdr_toggle"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Auto-Save Ultra HDR JPG",
                        style = MaterialTheme.typography.labelMedium,
                        color = InkPrimary
                    )
                    Text(
                        text = "Save full 10-bit gainmap photo to gallery on capture",
                        style = MaterialTheme.typography.labelSmall,
                        color = InkSecondary
                    )
                }
                Switch(
                    checked = autoSaveUltraHdr,
                    onCheckedChange = { onToggleAutoSaveUltraHdr() },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = ObsidianBlack,
                        checkedTrackColor = LavenderPrimary,
                        uncheckedThumbColor = InkSecondary,
                        uncheckedTrackColor = ObsidianGlass
                    )
                )
            }

            // Pure White Target Calibration Entry Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(ObsidianBlack.copy(alpha = 0.45f))
                    .border(1.dp, if (whiteCalibration.isCalibrated) CalibratedEmerald.copy(alpha = 0.5f) else GlassBorderSubtle, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (whiteCalibration.isCalibrated) "Pure White Saved" else "Pure White Reference",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (whiteCalibration.isCalibrated) CalibratedEmerald else InkPrimary
                    )
                    Text(
                        text = if (whiteCalibration.isCalibrated) {
                            String.format(
                                Locale.US,
                                "R×%.2f G×%.2f B×%.2f",
                                whiteCalibration.corrR,
                                whiteCalibration.corrG,
                                whiteCalibration.corrB
                            )
                        } else {
                            "Fix green/tint cast from white surface"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = InkSecondary
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (whiteCalibration.isCalibrated) {
                        TextButton(
                            onClick = onResetWhiteCalibration,
                            modifier = Modifier.testTag("reset_white_calibration_top_button")
                        ) {
                            Text("Reset", color = InkSecondary)
                        }
                    }
                    Button(
                        onClick = onOpenWhiteCalibration,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = LavenderPrimary,
                            contentColor = ObsidianBlack
                        ),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.testTag("open_white_calibration_button")
                    ) {
                        Text("Calibrate", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }

            HorizontalDivider(color = GlassBorderSubtle)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("TEMP OFFSET", style = MaterialTheme.typography.labelSmall, color = InkSecondary)
                Text(
                    text = "${currentKelvin}K (${if (override.temperatureOffsetKelvin >= 0) "+" else ""}${override.temperatureOffsetKelvin}K)",
                    style = MaterialTheme.typography.labelSmall,
                    color = LavenderPrimary
                )
            }
            Slider(
                value = override.temperatureOffsetKelvin.toFloat(),
                onValueChange = {
                    onUpdateOverride(
                        override.copy(isManual = true, temperatureOffsetKelvin = it.roundToInt())
                    )
                },
                valueRange = -1500f..1500f,
                colors = SliderDefaults.colors(
                    thumbColor = LavenderPrimary,
                    activeTrackColor = LavenderDeep,
                    inactiveTrackColor = GlassBorder
                )
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("TINT FINE-TUNE", style = MaterialTheme.typography.labelSmall, color = InkSecondary)
                Text(
                    text = "$currentTint",
                    style = MaterialTheme.typography.labelSmall,
                    color = LavenderPrimary
                )
            }
            Slider(
                value = override.tintOffset.toFloat(),
                onValueChange = {
                    onUpdateOverride(
                        override.copy(isManual = true, tintOffset = it.roundToInt())
                    )
                },
                valueRange = -50f..50f,
                colors = SliderDefaults.colors(
                    thumbColor = LavenderPrimary,
                    activeTrackColor = LavenderDeep,
                    inactiveTrackColor = GlassBorder
                )
            )
        }
    }
}

@Composable
private fun WhiteTargetAlignmentReticle() {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            modifier = Modifier
                .size(196.dp)
                .border(2.dp, LavenderPrimary.copy(alpha = 0.9f), RoundedCornerShape(20.dp))
                .background(Color.White.copy(alpha = 0.05f), RoundedCornerShape(20.dp)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Outlined.Colorize,
                contentDescription = "Aim pure white target inside box",
                tint = LavenderPrimary.copy(alpha = 0.85f),
                modifier = Modifier.size(28.dp)
            )
        }
        GlassPill {
            Text(
                text = "AIM AT PURE WHITE IMAGE OR PAPER",
                style = MaterialTheme.typography.labelSmall,
                color = InkPrimary
            )
        }
    }
}

@Composable
private fun WhiteCalibrationControlCard(
    whiteCalibration: WhiteCalibrationProfile,
    isCapturing: Boolean,
    statusMessage: String?,
    onCaptureWhite: () -> Unit,
    onReset: () -> Unit,
    onClose: () -> Unit
) {
    GlassSurfaceCard(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 480.dp)
            .testTag("white_calibration_panel")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Pure White Sensor Calibration",
                    style = MaterialTheme.typography.titleMedium,
                    color = InkPrimary
                )
                TextButton(
                    onClick = onClose,
                    modifier = Modifier.testTag("white_cal_close_button")
                ) {
                    Text("Done", color = LavenderPrimary)
                }
            }

            val detailText = statusMessage ?: if (whiteCalibration.isCalibrated) {
                String.format(
                    Locale.US,
                    "Saved calibration active · R×%.2f G×%.2f B×%.2f",
                    whiteCalibration.corrR,
                    whiteCalibration.corrG,
                    whiteCalibration.corrB
                )
            } else {
                "Fill the center box with a pure white screen or paper, then tap Capture White to save."
            }
            Text(
                text = detailText,
                style = MaterialTheme.typography.bodySmall,
                color = if (whiteCalibration.isCalibrated && statusMessage == null) CalibratedEmerald else InkSecondary
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (whiteCalibration.isCalibrated) {
                    OutlinedButton(
                        onClick = onReset,
                        enabled = !isCapturing,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, GlassBorder),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("white_cal_reset_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Refresh,
                            contentDescription = null,
                            tint = InkSecondary,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Reset", color = InkPrimary)
                    }
                }
                Button(
                    onClick = onCaptureWhite,
                    enabled = !isCapturing,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = LavenderPrimary,
                        contentColor = ObsidianBlack
                    ),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("white_cal_capture_button")
                ) {
                    if (isCapturing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            color = ObsidianBlack,
                            strokeWidth = 2.dp
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Sampling RAW...")
                    } else {
                        Text("Capture Pure White & Save", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun CaptureStatusBanner(
    status: CaptureStatus,
    onViewCapture: (String) -> Unit
) {
    GlassSurfaceCard {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            when (status) {
                is CaptureStatus.Capturing -> {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        color = LavenderPrimary,
                        strokeWidth = 2.dp
                    )
                    Text(status.stepLabel, style = MaterialTheme.typography.bodyMedium, color = InkPrimary)
                }
                is CaptureStatus.Completed -> {
                    Icon(
                        imageVector = Icons.Outlined.AutoAwesome,
                        contentDescription = null,
                        tint = CalibratedEmerald,
                        modifier = Modifier.size(18.dp)
                    )
                    val modeLabel = when {
                        status.usedSmartCache && status.usedHighlightRecovery -> "Smart Cache + Highlight Merge"
                        status.usedSmartCache -> "Smart Cache Instant HDR"
                        else -> "Linear RAW HDR Saved"
                    }
                    Text(modeLabel, style = MaterialTheme.typography.bodyMedium, color = InkPrimary)
                    TextButton(onClick = { onViewCapture(status.photoId) }) {
                        Text("Edit", color = LavenderPrimary)
                    }
                }
                is CaptureStatus.Error -> {
                    Text(status.message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }
                CaptureStatus.Idle -> Unit
            }
        }
    }
}

@Composable
private fun BackgroundProcessingPill(
    state: BackgroundProcessingState,
    onEditPhoto: (String) -> Unit
) {
    GlassSurfaceCard(
        modifier = Modifier
            .widthIn(max = 460.dp)
            .testTag("background_processing_pill")
    ) {
        if (state.pendingCount > 0) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(15.dp),
                        color = LavenderPrimary,
                        strokeWidth = 2.dp
                    )
                    val prefix = if (state.pendingCount > 1) "${state.pendingCount} queued · " else ""
                    Text(
                        text = "$prefix${state.activeStepLabel ?: "Developing HDR RAW"}",
                        style = MaterialTheme.typography.labelMedium,
                        color = InkPrimary
                    )
                }
                LinearProgressIndicator(
                    progress = { state.activeProgress.coerceIn(0.05f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp)),
                    color = LavenderPrimary,
                    trackColor = GlassBorderSubtle
                )
            }
        } else if (state.lastCompletedPhotoId != null) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.AutoAwesome,
                    contentDescription = null,
                    tint = CalibratedEmerald,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = state.lastCompletedLabel ?: "RAW HDR Saved",
                    style = MaterialTheme.typography.labelMedium,
                    color = InkPrimary
                )
                TextButton(
                    onClick = { onEditPhoto(state.lastCompletedPhotoId) },
                    modifier = Modifier.testTag("bg_completed_edit_button")
                ) {
                    Text("Edit", color = LavenderPrimary)
                }
            }
        }
    }
}

private fun snapOrientationWithHysteresis(rawDeg: Int, currentSnapped: Int): Int {
    val diffFromCurrent = kotlin.math.abs(((rawDeg - currentSnapped + 540) % 360) - 180)
    if (diffFromCurrent <= 60) return currentSnapped
    return when {
        rawDeg in 45..134 -> 90
        rawDeg in 135..224 -> 180
        rawDeg in 225..314 -> 270
        else -> 0
    }
}

@Composable
private fun CameraPermissionGate(onRequestPermission: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBlack)
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        GlassSurfaceCard(modifier = Modifier.widthIn(max = 420.dp)) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(LavenderDeep.copy(alpha = 0.22f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Outlined.CameraAlt,
                        contentDescription = null,
                        tint = LavenderPrimary,
                        modifier = Modifier.size(30.dp)
                    )
                }
                Text(
                    text = stringResource(R.string.camera_permission_title),
                    style = MaterialTheme.typography.headlineSmall,
                    color = InkPrimary,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = stringResource(R.string.camera_permission_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = InkSecondary,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(4.dp))
                Button(
                    onClick = onRequestPermission,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = LavenderPrimary,
                        contentColor = ObsidianBlack
                    ),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                        .testTag("grant_camera_permission_button")
                ) {
                    Text(
                        text = stringResource(R.string.grant_camera_permission),
                        style = MaterialTheme.typography.titleMedium
                    )
                }
            }
        }
    }
}

private fun formatShutterSpeed(ns: Long): String {
    if (ns <= 0L) return "1/60s"
    val sec = ns / 1_000_000_000.0
    return if (sec >= 0.4) {
        String.format(Locale.US, "%.1fs", sec)
    } else {
        val denom = (1.0 / sec).roundToInt().coerceAtLeast(1)
        "1/${denom}s"
    }
}

private fun formatFocusDistance(diopters: Float): String {
    if (diopters <= 0.08f) return "∞"
    val meters = 1.0f / diopters
    return if (meters >= 1.0f) {
        String.format(Locale.US, "%.1fm", meters)
    } else {
        "${(meters * 100f).roundToInt()}cm"
    }
}
