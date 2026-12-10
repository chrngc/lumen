package com.example.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.camera.AwbManualOverride
import com.example.camera.BackgroundProcessingState
import com.example.camera.Camera2RawController
import com.example.camera.CaptureStatus
import com.example.camera.LiveHistogramData
import com.example.camera.RawFrameData
import com.example.camera.SensorProfile
import com.example.camera.ViewfinderTelemetry
import com.example.data.CalibrationCurveEntity
import com.example.data.CapturedPhotoEntity
import com.example.data.ExportFormat
import com.example.data.LoadedRadianceBundle
import com.example.data.LumenRawDatabase
import com.example.data.LumenRawRepository
import com.example.data.RadianceBundleStore
import com.example.data.WhiteCalibrationProfile
import com.example.data.WhiteCalibrationStore
import com.example.imaging.ColorCalibrationEngine
import com.example.imaging.HdrMergeEngine
import com.example.imaging.PiecewiseResponseCurve
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min

data class EditorUiState(
    val isLoading: Boolean = true,
    val photo: CapturedPhotoEntity? = null,
    val previewBitmap: Bitmap? = null,
    val exposureEv: Float = 0.0f,
    val tempShiftKelvin: Int = 0,
    val tintShift: Int = 0,
    val selectedExportFormat: ExportFormat = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        ExportFormat.ULTRA_HDR_JPEG
    } else {
        ExportFormat.LINEAR_FLOAT32_TIFF
    },
    val ultraHdrSupported: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
    val isExporting: Boolean = false,
    val exportMessage: String? = null,
    val errorMessage: String? = null
)

class LumenRawViewModel(application: Application) : AndroidViewModel(application) {

    private val database = LumenRawDatabase.getInstance(application)
    private val bundleStore = RadianceBundleStore(application)
    private val whiteCalibrationStore = WhiteCalibrationStore(application)
    private val repository = LumenRawRepository(
        curveDao = database.calibrationCurveDao(),
        photoDao = database.capturedPhotoDao(),
        bundleStore = bundleStore
    )

    val cameraController = Camera2RawController(application)

    val telemetry: StateFlow<ViewfinderTelemetry> = cameraController.telemetry
    val histogram: StateFlow<LiveHistogramData> = cameraController.histogram

