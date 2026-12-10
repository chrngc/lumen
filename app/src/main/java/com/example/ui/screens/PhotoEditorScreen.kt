package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.ExportFormat
import com.example.ui.LumenRawViewModel
import com.example.ui.components.GlassPill
import com.example.ui.components.GlassSurfaceCard
import com.example.ui.theme.GlassBorder
import com.example.ui.theme.InkPrimary
import com.example.ui.theme.InkSecondary
import com.example.ui.theme.LavenderDeep
import com.example.ui.theme.LavenderPrimary
import com.example.ui.theme.ObsidianBlack
import com.example.ui.theme.ObsidianGlass
import com.example.ui.theme.ObsidianSurface
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun PhotoEditorScreen(
    photoId: String,
    viewModel: LumenRawViewModel,
    onBack: () -> Unit
) {
    LaunchedEffect(photoId) {
        viewModel.openPhotoForEditing(photoId)
    }

    val state by viewModel.editorState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var showWhiteBalanceControls by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    var zoomScale by remember { mutableFloatStateOf(1f) }
    var panX by remember { mutableFloatStateOf(0f) }
    var panY by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(state.exportMessage) {
        state.exportMessage?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            viewModel.clearExportMessage()
        }
    }

    Scaffold(
        containerColor = ObsidianBlack,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            // 1. Real-Time Linear Radiance Preview Canvas
            when {
                state.isLoading -> {
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator(color = LavenderPrimary)
                        Text(
                            text = "Decoding Float16 linear radiance map...",
                            style = MaterialTheme.typography.bodyMedium,
                            color = InkSecondary
                        )
                    }
                }
                state.previewBitmap != null -> {
                    Image(
                        bitmap = state.previewBitmap!!.asImageBitmap(),
                        contentDescription = "Linear HDR Radiance Preview",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(Unit) {
                                detectTransformGestures { _, pan, zoom, _ ->
                                    zoomScale = (zoomScale * zoom).coerceIn(1f, 4f)
                                    if (zoomScale > 1.01f) {
                                        panX += pan.x
                                        panY += pan.y
                                    } else {
                                        panX = 0f
                                        panY = 0f
                                    }
                                }
                            }
                            .graphicsLayer(
                                scaleX = zoomScale,
                                scaleY = zoomScale,
                                translationX = panX,
                                translationY = panY
                            )
                    )
                }
                state.errorMessage != null -> {
                    Text(
                        text = state.errorMessage!!,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.align(Alignment.Center)
                    )
                }
            }

            // 2. Top Action & Telemetry Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(ObsidianGlass)
                        .testTag("editor_back_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = "Back to Gallery",
                        tint = InkPrimary
                    )
                }

                state.photo?.let { p ->
                    val mp = (p.fullWidth.toLong() * p.fullHeight.toLong()) / 1_000_000.0
                    GlassPill {
                        Text(
                            text = String.format(
                                Locale.US,
                                "%.1fMP · %.1f EV DR · %dK",
                                mp,
                                p.dynamicRangeStops,
                                p.awbKelvin + state.tempShiftKelvin
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = InkPrimary
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IconButton(
                        onClick = { showWhiteBalanceControls = !showWhiteBalanceControls },
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(if (showWhiteBalanceControls) LavenderDeep.copy(alpha = 0.35f) else ObsidianGlass)
                            .testTag("editor_wb_toggle")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Tune,
                            contentDescription = "White Balance Fine Tune",
                            tint = if (showWhiteBalanceControls) LavenderPrimary else InkPrimary
                        )
                    }
                    IconButton(
                        onClick = { confirmDelete = true },
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(ObsidianGlass)
                            .testTag("editor_delete_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.DeleteOutline,
                            contentDescription = "Delete Photo",
                            tint = InkPrimary
                        )
                    }
                }
            }

            // 3. Bottom Non-Destructive Exposure & Export Deck
            GlassSurfaceCard(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .widthIn(max = 580.dp)
                    .navigationBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 14.dp),
                cornerRadius = 26.dp
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // Exposure EV Slider Header
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = "LINEAR RADIANCE EXPOSURE",
                                style = MaterialTheme.typography.labelSmall,
                                color = InkSecondary
                            )
                            Text(
                                text = if (state.exposureEv == 0f) {
                                    "Auto Full-Range Fit (0–255)"
                                } else {
                                    "Adaptive HDR Trim"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = InkPrimary
                            )
                        }
                        Text(
                            text = String.format(Locale.US, "%+.2f EV", state.exposureEv),
                            style = MaterialTheme.typography.titleMedium,
                            color = LavenderPrimary
                        )
                    }

                    Slider(
                        value = state.exposureEv,
                        onValueChange = { raw ->
                            val snapped = (raw * 20f).roundToInt() / 20f
                            viewModel.updateEditorExposure(snapped)
                        },
                        valueRange = -3.0f..3.0f,
                        colors = SliderDefaults.colors(
                            thumbColor = LavenderPrimary,
                            activeTrackColor = LavenderDeep,
                            inactiveTrackColor = GlassBorder
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("editor_exposure_slider")
                    )

                    // Optional Subtle WB Temp/Tint Sliders
                    AnimatedVisibility(visible = showWhiteBalanceControls) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("TEMP SHIFT", style = MaterialTheme.typography.labelSmall, color = InkSecondary)
                                Text(
                                    text = "${if (state.tempShiftKelvin >= 0) "+" else ""}${state.tempShiftKelvin}K",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = LavenderPrimary
                                )
                            }
                            Slider(
                                value = state.tempShiftKelvin.toFloat(),
                                onValueChange = {
                                    viewModel.updateEditorWhiteBalance(it.roundToInt(), state.tintShift)
                                },
                                valueRange = -1500f..1500f,
                                colors = SliderDefaults.colors(
                                    thumbColor = LavenderPrimary,
                                    activeTrackColor = LavenderDeep,
                                    inactiveTrackColor = GlassBorder
                                ),
                                modifier = Modifier.testTag("editor_temp_slider")
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("TINT SHIFT", style = MaterialTheme.typography.labelSmall, color = InkSecondary)
                                Text(
                                    text = "${state.tintShift}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = LavenderPrimary
                                )
                            }
                            Slider(
                                value = state.tintShift.toFloat(),
                                onValueChange = {
                                    viewModel.updateEditorWhiteBalance(state.tempShiftKelvin, it.roundToInt())
                                },
                                valueRange = -50f..50f,
                                colors = SliderDefaults.colors(
                                    thumbColor = LavenderPrimary,
                                    activeTrackColor = LavenderDeep,
                                    inactiveTrackColor = GlassBorder
                                ),
                                modifier = Modifier.testTag("editor_tint_slider")
                            )
                        }
                    }

                    // Export Format Selector (Ultra HDR Gainmap / 32-bit Float TIFF / SDR JPEG)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            ExportFormat.entries.forEach { format ->
                                val selected = state.selectedExportFormat == format
                                val enabled = format != ExportFormat.ULTRA_HDR_JPEG || state.ultraHdrSupported
                                val tag = when (format) {
                                    ExportFormat.ULTRA_HDR_JPEG -> "export_format_ultrahdr"
                                    ExportFormat.LINEAR_FLOAT32_TIFF -> "export_format_tiff"
                                    ExportFormat.STANDARD_JPEG -> "export_format_jpeg"
                                }
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(
                                            when {
                                                selected -> LavenderDeep.copy(alpha = 0.42f)
                                                enabled -> ObsidianSurface.copy(alpha = 0.7f)
                                                else -> ObsidianSurface.copy(alpha = 0.35f)
                                            }
                                        )
                                        .border(
                                            width = 1.dp,
                                            color = if (selected) LavenderPrimary else GlassBorder,
                                            shape = RoundedCornerShape(12.dp)
                                        )
                                        .clickable(enabled = enabled) {
                                            viewModel.selectExportFormat(format)
                                        }
                                        .padding(horizontal = 6.dp, vertical = 6.dp)
                                        .testTag(tag)
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text(
                                            text = format.shortLabel,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = when {
                                                selected -> LavenderPrimary
                                                enabled -> InkPrimary
                                                else -> InkSecondary.copy(alpha = 0.5f)
                                            },
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = ".${format.extension}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (selected) LavenderPrimary.copy(alpha = 0.85f) else InkSecondary
                                        )
                                    }
                                }
                            }
                        }

                        Text(
                            text = state.selectedExportFormat.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = InkSecondary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    // Action Buttons: Reset to True-to-Life & Export
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = { viewModel.resetToTrueToLife() },
                            border = BorderStroke(1.dp, GlassBorder),
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("reset_true_to_life_button")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.RestartAlt,
                                contentDescription = null,
                                tint = InkPrimary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.size(6.dp))
                            Text(
                                text = "Reset",
                                style = MaterialTheme.typography.labelMedium,
                                color = InkPrimary
                            )
                        }

                        Button(
                            onClick = { viewModel.exportEditedJpeg() },
                            enabled = !state.isExporting && state.previewBitmap != null,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = LavenderPrimary,
                                contentColor = ObsidianBlack
                            ),
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier
                                .weight(1.35f)
                                .height(48.dp)
                                .testTag("export_jpeg_button")
                        ) {
                            if (state.isExporting) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    color = ObsidianBlack,
                                    strokeWidth = 2.dp
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Outlined.Download,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.size(6.dp))
                                Text(
                                    text = "Export ${state.selectedExportFormat.shortLabel}",
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmDelete && state.photo != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            containerColor = ObsidianSurface,
            title = { Text("Delete RAW Capture?", color = InkPrimary) },
            text = {
                Text(
                    "This removes both the exported JPEG and the linear radiance bundle from app storage.",
                    color = InkSecondary
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        viewModel.deletePhoto(state.photo!!) { onBack() }
                    }
                ) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) {
                    Text("Cancel", color = LavenderPrimary)
                }
            }
        )
    }
}