    val whiteCalibration: StateFlow<WhiteCalibrationProfile> = whiteCalibrationStore.profileFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, WhiteCalibrationProfile())

    val photos: StateFlow<List<CapturedPhotoEntity>> = repository.allPhotos
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val latestPhoto: StateFlow<CapturedPhotoEntity?> = photos
        .map { it.firstOrNull() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val cachedCurveCount: StateFlow<Int> = repository.cachedCurveCount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    private data class PendingMergeJob(
        val profile: SensorProfile,
        val manualAwb: AwbManualOverride,
        val whiteCalibration: WhiteCalibrationProfile,
        val captureOrientationDeg: Int,
        val useSmartCache: Boolean,
        val cachedCurveEntity: CalibrationCurveEntity?,
        val frames: List<RawFrameData>,
        val usedHighlightRecovery: Boolean,
        val autoSaveUltraHdr: Boolean
    )

    companion object {
        private const val MAX_QUEUED_JOBS = 3

        fun computeCaptureOrientation(
            sensorOrientation: Int,
            isFrontFacing: Boolean,
            deviceCwDegrees: Int
        ): Int {
            val dev = ((deviceCwDegrees % 360) + 360) % 360
            return if (isFrontFacing) {
                (sensorOrientation - dev + 360) % 360
            } else {
                (sensorOrientation + dev) % 360
            }
        }
    }

    private val _smartCacheHit = MutableStateFlow(false)
    val smartCacheHit: StateFlow<Boolean> = _smartCacheHit.asStateFlow()

    private val _powerSavingEnabled = MutableStateFlow(false)
    val powerSavingEnabled: StateFlow<Boolean> = _powerSavingEnabled.asStateFlow()

    private val _autoSaveUltraHdr = MutableStateFlow(true)
    val autoSaveUltraHdr: StateFlow<Boolean> = _autoSaveUltraHdr.asStateFlow()

    private val _awbOverride = MutableStateFlow(AwbManualOverride())
    val awbOverride: StateFlow<AwbManualOverride> = _awbOverride.asStateFlow()

    private val _captureStatus = MutableStateFlow<CaptureStatus>(CaptureStatus.Idle)
    val captureStatus: StateFlow<CaptureStatus> = _captureStatus.asStateFlow()

    private val _backgroundState = MutableStateFlow(BackgroundProcessingState())
    val backgroundState: StateFlow<BackgroundProcessingState> = _backgroundState.asStateFlow()

    private val _deviceOrientationDeg = MutableStateFlow(0)
    val deviceOrientationDeg: StateFlow<Int> = _deviceOrientationDeg.asStateFlow()

    private val _isCalibratingWhite = MutableStateFlow(false)
    val isCalibratingWhite: StateFlow<Boolean> = _isCalibratingWhite.asStateFlow()

    private val _calibrationMessage = MutableStateFlow<String?>(null)
    val calibrationMessage: StateFlow<String?> = _calibrationMessage.asStateFlow()

    private val _editorState = MutableStateFlow(EditorUiState())
    val editorState: StateFlow<EditorUiState> = _editorState.asStateFlow()

    private val mergeQueue = Channel<PendingMergeJob>(capacity = MAX_QUEUED_JOBS)
    private val queuedJobsCount = AtomicInteger(0)

    private var activeBundle: LoadedRadianceBundle? = null
    private var scrubBundleWidth: Int = 0
    private var scrubBundleHeight: Int = 0
    private var scrubLinearSrgb: FloatArray? = null
    private var renderJob: Job? = null

    init {
        viewModelScope.launch(Dispatchers.IO) {
            repository.pruneExcessPhotos(LumenRawRepository.MAX_IN_APP_PHOTOS)
        }
        viewModelScope.launch(Dispatchers.Default) {
            for (job in mergeQueue) {
                processQueuedJob(job)
            }
        }
    }

    fun startCameraPreview(surfaceTexture: SurfaceTexture) {
        viewModelScope.launch {
            cameraController.startCamera(surfaceTexture)
            refreshCacheAvailability()
        }
    }

    fun stopCameraPreview() {
        viewModelScope.launch {
            cameraController.stopCamera()
        }
    }

    fun switchLens(lensId: String) {
        if (_captureStatus.value is CaptureStatus.Capturing || _isCalibratingWhite.value) return
        viewModelScope.launch {
            cameraController.switchLens(lensId)
            refreshCacheAvailability()
        }
    }

    fun toggleAutoSaveUltraHdr() {
        _autoSaveUltraHdr.value = !_autoSaveUltraHdr.value
    }

    fun togglePowerSaving() {
        val next = !_powerSavingEnabled.value
        _powerSavingEnabled.value = next
        if (next) {
            refreshCacheAvailability()
        }
    }

    private fun refreshCacheAvailability() {
        val currentTelemetry = telemetry.value
        val cameraId = currentTelemetry.sensorProfile?.cameraId ?: return
        viewModelScope.launch {
            val match = repository.findMatchingCalibrationCurve(
                cameraId = cameraId,
                ambientLuminanceLog2 = currentTelemetry.ambientLuminanceLog2,
                iso = currentTelemetry.currentIso
            )
            _smartCacheHit.value = match != null
        }
    }

    fun setEvBias(ev: Float) {
        cameraController.setEvBias(ev)
        refreshCacheAvailability()
    }

    fun updateAwbOverride(override: AwbManualOverride) {
        _awbOverride.value = override
        cameraController.setAwbManualOverride(override)
    }

    fun tapToFocus(nx: Float, ny: Float) {
        cameraController.triggerTapToFocus(nx, ny)
    }

    fun setManualFocusDistance(diopters: Float) {
        cameraController.setManualFocusDistance(diopters)
    }

    fun enableAutoFocus() {
        cameraController.enableAutoFocus()
    }

    fun clearCalibrationMessage() {
        _calibrationMessage.value = null
    }

    fun calibrateOnPureWhiteTarget() {
        if (_isCalibratingWhite.value || _captureStatus.value is CaptureStatus.Capturing) return
        val profile = telemetry.value.sensorProfile ?: return
        val manualAwb = _awbOverride.value
        _isCalibratingWhite.value = true
        _calibrationMessage.value = "Sampling center pure white RAW target..."

        viewModelScope.launch {
            try {
                val lockedFocus = cameraController.lockFocusForCapture()
                val rawFrame = cameraController.captureSingleFrameForCalibration(lockedFocus)
                val outcome = withContext(Dispatchers.Default) {
                    ColorCalibrationEngine.computeWhiteCalibrationFromRawFrame(
                        frame = rawFrame,
                        sensorProfile = profile,
                        manualOverride = manualAwb
                    )
                }
                when (outcome) {
                    is ColorCalibrationEngine.WhiteCalibrationOutcome.Success -> {
                        whiteCalibrationStore.saveCalibration(outcome.profile)
                        val pct = outcome.profile.measuredTintPercent
                        val castLabel = when {
                            pct > 0 -> "Removed +$pct% green tint"
                            pct < 0 -> "Removed $pct% magenta tint"
                            else -> "Neutral pure white locked"
                        }
                        _calibrationMessage.value = "Saved! $castLabel"
                    }
                    is ColorCalibrationEngine.WhiteCalibrationOutcome.Failure -> {
                        _calibrationMessage.value = outcome.reason
                    }
                }
            } catch (t: Throwable) {
                _calibrationMessage.value = t.localizedMessage ?: "White calibration capture failed"
            } finally {
                cameraController.unlockFocusAfterCapture()
                _isCalibratingWhite.value = false
            }
        }
    }

    fun resetWhiteCalibration() {
        viewModelScope.launch {
            whiteCalibrationStore.resetCalibration()
            _calibrationMessage.value = "White calibration reset to sensor default"
        }
    }

    fun updateDeviceOrientation(snappedDeg: Int) {
        val norm = ((snappedDeg % 360) + 360) % 360
        val snapped = when {
            norm in 45..134 -> 90
            norm in 135..224 -> 180
            norm in 225..314 -> 270
            else -> 0
        }
        if (_deviceOrientationDeg.value != snapped) {
            _deviceOrientationDeg.value = snapped
        }
    }

    fun clearCaptureStatus() {
        _captureStatus.value = CaptureStatus.Idle
    }

    fun clearBackgroundCompletedNotice() {
        _backgroundState.value = _backgroundState.value.copy(
            lastCompletedPhotoId = null,
            lastCompletedLabel = null
        )
    }

    fun capturePhoto() {
        if (_captureStatus.value is CaptureStatus.Capturing) {
            return
        }
        if (queuedJobsCount.get() >= MAX_QUEUED_JOBS) {
            _captureStatus.value = CaptureStatus.Error("Background HDR queue full ($MAX_QUEUED_JOBS/$MAX_QUEUED_JOBS) — finishing render")
            return
        }
        val profile = telemetry.value.sensorProfile ?: return
        val usePowerSaving = _powerSavingEnabled.value
        val shouldAutoSaveUltraHdr = _autoSaveUltraHdr.value
        val currentTel = telemetry.value
        val manualAwb = _awbOverride.value
        val whiteCalSnapshot = whiteCalibration.value
        val shotOrientation = computeCaptureOrientation(
            sensorOrientation = profile.sensorOrientation,
            isFrontFacing = profile.isFrontFacing,
            deviceCwDegrees = _deviceOrientationDeg.value
        )

        viewModelScope.launch {
            try {
                _captureStatus.value = CaptureStatus.Capturing("Locking focus...", 0.18f)
                val lockedFocusDist = cameraController.lockFocusForCapture()

                val cachedCurveEntity = if (usePowerSaving) {
                    repository.findMatchingCalibrationCurve(
                        cameraId = profile.cameraId,
                        ambientLuminanceLog2 = currentTel.ambientLuminanceLog2,
                        iso = currentTel.currentIso
                    )
                } else null

                val job = if (usePowerSaving && cachedCurveEntity != null) {
                    _smartCacheHit.value = true
                    _captureStatus.value = CaptureStatus.Capturing("Capturing smart RAW...", 0.55f)
                    val (baseFrame, recoveryFrame) = cameraController.captureSingleWithOptionalHighlightRecovery(
                        lockedFocusDistance = lockedFocusDist
                    )
                    PendingMergeJob(
                        profile = profile,
                        manualAwb = manualAwb,
                        whiteCalibration = whiteCalSnapshot,
                        captureOrientationDeg = shotOrientation,
                        useSmartCache = true,
                        cachedCurveEntity = cachedCurveEntity,
                        frames = listOfNotNull(baseFrame, recoveryFrame),
                        usedHighlightRecovery = recoveryFrame != null,
                        autoSaveUltraHdr = shouldAutoSaveUltraHdr
                    )
                } else {
                    _captureStatus.value = CaptureStatus.Capturing("Capturing RAW HDR bracket...", 0.55f)
                    val frames = cameraController.captureExposureBracket(lockedFocusDistance = lockedFocusDist)
                    PendingMergeJob(
                        profile = profile,
                        manualAwb = manualAwb,
                        whiteCalibration = whiteCalSnapshot,
                        captureOrientationDeg = shotOrientation,
                        useSmartCache = false,
                        cachedCurveEntity = null,
                        frames = frames,
                        usedHighlightRecovery = false,
                        autoSaveUltraHdr = shouldAutoSaveUltraHdr
                    )
                }

                val pending = queuedJobsCount.incrementAndGet()
                _backgroundState.value = _backgroundState.value.copy(
                    pendingCount = pending,
                    activeStepLabel = _backgroundState.value.activeStepLabel ?: "Queued RAW HDR merge..."
                )
                mergeQueue.send(job)
                // Immediately release shutter so user can keep shooting without waiting for HDR merge
                _captureStatus.value = CaptureStatus.Idle
            } catch (t: Throwable) {
                _captureStatus.value = CaptureStatus.Error(
                    t.localizedMessage ?: "RAW HDR capture failed (${t::class.simpleName})"
                )
            } finally {
                cameraController.unlockFocusAfterCapture()
            }
        }
    }

    private suspend fun processQueuedJob(job: PendingMergeJob) {
        try {
            val mergeOutput = if (job.useSmartCache && job.cachedCurveEntity != null && job.frames.isNotEmpty()) {
                val baseFrame = job.frames[0]
                val recFrame = job.frames.getOrNull(1)
                HdrMergeEngine.mergeWithCachedCurve(
                    baseFrame = baseFrame,
                    highlightRecoveryFrame = recFrame,
                    cachedCurve = PiecewiseResponseCurve.deserialize(job.cachedCurveEntity.piecewiseCurveSerialized),
                    cachedGainR = job.cachedCurveEntity.awbGainR,
                    cachedGainG = job.cachedCurveEntity.awbGainG,
                    cachedGainB = job.cachedCurveEntity.awbGainB,
                    sensorProfile = job.profile,
                    manualAwbOverride = job.manualAwb,
                    whiteCalibration = job.whiteCalibration,
                    sensorOrientation = job.captureOrientationDeg
                ) { label, prog ->
                    _backgroundState.value = _backgroundState.value.copy(
                        pendingCount = queuedJobsCount.get().coerceAtLeast(1),
                        activeStepLabel = label,
                        activeProgress = prog
                    )
                }
            } else {
                val out = HdrMergeEngine.mergeFullExposureBracket(
                    frames = job.frames,
                    sensorProfile = job.profile,
                    manualAwbOverride = job.manualAwb,
                    whiteCalibration = job.whiteCalibration,
                    sensorOrientation = job.captureOrientationDeg
                ) { label, prog ->
                    _backgroundState.value = _backgroundState.value.copy(
                        pendingCount = queuedJobsCount.get().coerceAtLeast(1),
                        activeStepLabel = label,
                        activeProgress = prog
                    )
                }
                repository.saveCalibrationCurve(
                    cameraId = job.profile.cameraId,
                    iso = out.baseIso,
                    baseExposureNs = out.baseExposureNs,
                    ambientLuminanceLog2 = out.ambientLuminanceLog2,
                    curve = out.responseCurve,
                    gainR = out.awbResult.gainR,
                    gainG = out.awbResult.gainG,
                    gainB = out.awbResult.gainB,
                    kelvin = out.awbResult.kelvin,
                    tint = out.awbResult.tint
                )
                _smartCacheHit.value = true
                out
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                _backgroundState.value = _backgroundState.value.copy(
                    activeStepLabel = "Encoding Ultra HDR Gainmap...",
                    activeProgress = 0.93f
                )
                HdrMergeEngine.attachUltraHdrGainmapFromLinearBundle(
                    baseBitmap = mergeOutput.previewBitmap,
                    bundleWidth = mergeOutput.bundleWidth,
                    bundleHeight = mergeOutput.bundleHeight,
                    bundleLinearSrgb = mergeOutput.bundleLinearSrgb,
                    adaptiveCurve = mergeOutput.adaptiveCurve
                )
            }

            _backgroundState.value = _backgroundState.value.copy(
                activeStepLabel = if (job.autoSaveUltraHdr) "Auto-saving Ultra HDR & bundle" else "Saving .lraw bundle",
                activeProgress = 0.96f
            )

            val saved = repository.persistMergedCapture(
                mergeOutput = mergeOutput,
                sensorOrientation = job.captureOrientationDeg,
                usedSmartCache = job.useSmartCache,
                usedHighlightRecovery = job.usedHighlightRecovery
            )
            val autoExportResult = if (job.autoSaveUltraHdr) {
                repository.autoExportCaptureToGallery(saved.id, mergeOutput.previewBitmap)
            } else null

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                runCatching { mergeOutput.previewBitmap.gainmap?.gainmapContents?.recycle() }
            }
            if (!mergeOutput.previewBitmap.isRecycled) {
                mergeOutput.previewBitmap.recycle()
            }

            val hdrTag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) "Ultra HDR" else "HDR JPEG"
            val label = when {
                autoExportResult?.success == true && job.useSmartCache -> "Smart $hdrTag saved to Gallery"
                autoExportResult?.success == true -> "${job.frames.size}-Frame $hdrTag saved to Gallery"
                job.useSmartCache && job.usedHighlightRecovery -> "Smart Cache + Highlight HDR"
                job.useSmartCache -> "Smart Cache HDR"
                else -> "${job.frames.size}-Frame Linear HDR"
            }

            val remaining = queuedJobsCount.decrementAndGet().coerceAtLeast(0)
            _backgroundState.value = BackgroundProcessingState(
                pendingCount = remaining,
                activeStepLabel = if (remaining > 0) "Starting next RAW merge..." else null,
                activeProgress = if (remaining > 0) 0.08f else 0f,
                lastCompletedPhotoId = saved.id,
                lastCompletedLabel = label
            )
        } catch (t: Throwable) {
            val remaining = queuedJobsCount.decrementAndGet().coerceAtLeast(0)
            _backgroundState.value = _backgroundState.value.copy(
                pendingCount = remaining,
                activeStepLabel = if (remaining > 0) "Retrying next capture..." else null,
                activeProgress = 0f
            )
            _captureStatus.value = CaptureStatus.Error(
                t.localizedMessage ?: "Background HDR failed (${t::class.simpleName})"
            )
        }
    }

    // --- Post-Capture Non-Destructive Radiance Editor ---

    fun openPhotoForEditing(photoId: String) {
        renderJob?.cancel()
        _editorState.value = EditorUiState(isLoading = true)
        viewModelScope.launch {
            val photo = repository.getPhotoById(photoId)
            if (photo == null) {
                _editorState.value = EditorUiState(isLoading = false, errorMessage = "Photo not found")
                return@launch
            }

            val bundle = repository.loadRadianceBundle(photo.radianceBundlePath)
            if (bundle == null) {
                _editorState.value = EditorUiState(
                    isLoading = false,
                    photo = photo,
                    errorMessage = "Linear radiance bundle missing"
                )
                return@launch
            }
            activeBundle = bundle
            prepareScrubDownsample(bundle)

            val initialBitmap = withContext(Dispatchers.Default) {
                HdrMergeEngine.renderBitmapFromLinearRadiance(
                    width = scrubBundleWidth,
                    height = scrubBundleHeight,
                    linearSrgb = scrubLinearSrgb ?: bundle.linearSrgb,
                    exposureEvOffset = photo.appliedEvOffset,
                    tempShiftKelvin = photo.appliedTempShift,
                    tintShift = photo.appliedTintShift
                )
            }

            _editorState.value = _editorState.value.copy(
                isLoading = false,
                photo = photo,
                previewBitmap = initialBitmap,
                exposureEv = photo.appliedEvOffset,
                tempShiftKelvin = photo.appliedTempShift,
                tintShift = photo.appliedTintShift,
                errorMessage = null
            )
        }
    }

    private fun prepareScrubDownsample(bundle: LoadedRadianceBundle) {
        val longEdge = max(bundle.width, bundle.height)
        val factor = max(1, longEdge / 1440)
        if (factor == 1) {
            scrubBundleWidth = bundle.width
            scrubBundleHeight = bundle.height
            scrubLinearSrgb = bundle.linearSrgb
            return
        }
        val sw = bundle.width / factor
        val sh = bundle.height / factor
        val dst = FloatArray(sw * sh * 3)
        for (y in 0 until sh) {
            val sy = min(bundle.height - 1, y * factor)
            for (x in 0 until sw) {
                val sx = min(bundle.width - 1, x * factor)
                val sIdx = (sy * bundle.width + sx) * 3
                val dIdx = (y * sw + x) * 3
                dst[dIdx] = bundle.linearSrgb[sIdx]
                dst[dIdx + 1] = bundle.linearSrgb[sIdx + 1]
                dst[dIdx + 2] = bundle.linearSrgb[sIdx + 2]
            }
        }
        scrubBundleWidth = sw
        scrubBundleHeight = sh
        scrubLinearSrgb = dst
    }

    fun updateEditorExposure(ev: Float) {
        val clamped = ev.coerceIn(-3.0f, 3.0f)
        val cur = _editorState.value
        _editorState.value = cur.copy(exposureEv = clamped, exportMessage = null)
        scheduleLiveRadianceRender(clamped, cur.tempShiftKelvin, cur.tintShift)
    }

    fun updateEditorWhiteBalance(tempShiftKelvin: Int, tintShift: Int) {
        val cur = _editorState.value
        val t = tempShiftKelvin.coerceIn(-1500, 1500)
        val tint = tintShift.coerceIn(-50, 50)
        _editorState.value = cur.copy(tempShiftKelvin = t, tintShift = tint, exportMessage = null)
        scheduleLiveRadianceRender(cur.exposureEv, t, tint)
    }

    fun resetToTrueToLife() {
        val cur = _editorState.value
        _editorState.value = cur.copy(
            exposureEv = 0.0f,
            tempShiftKelvin = 0,
            tintShift = 0,
            exportMessage = null
        )
        scheduleLiveRadianceRender(0.0f, 0, 0)
    }

    private fun scheduleLiveRadianceRender(ev: Float, tempShift: Int, tintShift: Int) {
        val linear = scrubLinearSrgb ?: return
        val w = scrubBundleWidth
        val h = scrubBundleHeight
        if (w <= 0 || h <= 0) return

        renderJob?.cancel()
        renderJob = viewModelScope.launch(Dispatchers.Default) {
            val bmp = HdrMergeEngine.renderBitmapFromLinearRadiance(
                width = w,
                height = h,
                linearSrgb = linear,
                exposureEvOffset = ev,
                tempShiftKelvin = tempShift,
                tintShift = tintShift
            )
            _editorState.value = _editorState.value.copy(previewBitmap = bmp)
        }
    }

    fun selectExportFormat(format: ExportFormat) {
        if (format == ExportFormat.ULTRA_HDR_JPEG && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            _editorState.value = _editorState.value.copy(
                selectedExportFormat = ExportFormat.LINEAR_FLOAT32_TIFF,
                exportMessage = "Ultra HDR requires Android 14+; selected 32-bit TIFF to preserve full HDR detail"
            )
            return
        }
        _editorState.value = _editorState.value.copy(
            selectedExportFormat = format,
            exportMessage = null
        )
    }

    fun exportEditedJpeg() {
        val state = _editorState.value
        val photo = state.photo ?: return
        val bundle = activeBundle ?: return
        if (state.isExporting) return

        val effectiveFormat = if (
            state.selectedExportFormat == ExportFormat.ULTRA_HDR_JPEG &&
            Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        ) {
            ExportFormat.STANDARD_JPEG
        } else {
            state.selectedExportFormat
        }

        viewModelScope.launch {
            _editorState.value = _editorState.value.copy(isExporting = true, exportMessage = null)
            var linearRgb: FloatArray? = null
            val fullResBmp = withContext(Dispatchers.Default) {
                when (effectiveFormat) {
                    ExportFormat.ULTRA_HDR_JPEG -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            HdrMergeEngine.renderUltraHdrBitmapFromLinearRadiance(
                                width = bundle.width,
                                height = bundle.height,
                                linearSrgb = bundle.linearSrgb,
                                exposureEvOffset = state.exposureEv,
                                tempShiftKelvin = state.tempShiftKelvin,
                                tintShift = state.tintShift
                            )
                        } else {
                            HdrMergeEngine.renderBitmapFromLinearRadiance(
                                width = bundle.width,
                                height = bundle.height,
                                linearSrgb = bundle.linearSrgb,
                                exposureEvOffset = state.exposureEv,
                                tempShiftKelvin = state.tempShiftKelvin,
                                tintShift = state.tintShift
                            )
                        }
                    }
                    ExportFormat.LINEAR_FLOAT32_TIFF -> {
                        linearRgb = HdrMergeEngine.renderLinearAdjustedSrgb(
                            width = bundle.width,
                            height = bundle.height,
                            linearSrgb = bundle.linearSrgb,
                            exposureEvOffset = state.exposureEv,
                            tempShiftKelvin = state.tempShiftKelvin,
                            tintShift = state.tintShift
                        )
                        HdrMergeEngine.renderBitmapFromLinearRadiance(
                            width = bundle.width,
                            height = bundle.height,
                            linearSrgb = bundle.linearSrgb,
                            exposureEvOffset = state.exposureEv,
                            tempShiftKelvin = state.tempShiftKelvin,
                            tintShift = state.tintShift
                        )
                    }
                    ExportFormat.STANDARD_JPEG -> {
                        HdrMergeEngine.renderBitmapFromLinearRadiance(
                            width = bundle.width,
                            height = bundle.height,
                            linearSrgb = bundle.linearSrgb,
                            exposureEvOffset = state.exposureEv,
                            tempShiftKelvin = state.tempShiftKelvin,
                            tintShift = state.tintShift
                        )
                    }
                }
            }
            val result = repository.saveEditedPhoto(
                photo = photo,
                renderedBitmap = fullResBmp,
                evOffset = state.exposureEv,
                tempShift = state.tempShiftKelvin,
                tintShift = state.tintShift,
                exportFormat = effectiveFormat,
                bundleWidth = bundle.width,
                bundleHeight = bundle.height,
                linearRgb = linearRgb
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                runCatching { fullResBmp.gainmap?.gainmapContents?.recycle() }
            }
            fullResBmp.recycle()

            val msg = if (result.success) {
                "Saved ${effectiveFormat.shortLabel} to ${result.locationLabel}"
            } else {
                "Export failed"
            }
            _editorState.value = _editorState.value.copy(
                isExporting = false,
                exportMessage = msg
            )
        }
    }

    fun clearExportMessage() {
        _editorState.value = _editorState.value.copy(exportMessage = null)
    }

    fun deletePhoto(photo: CapturedPhotoEntity, onDeleted: () -> Unit) {
        viewModelScope.launch {
            repository.deletePhoto(photo)
            onDeleted()
        }
    }

    fun deletePhotos(photos: List<CapturedPhotoEntity>, onDeleted: () -> Unit = {}) {
        if (photos.isEmpty()) return
        viewModelScope.launch {
            repository.deletePhotos(photos)
            onDeleted()
        }
    }

    override fun onCleared() {
        super.onCleared()
        // Camera resources are released via Lifecycle ON_PAUSE and TextureView surface destruction
    }
}
