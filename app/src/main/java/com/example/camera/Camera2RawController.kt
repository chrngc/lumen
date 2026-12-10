package com.example.camera

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Rational
import android.util.Size
import android.view.Surface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

class Camera2RawController(private val context: Context) {

    companion object {
        private const val TAG = "Camera2RawController"
        private val LINEAR_TONEMAP_POINTS = floatArrayOf(0f, 0f, 1f, 1f)
        private val LINEAR_IDENTITY_TONEMAP = TonemapCurve(
            LINEAR_TONEMAP_POINTS,
            LINEAR_TONEMAP_POINTS,
            LINEAR_TONEMAP_POINTS
        )

        data class AfRegionBounds(
            val left: Int,
            val top: Int,
            val right: Int,
            val bottom: Int,
            val weight: Int
        ) {
            val centerX: Int get() = (left + right) / 2
            val centerY: Int get() = (top + bottom) / 2
        }

        fun computeAfRegionBounds(
            normalizedX: Float,
            normalizedY: Float,
            sensorOrientation: Int,
            isFrontFacing: Boolean,
            activeWidth: Int,
            activeHeight: Int
        ): AfRegionBounds {
            val w = activeWidth.coerceAtLeast(64)
            val h = activeHeight.coerceAtLeast(64)
            val nx = normalizedX.coerceIn(0f, 1f)
            val ny = normalizedY.coerceIn(0f, 1f)
            val vx = if (isFrontFacing) 1f - nx else nx
            val rot = ((sensorOrientation % 360) + 360) % 360

            val (ax, ay) = when (rot) {
                90 -> ny to (1f - vx)
                180 -> (1f - vx) to (1f - ny)
                270 -> (1f - ny) to vx
                else -> vx to ny
            }

            val cx = (ax * w).roundToInt().coerceIn(0, w - 1)
            val cy = (ay * h).roundToInt().coerceIn(0, h - 1)
            val halfW = (w * 0.08f).roundToInt().coerceAtLeast(16)
            val halfH = (h * 0.08f).roundToInt().coerceAtLeast(16)

            val left = (cx - halfW).coerceIn(0, (w - 32).coerceAtLeast(0))
            val top = (cy - halfH).coerceIn(0, (h - 32).coerceAtLeast(0))
            val right = (cx + halfW).coerceIn(left + 16, w)
            val bottom = (cy + halfH).coerceIn(top + 16, h)
            return AfRegionBounds(
                left = left,
                top = top,
                right = right,
                bottom = bottom,
                weight = MeteringRectangle.METERING_WEIGHT_MAX - 100
            )
        }

        fun computeAfMeteringRectangle(
            normalizedX: Float,
            normalizedY: Float,
            sensorOrientation: Int,
            isFrontFacing: Boolean,
            activeWidth: Int,
            activeHeight: Int
        ): MeteringRectangle {
            val b = computeAfRegionBounds(
                normalizedX = normalizedX,
                normalizedY = normalizedY,
                sensorOrientation = sensorOrientation,
                isFrontFacing = isFrontFacing,
                activeWidth = activeWidth,
                activeHeight = activeHeight
            )
            return MeteringRectangle(Rect(b.left, b.top, b.right, b.bottom), b.weight)
        }

        fun formatLensZoomLabel(
            isFrontFacing: Boolean,
            eq35mm: Float,
            mainBackEq35: Float,
            frontCount: Int
        ): String {
            if (isFrontFacing) {
                return if (frontCount <= 1) {
                    "FRONT"
                } else {
                    val ratio = (eq35mm / mainBackEq35.coerceAtLeast(10f)).coerceIn(0.4f, 3f)
                    if (ratio < 0.9f) "F·0.7x" else "FRONT"
                }
            }
            val ratio = (eq35mm / mainBackEq35.coerceAtLeast(10f)).coerceIn(0.3f, 20f)
            return when {
                kotlin.math.abs(ratio - 1.0f) < 0.12f -> "1x"
                ratio < 0.9f -> {
                    val tenths = (ratio * 10f).roundToInt() / 10f
                    String.format(java.util.Locale.US, "%.1fx", tenths)
                }
                ratio >= 2.5f && kotlin.math.abs(ratio - ratio.roundToInt()) < 0.28f -> "${ratio.roundToInt()}x"
                kotlin.math.abs(ratio - ratio.roundToInt()) < 0.18f -> "${ratio.roundToInt()}x"
                else -> String.format(java.util.Locale.US, "%.1fx", (ratio * 10f).roundToInt() / 10f)
            }
        }
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val lifecycleMutex = Mutex()

    @Volatile
    private var isStopping = false

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var rawImageReader: ImageReader? = null
    private var analysisImageReader: ImageReader? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var activeSurfaceTexture: SurfaceTexture? = null

    private var activeProfile: SensorProfile? = null
    private var activeCharacteristics: CameraCharacteristics? = null
    private var colorSpaceTransform: ColorSpaceTransform = ColorSpaceTransform(
        arrayOf(
            Rational(1, 1), Rational(0, 1), Rational(0, 1),
            Rational(0, 1), Rational(1, 1), Rational(0, 1),
            Rational(0, 1), Rational(0, 1), Rational(1, 1)
        )
    )

    private val _telemetry = MutableStateFlow(ViewfinderTelemetry())
    val telemetry: StateFlow<ViewfinderTelemetry> = _telemetry.asStateFlow()

    private val _histogram = MutableStateFlow(LiveHistogramData())
    val histogram: StateFlow<LiveHistogramData> = _histogram.asStateFlow()

    private var currentExposureNs: Long = 16_000_000L
    private var currentIso: Int = 100
    private var evBias: Float = 0f
    private var lastAeUpdateMs: Long = 0L
    private var manualAwbOverride = AwbManualOverride()

    private val requestLock = Any()

    @Volatile
    private var isCapturing = false

    @Volatile
    private var lastKnownFocusDistance: Float? = null

    @Volatile
    private var isManualFocusMode = false

    @Volatile
    private var manualFocusDiopters = 0f

    @Volatile
    private var activeAfRegions: Array<MeteringRectangle>? = null

    private val pendingCaptureFrames = ConcurrentLinkedQueue<RawFrameData>()
    @Volatile
    private var expectedCaptureFrames = 0
    @Volatile
    private var captureDeferred: CompletableDeferred<List<RawFrameData>>? = null
    @Volatile
    private var selectedLensOption: CameraLensOption? = null

    @Volatile
    private var focusLockDeferred: CompletableDeferred<Float?>? = null

    fun setEvBias(ev: Float) {
        evBias = ev.coerceIn(-3.0f, 3.0f)
        _telemetry.value = _telemetry.value.copy(evBias = evBias)
    }

    fun setAwbManualOverride(override: AwbManualOverride) {
        manualAwbOverride = override
        if (override.isManual) {
            _telemetry.value = _telemetry.value.copy(
                awbKelvin = (5200 + override.temperatureOffsetKelvin).coerceIn(2200, 9000),
                awbTint = override.tintOffset.coerceIn(-50, 50)
            )
        }
    }

    private fun computeEq35mmFocal(chars: CameraCharacteristics): Pair<Float, Float> {
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.firstOrNull()
            ?.takeIf { it > 0.1f }
            ?: 4.5f
        val physSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val diag = if (physSize != null && physSize.width > 0f && physSize.height > 0f) {
            kotlin.math.hypot(physSize.width.toDouble(), physSize.height.toDouble()).toFloat()
        } else {
            7.2f
        }
        val eq35 = focal * (43.2666f / diag.coerceAtLeast(1f))
        return focal to eq35
    }

    fun enumerateAvailableLenses(): List<CameraLensOption> {
        val topLevelIds = try {
            cameraManager.cameraIdList
        } catch (e: Exception) {
            Log.e(TAG, "Failed listing cameras", e)
            return emptyList()
        }
        val topLevelSet = topLevelIds.toSet()

        data class RawLensCandidate(
            val id: String,
            val openCameraId: String,
            val physicalCameraId: String?,
            val charsId: String,
            val focalMm: Float,
            val eq35mm: Float,
            val isFront: Boolean,
            val supportsRaw: Boolean,
            val maxRawArea: Long,
            val isLogicalWrapper: Boolean
        )

        val candidates = mutableListOf<RawLensCandidate>()
        for (id in topLevelIds) {
            try {
                val chars = cameraManager.getCameraCharacteristics(id)
                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
                if (!caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)) continue
                val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: continue
                if (facing != CameraCharacteristics.LENS_FACING_BACK &&
                    facing != CameraCharacteristics.LENS_FACING_FRONT
                ) continue

                val isFront = (facing == CameraCharacteristics.LENS_FACING_FRONT)
                val supportsRaw = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) &&
                    findLargestRawSize(chars) != null
                val rawArea = if (supportsRaw) {
                    findLargestRawSize(chars)?.first?.let { it.width.toLong() * it.height.toLong() } ?: 0L
                } else 0L
                val (focalMm, eq35mm) = computeEq35mmFocal(chars)

                val physIds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                    caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
                ) {
                    chars.physicalCameraIds
                } else {
                    emptySet()
                }

                candidates.add(
                    RawLensCandidate(
                        id = id,
                        openCameraId = id,
                        physicalCameraId = null,
                        charsId = id,
                        focalMm = focalMm,
                        eq35mm = eq35mm,
                        isFront = isFront,
                        supportsRaw = supportsRaw,
                        maxRawArea = rawArea,
                        isLogicalWrapper = physIds.size >= 2
                    )
                )

                for (physId in physIds) {
                    try {
                        val pChars = cameraManager.getCameraCharacteristics(physId)
                        val pCaps = pChars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
                        if (!pCaps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)) continue
                        val pFacing = pChars.get(CameraCharacteristics.LENS_FACING) ?: facing
                        if (pFacing != CameraCharacteristics.LENS_FACING_BACK &&
                            pFacing != CameraCharacteristics.LENS_FACING_FRONT
                        ) continue

                        val pSupportsRaw = pCaps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) &&
                            findLargestRawSize(pChars) != null
                        val pMap = pChars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                        val hasYuv = (pMap?.getOutputSizes(ImageFormat.YUV_420_888)?.isNotEmpty() == true)
                        if (!pSupportsRaw && !hasYuv) continue

                        val pRawArea = if (pSupportsRaw) {
                            findLargestRawSize(pChars)?.first?.let { it.width.toLong() * it.height.toLong() } ?: 0L
                        } else 0L
                        val (pFocalMm, pEq35mm) = computeEq35mmFocal(pChars)

                        val directOpen = physId in topLevelSet
                        candidates.add(
                            RawLensCandidate(
                                id = if (directOpen) physId else "$id:$physId",
                                openCameraId = if (directOpen) physId else id,
                                physicalCameraId = if (directOpen) null else physId,
                                charsId = physId,
                                focalMm = pFocalMm,
                                eq35mm = pEq35mm,
                                isFront = (pFacing == CameraCharacteristics.LENS_FACING_FRONT),
                                supportsRaw = pSupportsRaw,
                                maxRawArea = pRawArea,
                                isLogicalWrapper = false
                            )
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "Skipping physical camera $physId", e)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Skipping camera $id", e)
            }
        }

        if (candidates.isEmpty()) return emptyList()

        // Deduplicate by (facing, focal bracket): keep logical wrapper when focal matches main sensor
        // so MAX_RES mode remains active on the primary sensor, otherwise prefer RAW-capable direct IDs.
        val deduped = mutableListOf<RawLensCandidate>()
        for (cand in candidates) {
            val matchIdx = deduped.indexOfFirst { existing ->
                existing.isFront == cand.isFront &&
                    kotlin.math.abs(existing.eq35mm - cand.eq35mm) / max(1f, min(existing.eq35mm, cand.eq35mm)) < 0.12f
            }
            if (matchIdx < 0) {
                deduped.add(cand)
            } else {
                val cur = deduped[matchIdx]
                val candBetter = (cand.supportsRaw && !cur.supportsRaw) ||
                    (cand.supportsRaw == cur.supportsRaw && cand.physicalCameraId == null && cur.physicalCameraId != null) ||
                    (cand.supportsRaw == cur.supportsRaw && cand.physicalCameraId == cur.physicalCameraId && cand.maxRawArea > cur.maxRawArea)
                if (candBetter) {
                    deduped[matchIdx] = cand
                }
            }
        }

        val backLenses = deduped.filter { !it.isFront }.sortedBy { it.eq35mm }
        val frontLenses = deduped.filter { it.isFront }.sortedBy { it.eq35mm }

        val mainBack = backLenses
            .filter { it.supportsRaw }
            .maxByOrNull { it.maxRawArea * 10 - kotlin.math.abs(it.eq35mm - 24f).toLong() }
            ?: backLenses.firstOrNull { kotlin.math.abs(it.eq35mm - 24f) < 6f }
            ?: backLenses.firstOrNull()

        val mainBackEq35 = mainBack?.eq35mm ?: 24f
        val frontCount = frontLenses.size

        return (backLenses + frontLenses).map { c ->
            CameraLensOption(
                id = c.id,
                openCameraId = c.openCameraId,
                physicalCameraId = c.physicalCameraId,
                characteristicsCameraId = c.charsId,
                label = formatLensZoomLabel(c.isFront, c.eq35mm, mainBackEq35, frontCount),
                focalLengthMm = c.focalMm,
                eq35mmFocalLength = c.eq35mm,
                isFrontFacing = c.isFront,
                supportsRaw = c.supportsRaw,
                isDefaultMain = (mainBack != null && c.id == mainBack.id)
            )
        }
    }

    fun querySensorProfile(): SensorProfile? {
        return try {
            val lenses = enumerateAvailableLenses()
            val chosen = lenses.firstOrNull { it.id == selectedLensOption?.id }
                ?: lenses.firstOrNull { it.isDefaultMain }
                ?: lenses.firstOrNull()
            if (chosen != null) {
                selectedLensOption = chosen
                val chars = cameraManager.getCameraCharacteristics(chosen.characteristicsCameraId)
                return buildSensorProfile(chosen, chars)
            }
            val cameraId = selectBestRawCameraId() ?: return null
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            buildSensorProfile(cameraId, chars)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to query sensor profile", e)
            null
        }
    }

    private fun selectBestRawCameraId(): String? {
        var anyFallbackId: String? = null
        var backFallbackId: String? = null
        var bestRawId: String? = null
        var bestRawArea = -1L

        val ids = try {
            cameraManager.cameraIdList
        } catch (e: Exception) {
            Log.e(TAG, "Failed listing cameras", e)
            return null
        }

        for (id in ids) {
            try {
                val chars = cameraManager.getCameraCharacteristics(id)
                if (anyFallbackId == null) anyFallbackId = id

                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing != CameraCharacteristics.LENS_FACING_BACK) continue

                if (backFallbackId == null) backFallbackId = id

                val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
                val supportsRaw = capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
                if (!supportsRaw) continue

                val (size, _) = findLargestRawSize(chars) ?: continue
                val area = size.width.toLong() * size.height.toLong()
                if (area > bestRawArea) {
                    bestRawArea = area
                    bestRawId = id
                }
            } catch (e: Exception) {
                Log.w(TAG, "Skipping camera $id due to characteristics error", e)
            }
        }
        return bestRawId ?: backFallbackId ?: anyFallbackId
    }

    private fun findLargestRawSize(chars: CameraCharacteristics): Pair<Size, Boolean>? {
        val defaultMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val defaultRawSizes = defaultMap?.getOutputSizes(ImageFormat.RAW_SENSOR) ?: emptyArray()
        val maxDefault = defaultRawSizes.maxByOrNull { it.width.toLong() * it.height.toLong() }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val maxResMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
            val maxResRawSizes = maxResMap?.getOutputSizes(ImageFormat.RAW_SENSOR) ?: emptyArray()
            val maxRes = maxResRawSizes.maxByOrNull { it.width.toLong() * it.height.toLong() }
            if (maxRes != null) {
                val defaultArea = (maxDefault?.width?.toLong() ?: 0L) * (maxDefault?.height?.toLong() ?: 0L)
                val maxResArea = maxRes.width.toLong() * maxRes.height.toLong()
                if (maxResArea > defaultArea) {
                    return maxRes to true
                }
            }
        }
        return maxDefault?.let { it to false }
    }

    private fun buildSensorProfile(lens: CameraLensOption, chars: CameraCharacteristics): SensorProfile {
        return buildSensorProfile(
            cameraId = lens.id,
            chars = chars,
            openCameraId = lens.openCameraId,
            physicalCameraId = lens.physicalCameraId
        )
    }

    private fun buildSensorProfile(
        cameraId: String,
        chars: CameraCharacteristics,
        openCameraId: String = cameraId,
        physicalCameraId: String? = null
    ): SensorProfile {
        val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        val rawSupported = capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)

        val defaultMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val rawMatch = if (rawSupported) findLargestRawSize(chars) else null

        val captureSize = rawMatch?.first
            ?: defaultMap?.getOutputSizes(ImageFormat.YUV_420_888)
                ?.maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: Size(1280, 720)

        val isMaxResMode = rawMatch?.second == true

        val previewCandidates = defaultMap?.getOutputSizes(SurfaceTexture::class.java) ?: arrayOf(Size(1280, 720))
        val targetAspect = captureSize.width.toDouble() / max(1, captureSize.height).toDouble()
        val previewSize = previewCandidates
            .filter { it.width <= 1920 && it.height <= 1440 }
            .minByOrNull { size ->
                val aspectDiff = kotlin.math.abs((size.width.toDouble() / max(1, size.height).toDouble()) - targetAspect)
                aspectDiff * 10.0 - (size.width.toLong() * size.height.toLong()) / 2_000_000.0
            }
            ?: previewCandidates.firstOrNull()
            ?: Size(1280, 720)

        val cfaInt = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
            ?: CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB
        val cfa = when (cfaInt) {
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> ColorFilterArrangement.GRBG
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> ColorFilterArrangement.GBRG
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> ColorFilterArrangement.BGGR
            else -> ColorFilterArrangement.RGGB
        }

        val blackPatternObj = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        val blackLevels = FloatArray(4) { idx ->
            blackPatternObj?.getOffsetForIndex(idx % 2, idx / 2)?.toFloat() ?: 64f
        }

        val whiteLevel = (chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)?.toFloat() ?: 1023f)
            .coerceAtLeast(128f)

        val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val exposureLongRange = if (expRange != null && expRange.lower > 0L && expRange.upper >= expRange.lower) {
            expRange.lower..expRange.upper
        } else {
            100_000L..1_000_000_000L
        }

        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val sensitivityIntRange = if (isoRange != null && isoRange.lower > 0 && isoRange.upper >= isoRange.lower) {
            isoRange.lower..isoRange.upper
        } else {
            50..3200
        }

        val cal1 = extractMatrix3x3(chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1))
        val col1 = extractMatrix3x3(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1))
        val fwd1 = extractMatrix3x3(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1))

        colorSpaceTransform = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1) ?: ColorSpaceTransform(
            arrayOf(
                Rational(1, 1), Rational(0, 1), Rational(0, 1),
                Rational(0, 1), Rational(1, 1), Rational(0, 1),
                Rational(0, 1), Rational(0, 1), Rational(1, 1)
            )
        )

        val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val lensFacing = chars.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK
        val minFocusDist = (chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f)
            .coerceAtLeast(0f)
        val maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)

        return SensorProfile(
            cameraId = cameraId,
            openCameraId = openCameraId,
            physicalCameraId = physicalCameraId,
            isRawSupported = rawSupported && rawMatch != null,
            isMaxResolutionMode = isMaxResMode,
            captureSize = captureSize,
            previewSize = previewSize,
            sensorOrientation = orientation,
            isFrontFacing = (lensFacing == CameraCharacteristics.LENS_FACING_FRONT),
            cfaPattern = cfa,
            blackLevelPattern = blackLevels,
            whiteLevel = whiteLevel,
            exposureTimeRangeNs = exposureLongRange,
            sensitivityRangeIso = sensitivityIntRange,
            calibrationTransform1 = cal1,
            colorTransform1 = col1,
            forwardMatrix1 = fwd1,
            minimumFocusDistance = minFocusDist,
            maxAfRegions = maxAfRegions,
            activeArrayWidth = activeArray?.width() ?: captureSize.width,
            activeArrayHeight = activeArray?.height() ?: captureSize.height
        )
    }

    private fun extractMatrix3x3(transform: ColorSpaceTransform?): FloatArray {
        if (transform == null) {
            return floatArrayOf(
                1f, 0f, 0f,
                0f, 1f, 0f,
                0f, 0f, 1f
            )
        }
        val out = FloatArray(9)
        for (r in 0 until 3) {
            for (c in 0 until 3) {
                val rat = transform.getElement(c, r)
                out[r * 3 + c] = if (rat.denominator != 0) rat.toFloat() else if (r == c) 1f else 0f
            }
        }
        return out
    }

    suspend fun switchLens(lensId: String): SensorProfile? {
        val target = _telemetry.value.availableLenses.firstOrNull { it.id == lensId } ?: return null
        if (selectedLensOption?.id == target.id && cameraDevice != null && captureSession != null) {
            return activeProfile
        }
        val surfaceTexture = activeSurfaceTexture ?: return null
        selectedLensOption = target
        isManualFocusMode = false
        activeAfRegions = null
        lastKnownFocusDistance = null
        return startCamera(surfaceTexture, forceRestart = true)
    }

    @SuppressLint("MissingPermission")
    suspend fun startCamera(surfaceTexture: SurfaceTexture, forceRestart: Boolean = false): SensorProfile? =
        lifecycleMutex.withLock {
            withContext(Dispatchers.Main) {
                if (!forceRestart && activeSurfaceTexture === surfaceTexture && cameraDevice != null && captureSession != null) {
                    return@withContext activeProfile
                }

                stopCameraInternal()
                isStopping = false
                startBackgroundThread()
                activeSurfaceTexture = surfaceTexture

                val lenses = enumerateAvailableLenses()
                val chosenLens = lenses.firstOrNull { it.id == selectedLensOption?.id }
                    ?: lenses.firstOrNull { it.isDefaultMain }
                    ?: lenses.firstOrNull()
                selectedLensOption = chosenLens

                val profile = querySensorProfile()
                if (profile == null) {
                    _telemetry.value = _telemetry.value.copy(
                        cameraReady = false,
                        availableLenses = lenses,
                        selectedLensId = chosenLens?.id,
                        errorMessage = "No compatible camera sensor detected."
                    )
                    return@withContext null
                }

                activeProfile = profile
                activeCharacteristics = runCatching {
                    val charId = profile.physicalCameraId ?: profile.openCameraId
                    cameraManager.getCameraCharacteristics(charId)
                }.getOrNull()

                currentIso = profile.sensitivityRangeIso.first.coerceAtLeast(100)
                    .coerceIn(profile.sensitivityRangeIso.first, profile.sensitivityRangeIso.last)
                currentExposureNs = 16_666_666L
                    .coerceIn(profile.exposureTimeRangeNs.first, profile.exposureTimeRangeNs.last)

                _telemetry.value = _telemetry.value.copy(
                    sensorProfile = profile,
                    currentExposureNs = currentExposureNs,
                    currentIso = currentIso,
                    minimumFocusDistance = profile.minimumFocusDistance,
                    isManualFocus = isManualFocusMode,
                    afStateLabel = if (isManualFocusMode) "MF" else "AF",
                    availableLenses = lenses,
                    selectedLensId = chosenLens?.id ?: profile.cameraId,
                    errorMessage = null
                )

                try {
                    surfaceTexture.setDefaultBufferSize(profile.previewSize.width, profile.previewSize.height)
                    previewSurface = Surface(surfaceTexture)

                    val device = openCameraDevice(profile.openCameraId)
                    cameraDevice = device
                    createSessionWithProfile(device, profile)
                    _telemetry.value = _telemetry.value.copy(cameraReady = true, errorMessage = null)
                    profile
                } catch (e: Throwable) {
                    Log.e(TAG, "Error starting Camera2 RAW pipeline", e)
                    stopCameraInternal()
                    _telemetry.value = _telemetry.value.copy(
                        cameraReady = false,
                        errorMessage = e.localizedMessage ?: "Failed to start Camera2 session"
                    )
                    null
                }
            }
        }

    private suspend fun createSessionWithProfile(device: CameraDevice, profile: SensorProfile) {
        try {
            setupImageReadersAndSession(device, profile, includeAnalysisStream = true)
        } catch (e: Throwable) {
            runCatching { captureSession?.close() }
            captureSession = null
            if (profile.isMaxResolutionMode) {
                Log.w(TAG, "Max-res concurrent session rejected; falling back to standard RAW_SENSOR max", e)
                val chars = activeCharacteristics ?: cameraManager.getCameraCharacteristics(profile.physicalCameraId ?: profile.openCameraId)
                val defaultMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val fallbackRawSize = defaultMap?.getOutputSizes(ImageFormat.RAW_SENSOR)
                    ?.maxByOrNull { it.width.toLong() * it.height.toLong() }
                    ?: profile.captureSize
                val fallbackProfile = profile.copy(
                    isMaxResolutionMode = false,
                    captureSize = fallbackRawSize
                )
                activeProfile = fallbackProfile
                _telemetry.value = _telemetry.value.copy(sensorProfile = fallbackProfile)
                try {
                    setupImageReadersAndSession(device, fallbackProfile, includeAnalysisStream = true)
                } catch (e2: Throwable) {
                    runCatching { captureSession?.close() }
                    captureSession = null
                    Log.w(TAG, "3-stream session rejected; falling back to 2-stream preview + capture", e2)
                    setupImageReadersAndSession(device, fallbackProfile, includeAnalysisStream = false)
                }
            } else {
                Log.w(TAG, "3-stream session rejected; falling back to 2-stream preview + capture", e)
                try {
                    setupImageReadersAndSession(device, profile, includeAnalysisStream = false)
                } catch (e2: Throwable) {
                    if (profile.isRawSupported && profile.physicalCameraId != null) {
                        runCatching { captureSession?.close() }
                        captureSession = null
                        val chars = activeCharacteristics ?: cameraManager.getCameraCharacteristics(profile.physicalCameraId)
                        val defaultMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                        val yuvSize = defaultMap?.getOutputSizes(ImageFormat.YUV_420_888)
                            ?.maxByOrNull { it.width.toLong() * it.height.toLong() }
                            ?: profile.captureSize
                        val yuvProfile = profile.copy(isRawSupported = false, captureSize = yuvSize)
                        activeProfile = yuvProfile
                        _telemetry.value = _telemetry.value.copy(sensorProfile = yuvProfile)
                        setupImageReadersAndSession(device, yuvProfile, includeAnalysisStream = false)
                    } else {
                        throw e2
                    }
                }
            }
        }
    }

    private suspend fun setupImageReadersAndSession(
        device: CameraDevice,
        profile: SensorProfile,
        includeAnalysisStream: Boolean
    ) {
        rawImageReader?.close()
        analysisImageReader?.close()
        analysisImageReader = null

        val captureFormat = if (profile.isRawSupported) ImageFormat.RAW_SENSOR else ImageFormat.YUV_420_888
        val readerMaxImages = if (profile.isRawSupported) 7 else 4
        rawImageReader = ImageReader.newInstance(
            profile.captureSize.width,
            profile.captureSize.height,
            captureFormat,
            readerMaxImages
        ).apply {
            setOnImageAvailableListener({ reader ->
                if (isStopping) return@setOnImageAvailableListener
                var img: Image? = null
                try {
                    img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                    if (expectedCaptureFrames <= 0) {
                        // Discard stale/aborted frame so ImageReader buffer queue never stalls
                        return@setOnImageAvailableListener
                    }
                    val rawFrame = extractFrameData(img, profile)
                    pendingCaptureFrames.add(rawFrame)
                    if (pendingCaptureFrames.size >= expectedCaptureFrames) {
                        val collected = mutableListOf<RawFrameData>()
                        while (collected.size < expectedCaptureFrames) {
                            val item = pendingCaptureFrames.poll() ?: break
                            collected.add(item)
                        }
                        captureDeferred?.complete(collected)
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Capture ImageReader callback error", t)
                    captureDeferred?.completeExceptionally(t)
                } finally {
                    try {
                        img?.close()
                    } catch (_: Throwable) {
                    }
                }
            }, backgroundHandler)
        }

        if (includeAnalysisStream) {
            val analysisSize = chooseAnalysisSize(profile)
            analysisImageReader = ImageReader.newInstance(
                analysisSize.width,
                analysisSize.height,
                ImageFormat.YUV_420_888,
                2
            ).apply {
                setOnImageAvailableListener({ reader ->
                    if (isStopping) return@setOnImageAvailableListener
                    var img: Image? = null
                    try {
                        img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                        processPreviewMeteringFrame(img, profile)
                    } catch (t: Throwable) {
                        Log.w(TAG, "Preview metering frame error", t)
                    } finally {
                        try {
                            img?.close()
                        } catch (_: Throwable) {
                        }
                    }
                }, backgroundHandler)
            }
        }

        val surfaces = listOfNotNull(
            previewSurface,
            analysisImageReader?.surface,
            rawImageReader?.surface
        )

        val session = openCaptureSession(device, surfaces, profile.physicalCameraId)
        captureSession = session

        val builder = buildZeroProcessingRequestBuilder(
            device = device,
            templateType = CameraDevice.TEMPLATE_PREVIEW,
            exposureNs = currentExposureNs,
            iso = currentIso,
            useMaxResPixelMode = false
        ).apply {
            previewSurface?.let { addTarget(it) }
            analysisImageReader?.surface?.let { addTarget(it) }
            runCatching {
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
        }
        previewRequestBuilder = builder
        session.setRepeatingRequest(builder.build(), previewCaptureCallback, backgroundHandler)
    }

    private fun chooseAnalysisSize(profile: SensorProfile): Size {
        val map = activeCharacteristics?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888) ?: return Size(320, 240)
        return yuvSizes
            .filter { it.width in 160..640 && it.height in 120..480 }
            .minByOrNull { it.width.toLong() * it.height.toLong() }
            ?: yuvSizes.minByOrNull { it.width.toLong() * it.height.toLong() }
            ?: Size(320, 240)
    }

    private fun allocateDirectSafe(byteCount: Int): ByteBuffer {
        return try {
            ByteBuffer.allocateDirect(byteCount).order(ByteOrder.LITTLE_ENDIAN)
        } catch (_: OutOfMemoryError) {
            System.gc()
            ByteBuffer.allocateDirect(byteCount).order(ByteOrder.LITTLE_ENDIAN)
        }
    }

    private fun extractFrameData(image: Image, profile: SensorProfile): RawFrameData {
        return if (image.format == ImageFormat.RAW_SENSOR) {
            val plane = image.planes[0]
            val rowStride = plane.rowStride
            val width = image.width
            val height = image.height
            val buffer: ByteBuffer = plane.buffer
            val rowBytesCount = width * 2
            val directBuf = allocateDirectSafe(height * rowBytesCount)
            directBuf.clear()

            if (rowStride == rowBytesCount && buffer.limit() >= height * rowBytesCount) {
                val dup = buffer.duplicate()
                dup.position(0)
                dup.limit(height * rowBytesCount)
                directBuf.put(dup)
            } else {
                val rowBytes = ByteArray(rowBytesCount)
                for (y in 0 until height) {
                    val rowPos = y * rowStride
                    if (rowPos + rowBytesCount > buffer.limit()) break
                    buffer.position(rowPos)
                    buffer.get(rowBytes, 0, rowBytesCount)
                    directBuf.put(rowBytes, 0, rowBytesCount)
                }
            }
            directBuf.rewind()
            RawFrameData(
                width = width,
                height = height,
                exposureTimeNs = currentExposureNs,
                iso = currentIso,
                bayerData = null,
                bayerDirectBuffer = directBuf,
                linearRgbFallback = null,
                cfaPattern = profile.cfaPattern,
                blackLevels = profile.blackLevelPattern,
                whiteLevel = profile.whiteLevel,
                timestampNs = image.timestamp
            )
        } else {
            val yuvPlanes = extractYuvPlanes(image)
            RawFrameData(
                width = image.width,
                height = image.height,
                exposureTimeNs = currentExposureNs,
                iso = currentIso,
                bayerData = null,
                yuvFallback = yuvPlanes,
                cfaPattern = profile.cfaPattern,
                blackLevels = profile.blackLevelPattern,
                whiteLevel = profile.whiteLevel,
                timestampNs = image.timestamp
            )
        }
    }

    private fun extractYuvPlanes(image: Image): YuvFramePlanes {
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        fun copyBuffer(buf: ByteBuffer): ByteArray {
            val dup = buf.duplicate()
            dup.rewind()
            val arr = ByteArray(dup.remaining())
            dup.get(arr)
            return arr
        }

        return YuvFramePlanes(
            yBytes = copyBuffer(yPlane.buffer),
            uBytes = copyBuffer(uPlane.buffer),
            vBytes = copyBuffer(vPlane.buffer),
            yRowStride = yPlane.rowStride,
            uvRowStride = uPlane.rowStride,
            uvPixelStride = uPlane.pixelStride
        )
    }

    private fun srgbToLinear(c: Float): Float {
        return if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
    }

    private val previewCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            if (isStopping) return

            val effResult = resolveEffectiveResult(result, activeProfile?.physicalCameraId)
            val focusDist = effResult.get(CaptureResult.LENS_FOCUS_DISTANCE)
            if (focusDist != null) {
                lastKnownFocusDistance = focusDist
            }

            val afState = effResult.get(CaptureResult.CONTROL_AF_STATE) ?: result.get(CaptureResult.CONTROL_AF_STATE)
            val afLabel = when {
                isManualFocusMode -> "MF"
                afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED -> "AF LOCK"
                afState == CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN ||
                    afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN -> "AF..."
                else -> "AF"
            }

            val afWaiter = focusLockDeferred
            if (afWaiter != null && !afWaiter.isCompleted) {
                if (afState == null ||
                    afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    afState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED ||
                    afState == CaptureResult.CONTROL_AF_STATE_INACTIVE
                ) {
                    afWaiter.complete(focusDist ?: lastKnownFocusDistance)
                }
            }

            val curTel = _telemetry.value
            var nextKelvin = curTel.awbKelvin
            var nextTint = curTel.awbTint
            if (!manualAwbOverride.isManual) {
                val neutral = effResult.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
                if (neutral != null && neutral.size >= 3) {
                    val r = neutral[0].toFloat().coerceAtLeast(0.1f)
                    val g = neutral[1].toFloat().coerceAtLeast(0.1f)
                    val b = neutral[2].toFloat().coerceAtLeast(0.1f)
                    val ratioRB = (b / r).coerceIn(0.35f, 3.0f)
                    nextKelvin = (2600f + ratioRB * 2600f).roundToInt().coerceIn(2400, 8500)
                    nextTint = (((g / ((r + b) * 0.5f)) - 1.0f) * 40f).roundToInt().coerceIn(-50, 50)
                }
            }

            val nextFocusDist = if (isManualFocusMode) manualFocusDiopters else (focusDist ?: curTel.focusDistanceDiopters)
            if (nextKelvin != curTel.awbKelvin ||
                nextTint != curTel.awbTint ||
                afLabel != curTel.afStateLabel ||
                kotlin.math.abs(nextFocusDist - curTel.focusDistanceDiopters) > 0.02f
            ) {
                _telemetry.value = curTel.copy(
                    awbKelvin = nextKelvin,
                    awbTint = nextTint,
                    focusDistanceDiopters = nextFocusDist,
                    afStateLabel = afLabel
                )
            }
        }
    }

    private fun processPreviewMeteringFrame(image: Image, profile: SensorProfile) {
        if (isCapturing || isStopping) return
        val now = System.currentTimeMillis()
        if (now - lastAeUpdateMs < 120L) return
        lastAeUpdateMs = now

        if (image.planes.size < 3) return
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yLimit = yBuf.limit()
        val uLimit = uBuf.limit()
        val vLimit = vBuf.limit()

        val w = image.width
        val h = image.height
        val yStride = yPlane.rowStride
        val uvStride = uPlane.rowStride
        val uvPixStride = uPlane.pixelStride

        val lumBins = FloatArray(32)
        val rBins = FloatArray(32)
        val gBins = FloatArray(32)
        val bBins = FloatArray(32)

        var sumY = 0.0
        var count = 0
        var clippedCount = 0
        var nonZeroMinBin = 31
        var nonZeroMaxBin = 0

        var y = 0
        while (y < h) {
            val yRow = y * yStride
            val uvRow = (y / 2) * uvStride
            var x = 0
            while (x < w) {
                val yIdx = yRow + x
                if (yIdx >= yLimit) break

                val yByte = yBuf.get(yIdx).toInt() and 0xFF
                val uvIdx = uvRow + (x / 2) * uvPixStride
                val uVal = if (uvIdx in 0 until uLimit) (uBuf.get(uvIdx).toInt() and 0xFF) - 128 else 0
                val vVal = if (uvIdx in 0 until vLimit) (vBuf.get(uvIdx).toInt() and 0xFF) - 128 else 0

                val r = (yByte + 1.402f * vVal).toInt().coerceIn(0, 255)
                val g = (yByte - 0.344136f * uVal - 0.714136f * vVal).toInt().coerceIn(0, 255)
                val b = (yByte + 1.772f * uVal).toInt().coerceIn(0, 255)

                val lBin = (yByte * 31) / 255
                lumBins[lBin] += 1f
                rBins[(r * 31) / 255] += 1f
                gBins[(g * 31) / 255] += 1f
                bBins[(b * 31) / 255] += 1f

                if (yByte >= 246) clippedCount++
                sumY += yByte / 255.0
                count++

                x += 2
            }
            y += 2
        }

        if (count == 0) return
        val maxVal = max(1f, lumBins.maxOrNull() ?: 1f)
        for (i in 0 until 32) {
            if (lumBins[i] > count * 0.004f) {
                if (i < nonZeroMinBin) nonZeroMinBin = i
                if (i > nonZeroMaxBin) nonZeroMaxBin = i
            }
            lumBins[i] /= maxVal
            rBins[i] /= maxVal
            gBins[i] /= maxVal
            bBins[i] /= maxVal
        }

        val meanY = (sumY / count).toFloat().coerceIn(0.01f, 0.99f)
        val clippedPct = (clippedCount.toFloat() / count.toFloat()) * 100f
        val estStops = ((nonZeroMaxBin - nonZeroMinBin).coerceAtLeast(1) / 31f) * 11.5f + 2.0f

        _histogram.value = LiveHistogramData(
            luminanceBins = lumBins,
            redBins = rBins,
            greenBins = gBins,
            blueBins = bBins,
            clippedHighlightPercent = clippedPct,
            dynamicRangeStops = estStops,
            averageLuminanceLinear = srgbToLinear(meanY)
        )

        val targetMidGray = (0.36f * 2.0f.pow(evBias * 0.45f)).coerceIn(0.10f, 0.72f)
        val ratio = (targetMidGray / meanY).coerceIn(0.65f, 1.55f)
        if (kotlin.math.abs(ratio - 1.0f) > 0.07f) {
            val dampedFactor = 1.0f + (ratio - 1.0f) * 0.38f
            var nextExp = (currentExposureNs * dampedFactor).toLong()
            var nextIso = currentIso

            val maxPreviewExpNs = min(profile.exposureTimeRangeNs.last, 50_000_000L)
            val minExpNs = profile.exposureTimeRangeNs.first

            if (nextExp > maxPreviewExpNs) {
                val overflow = nextExp.toFloat() / maxPreviewExpNs.toFloat()
                nextExp = maxPreviewExpNs
                nextIso = (nextIso * overflow).roundToInt()
                    .coerceIn(profile.sensitivityRangeIso.first, profile.sensitivityRangeIso.last)
            } else if (nextExp < minExpNs) {
                val underflow = nextExp.toFloat() / minExpNs.toFloat()
                nextExp = minExpNs
                nextIso = (nextIso * underflow).roundToInt()
                    .coerceIn(profile.sensitivityRangeIso.first, profile.sensitivityRangeIso.last)
            } else if (nextIso > profile.sensitivityRangeIso.first && nextExp < maxPreviewExpNs / 2) {
                nextIso = (nextIso * 0.85f).roundToInt().coerceAtLeast(profile.sensitivityRangeIso.first)
            }

            currentExposureNs = nextExp
            currentIso = nextIso

            val expSec = (currentExposureNs / 1_000_000_000.0).coerceAtLeast(1e-6)
            val logLum = (ln(meanY.toDouble() / (expSec * (currentIso / 100.0))) / ln(2.0)).toFloat()

            _telemetry.value = _telemetry.value.copy(
                currentExposureNs = currentExposureNs,
                currentIso = currentIso,
                ambientLuminanceLog2 = logLum
            )

            updateRepeatingPreviewExposure(currentExposureNs, currentIso)
        }
    }

    private fun updateRepeatingPreviewExposure(exposureNs: Long, iso: Int) {
        if (isStopping || isCapturing) return
        synchronized(requestLock) {
            if (isStopping || isCapturing) return
            val session = captureSession ?: return
            val builder = previewRequestBuilder ?: return
            try {
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs)
                builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                session.setRepeatingRequest(builder.build(), previewCaptureCallback, backgroundHandler)
            } catch (e: Exception) {
                Log.w(TAG, "Failed updating software AE repeating request", e)
            }
        }
    }

    /**
     * Constructs a CaptureRequest.Builder with ISP post-processing disabled:
     * - EDGE_MODE = OFF
     * - NOISE_REDUCTION_MODE = OFF
     * - TONEMAP_MODE = CONTRAST_CURVE (strict linear identity curve)
     * - CONTROL_AE_MODE = OFF
     * - COLOR_CORRECTION_MODE = TRANSFORM_MATRIX
     */
    private fun buildZeroProcessingRequestBuilder(
        device: CameraDevice,
        templateType: Int,
        exposureNs: Long,
        iso: Int,
        useMaxResPixelMode: Boolean,
        lockedFocusDistance: Float? = null
    ): CaptureRequest.Builder {
        val chars = activeCharacteristics
        return device.createCaptureRequest(templateType).apply {
            val edgeModes = chars?.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
            if (edgeModes == null || edgeModes.contains(CaptureRequest.EDGE_MODE_OFF)) {
                runCatching { set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF) }
            }

            val nrModes = chars?.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
            if (nrModes == null || nrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_OFF)) {
                runCatching { set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF) }
            }

            val tonemapModes = chars?.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
            if (tonemapModes == null || tonemapModes.contains(CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)) {
                runCatching {
                    set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
                    set(CaptureRequest.TONEMAP_CURVE, LINEAR_IDENTITY_TONEMAP)
                }
            }

            val aeModes = chars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)
            if (aeModes == null || aeModes.contains(CaptureRequest.CONTROL_AE_MODE_OFF)) {
                runCatching { set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF) }
            }

            runCatching {
                set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, colorSpaceTransform)
            }
            val lsModes = chars?.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)
            if (lsModes == null || lsModes.contains(CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)) {
                runCatching {
                    set(
                        CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
                        CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON
                    )
                }
            }
            runCatching {
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs)
                set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            }

            if (lockedFocusDistance != null) {
                val minFocus = chars?.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                val afModes = chars?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                if (minFocus > 0f && afModes != null && afModes.contains(CaptureRequest.CONTROL_AF_MODE_OFF)) {
                    runCatching {
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                        set(CaptureRequest.LENS_FOCUS_DISTANCE, lockedFocusDistance)
                    }
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && useMaxResPixelMode) {
                runCatching {
                    set(
                        CaptureRequest.SENSOR_PIXEL_MODE,
                        CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION
                    )
                }
            }
        }
    }

    private fun selectSupportedContinuousAfMode(): Int? {
        val afModes = activeCharacteristics?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: return null
        return when {
            afModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) ->
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            afModes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO) ->
                CaptureRequest.CONTROL_AF_MODE_AUTO
            else -> null
        }
    }

    fun setManualFocusDistance(diopters: Float) {
        val profile = activeProfile
        val maxDist = (profile?.minimumFocusDistance ?: 0f).let { if (it > 0f) it else 10f }
        val clamped = diopters.coerceIn(0f, maxDist)
        isManualFocusMode = true
        manualFocusDiopters = clamped
        lastKnownFocusDistance = clamped
        activeAfRegions = null

        _telemetry.value = _telemetry.value.copy(
            isManualFocus = true,
            focusDistanceDiopters = clamped,
            afStateLabel = "MF"
        )

        if (isStopping || isCapturing) return
        val afModes = activeCharacteristics?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        if (afModes == null || !afModes.contains(CaptureRequest.CONTROL_AF_MODE_OFF)) return

        synchronized(requestLock) {
            if (isStopping || isCapturing) return
            val session = captureSession ?: return
            val builder = previewRequestBuilder ?: return
            try {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, clamped)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                session.setRepeatingRequest(builder.build(), previewCaptureCallback, backgroundHandler)
            } catch (e: Exception) {
                Log.w(TAG, "Failed setting manual focus distance", e)
            }
        }
    }

    fun enableAutoFocus() {
        isManualFocusMode = false
        activeAfRegions = null
        _telemetry.value = _telemetry.value.copy(
            isManualFocus = false,
            afStateLabel = "AF"
        )
        if (isStopping || isCapturing) return
        val afMode = selectSupportedContinuousAfMode() ?: return
        synchronized(requestLock) {
            if (isStopping || isCapturing) return
            val session = captureSession ?: return
            val builder = previewRequestBuilder ?: return
            try {
                if ((activeProfile?.maxAfRegions ?: 0) > 0) {
                    runCatching { builder.set(CaptureRequest.CONTROL_AF_REGIONS, null) }
                }
                builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                session.capture(builder.build(), previewCaptureCallback, backgroundHandler)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                session.setRepeatingRequest(builder.build(), previewCaptureCallback, backgroundHandler)
            } catch (e: Exception) {
                Log.w(TAG, "Failed switching back to continuous AF", e)
            }
        }
    }

    /**
     * Locks autofocus before starting multi-exposure capture so lens position cannot drift mid-stack.
     * In Manual Focus mode, preserves the user's exact slider focus distance without running AF.
     */
    suspend fun lockFocusForCapture(): Float? = withContext(Dispatchers.Default) {
        isCapturing = true
        if (isManualFocusMode) {
            return@withContext manualFocusDiopters
        }
        val afMode = selectSupportedContinuousAfMode() ?: return@withContext lastKnownFocusDistance
        val waiter = CompletableDeferred<Float?>()
        focusLockDeferred = waiter

        val triggered = synchronized(requestLock) {
            val session = captureSession
            val builder = previewRequestBuilder
            if (session == null || builder == null || isStopping) {
                false
            } else {
                try {
                    activeAfRegions?.let { regions ->
                        if ((activeProfile?.maxAfRegions ?: 0) > 0) {
                            runCatching { builder.set(CaptureRequest.CONTROL_AF_REGIONS, regions) }
                        }
                    }
                    builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                    session.capture(builder.build(), previewCaptureCallback, backgroundHandler)
                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                    session.setRepeatingRequest(builder.build(), previewCaptureCallback, backgroundHandler)
                    true
                } catch (e: Exception) {
                    Log.w(TAG, "AF lock trigger failed", e)
                    false
                }
            }
        }
        if (!triggered) {
            focusLockDeferred = null
            return@withContext lastKnownFocusDistance
        }

        val focusDist = withTimeoutOrNull(650L) { waiter.await() }
        focusLockDeferred = null
        focusDist ?: lastKnownFocusDistance
    }

    /**
     * Restores continuous autofocus (or user's manual focus) and software AE on the live preview after capture finishes.
     */
    fun unlockFocusAfterCapture() {
        isCapturing = false
        focusLockDeferred = null
        if (isStopping) return
        synchronized(requestLock) {
            if (isStopping) return
            val session = captureSession ?: return
            val builder = previewRequestBuilder ?: return
            try {
                if (isManualFocusMode) {
                    val afModes = activeCharacteristics?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                    if (afModes != null && afModes.contains(CaptureRequest.CONTROL_AF_MODE_OFF)) {
                        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                        builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, manualFocusDiopters)
                        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                        session.setRepeatingRequest(builder.build(), previewCaptureCallback, backgroundHandler)
                    }
                } else {
                    val afMode = selectSupportedContinuousAfMode() ?: return
                    builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                    session.capture(builder.build(), previewCaptureCallback, backgroundHandler)
                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                    session.setRepeatingRequest(builder.build(), previewCaptureCallback, backgroundHandler)
                }
            } catch (e: Exception) {
                Log.w(TAG, "AF unlock failed", e)
            }
        }
    }

    private fun drainPendingRawImages() {
        expectedCaptureFrames = 0
        captureDeferred = null
        pendingCaptureFrames.clear()
        val reader = rawImageReader ?: return
        while (true) {
            val stale = runCatching { reader.acquireLatestImage() }.getOrNull() ?: break
            runCatching { stale.close() }
        }
    }

    suspend fun captureExposureBracket(lockedFocusDistance: Float? = null): List<RawFrameData> =
        withContext(Dispatchers.Default) {
            val device = cameraDevice ?: error("CameraDevice not open")
            val session = captureSession ?: error("CameraCaptureSession not active")
            val profile = activeProfile ?: error("SensorProfile missing")
            val rawSurface = rawImageReader?.surface ?: error("RAW ImageReader surface missing")

            val baseIso = currentIso.coerceIn(profile.sensitivityRangeIso.first, profile.sensitivityRangeIso.last)
            val baseExp = currentExposureNs.coerceIn(profile.exposureTimeRangeNs.first, profile.exposureTimeRangeNs.last)
            val hist = _histogram.value
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            val hasPlentyRam = !profile.isMaxResolutionMode || memInfo.availMem > 900L * 1024L * 1024L
            val highDynamicScene = hist.clippedHighlightPercent > 0.35f || hist.dynamicRangeStops > 9.0f

            // Asymmetric highlight-preserving bracket: reaches -4.5 to -5.8 EV into bright sky/windows
            val evMultipliers = if (highDynamicScene && hasPlentyRam) {
                listOf(0.018, 0.06, 0.20, 0.55, 1.0, 2.4)
            } else {
                listOf(0.045, 0.14, 0.45, 1.0, 2.4)
            }
            val exposuresNs = evMultipliers.map { factor ->
                (baseExp * factor).toLong().coerceIn(
                    profile.exposureTimeRangeNs.first,
                    min(profile.exposureTimeRangeNs.last, 400_000_000L)
                )
            }

            return@withContext try {
                captureBurstInternal(
                    device = device,
                    session = session,
                    profile = profile,
                    rawSurface = rawSurface,
                    exposuresNs = exposuresNs,
                    baseIso = baseIso,
                    baseExp = baseExp,
                    lockedFocusDistance = lockedFocusDistance
                )
            } catch (burstErr: Throwable) {
                Log.w(TAG, "captureBurst failed; draining & falling back to sequential capture", burstErr)
                drainPendingRawImages()
                // Sequential fallback guarantees reliable capture on virtual/limited HALs
                exposuresNs.map { expNs ->
                    captureSingleFrame(
                        exposureNs = expNs,
                        iso = baseIso,
                        profile = profile,
                        lockedFocusDistance = lockedFocusDistance
                    )
                }.sortedBy { it.exposureTimeNs }
            }
        }

    private suspend fun captureBurstInternal(
        device: CameraDevice,
        session: CameraCaptureSession,
        profile: SensorProfile,
        rawSurface: Surface,
        exposuresNs: List<Long>,
        baseIso: Int,
        baseExp: Long,
        lockedFocusDistance: Float?
    ): List<RawFrameData> {
        pendingCaptureFrames.clear()
        expectedCaptureFrames = exposuresNs.size
        val deferred = CompletableDeferred<List<RawFrameData>>()
        captureDeferred = deferred

        val requests = exposuresNs.map { expNs ->
            buildZeroProcessingRequestBuilder(
                device = device,
                templateType = CameraDevice.TEMPLATE_STILL_CAPTURE,
                exposureNs = expNs,
                iso = baseIso,
                useMaxResPixelMode = profile.isMaxResolutionMode,
                lockedFocusDistance = lockedFocusDistance
            ).apply {
                addTarget(rawSurface)
            }.build()
        }

        data class CaptureMetaRecord(
            val timestampNs: Long,
            val exposureNs: Long,
            val iso: Int,
            val dynBlack: FloatArray?,
            val neutral: FloatArray?,
            val lensShading: LensShadingGrid?
        )

        val metaRecords = mutableListOf<CaptureMetaRecord>()
        val burstDone = CompletableDeferred<Unit>()

        session.captureBurst(
            requests,
            object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    val effResult = resolveEffectiveResult(result, profile.physicalCameraId)
                    val ts = effResult.get(CaptureResult.SENSOR_TIMESTAMP)
                        ?: result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L
                    val actualExp = effResult.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                        ?: result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                        ?: request.get(CaptureRequest.SENSOR_EXPOSURE_TIME)
                        ?: baseExp
                    val actualIso = effResult.get(CaptureResult.SENSOR_SENSITIVITY)
                        ?: result.get(CaptureResult.SENSOR_SENSITIVITY)
                        ?: request.get(CaptureRequest.SENSOR_SENSITIVITY)
                        ?: baseIso
                    val dynBlack = effResult.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
                        ?: result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
                    val neutral = (effResult.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
                        ?: result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT))?.let { arr ->
                        FloatArray(arr.size) { i -> arr[i].toFloat() }
                    }
                    val lsGrid = extractLensShadingGrid(effResult) ?: extractLensShadingGrid(result)
                    synchronized(metaRecords) {
                        metaRecords.add(
                            CaptureMetaRecord(
                                timestampNs = ts,
                                exposureNs = actualExp,
                                iso = actualIso,
                                dynBlack = dynBlack,
                                neutral = neutral,
                                lensShading = lsGrid
                            )
                        )
                        if (metaRecords.size >= requests.size) {
                            burstDone.complete(Unit)
                        }
                    }
                }

                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure
                ) {
                    val err = RuntimeException("Capture failure reason=${failure.reason}")
                    burstDone.completeExceptionally(err)
                    deferred.completeExceptionally(err)
                }

                override fun onCaptureSequenceAborted(session: CameraCaptureSession, sequenceId: Int) {
                    val err = RuntimeException("Capture burst aborted ($sequenceId)")
                    burstDone.completeExceptionally(err)
                    deferred.completeExceptionally(err)
                }
            },
            backgroundHandler
        )

        val frames = try {
            withTimeout(14_000L) {
                val f = deferred.await()
                burstDone.await()
                f
            }
        } finally {
            expectedCaptureFrames = 0
            captureDeferred = null
        }

        val usedMeta = BooleanArray(metaRecords.size)
        return frames.mapIndexed { idx, frame ->
            val tsMatchIdx = if (frame.timestampNs > 0L) {
                metaRecords.indexOfFirst { it.timestampNs == frame.timestampNs }
            } else -1
            val metaIdx = when {
                tsMatchIdx in metaRecords.indices && !usedMeta[tsMatchIdx] -> tsMatchIdx
                idx in metaRecords.indices && !usedMeta[idx] -> idx
                else -> usedMeta.indexOfFirst { !it }
            }
            val meta = if (metaIdx in metaRecords.indices) {
                usedMeta[metaIdx] = true
                metaRecords[metaIdx]
            } else null

            frame.copy(
                exposureTimeNs = meta?.exposureNs ?: exposuresNs.getOrElse(idx) { baseExp },
                iso = meta?.iso ?: baseIso,
                dynamicBlackLevels = meta?.dynBlack,
                neutralPoint = meta?.neutral,
                lensShadingGrid = meta?.lensShading
            )
        }.sortedBy { it.exposureTimeNs }
    }

    suspend fun captureSingleWithOptionalHighlightRecovery(
        lockedFocusDistance: Float? = null
    ): Pair<RawFrameData, RawFrameData?> =
        withContext(Dispatchers.Default) {
            val profile = activeProfile ?: error("SensorProfile missing")
            val baseFrame = captureSingleFrame(
                exposureNs = currentExposureNs,
                iso = currentIso,
                profile = profile,
                lockedFocusDistance = lockedFocusDistance
            )

            val clippedRatio = computeClippedRatio(baseFrame)
            if (clippedRatio > 0.003f) {
                val recoveryExp = (baseFrame.exposureTimeNs / 6L).coerceIn(
                    profile.exposureTimeRangeNs.first,
                    profile.exposureTimeRangeNs.last
                )
                val recoveryFrame = captureSingleFrame(
                    exposureNs = recoveryExp,
                    iso = baseFrame.iso,
                    profile = profile,
                    lockedFocusDistance = lockedFocusDistance
                )
                baseFrame to recoveryFrame
            } else {
                baseFrame to null
            }
        }

    private suspend fun captureSingleFrame(
        exposureNs: Long,
        iso: Int,
        profile: SensorProfile,
        lockedFocusDistance: Float? = null
    ): RawFrameData {
        val device = cameraDevice ?: error("CameraDevice not open")
        val session = captureSession ?: error("CameraCaptureSession not active")
        val rawSurface = rawImageReader?.surface ?: error("RAW ImageReader surface missing")

        pendingCaptureFrames.clear()
        expectedCaptureFrames = 1
        val deferred = CompletableDeferred<List<RawFrameData>>()
        captureDeferred = deferred

        val req = buildZeroProcessingRequestBuilder(
            device = device,
            templateType = CameraDevice.TEMPLATE_STILL_CAPTURE,
            exposureNs = exposureNs,
            iso = iso,
            useMaxResPixelMode = profile.isMaxResolutionMode,
            lockedFocusDistance = lockedFocusDistance
        ).apply {
            addTarget(rawSurface)
        }.build()

        val resultDeferred = CompletableDeferred<TotalCaptureResult>()
        session.capture(
            req,
            object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    resultDeferred.complete(result)
                }

                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure
                ) {
                    val err = RuntimeException("Single capture failed: ${failure.reason}")
                    resultDeferred.completeExceptionally(err)
                    deferred.completeExceptionally(err)
                }

                override fun onCaptureSequenceAborted(session: CameraCaptureSession, sequenceId: Int) {
                    val err = RuntimeException("Single capture aborted ($sequenceId)")
                    resultDeferred.completeExceptionally(err)
                    deferred.completeExceptionally(err)
                }
            },
            backgroundHandler
        )

        val (frame, res) = try {
            withTimeout(8_000L) {
                deferred.await().first() to resultDeferred.await()
            }
        } finally {
            expectedCaptureFrames = 0
            captureDeferred = null
        }
        val effRes = resolveEffectiveResult(res, profile.physicalCameraId)
        return frame.copy(
            exposureTimeNs = effRes.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                ?: res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: exposureNs,
            iso = effRes.get(CaptureResult.SENSOR_SENSITIVITY)
                ?: res.get(CaptureResult.SENSOR_SENSITIVITY) ?: iso,
            dynamicBlackLevels = effRes.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
                ?: res.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL),
            neutralPoint = (effRes.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
                ?: res.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT))?.let { arr ->
                FloatArray(arr.size) { i -> arr[i].toFloat() }
            },
            lensShadingGrid = extractLensShadingGrid(effRes) ?: extractLensShadingGrid(res)
        )
    }

    private fun resolveEffectiveResult(result: TotalCaptureResult, physicalCameraId: String?): CaptureResult {
        if (physicalCameraId == null) return result
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            result.physicalCameraTotalResults[physicalCameraId]?.let { return it }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            @Suppress("DEPRECATION")
            result.physicalCameraResults[physicalCameraId]?.let { return it }
        }
        return result
    }

    private fun extractLensShadingGrid(result: CaptureResult): LensShadingGrid? {
        val map = result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP) ?: return null
        val cols = map.columnCount
        val rows = map.rowCount
        if (cols <= 0 || rows <= 0) return null
        val gains = FloatArray(cols * rows * 4)
        map.copyGainFactors(gains, 0)
        return LensShadingGrid(cols, rows, gains)
    }

    private fun computeClippedRatio(frame: RawFrameData): Float {
        val bayer = frame.bayerData
        if (bayer != null) {
            val white = frame.whiteLevel
            val black = frame.blackLevels.average().toFloat()
            val clipLevel = black + (white - black) * 0.96f
            var clipped = 0
            var total = 0
            var i = 0
            val step = 16
            while (i < bayer.size) {
                val sample = (bayer[i].toInt() and 0xFFFF).toFloat()
                if (sample >= clipLevel) clipped++
                total++
                i += step
            }
            return if (total > 0) clipped.toFloat() / total.toFloat() else 0f
        }
        val bayerBuf = frame.bayerDirectBuffer
        if (bayerBuf != null) {
            val white = frame.whiteLevel
            val black = frame.blackLevels.average().toFloat()
            val clipLevel = black + (white - black) * 0.96f
            val sb = bayerBuf.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val cap = sb.capacity()
            var clipped = 0
            var total = 0
            var i = 0
            val step = 16
            while (i < cap) {
                val sample = (sb.get(i).toInt() and 0xFFFF).toFloat()
                if (sample >= clipLevel) clipped++
                total++
                i += step
            }
            return if (total > 0) clipped.toFloat() / total.toFloat() else 0f
        }
        val yuv = frame.yuvFallback
        if (yuv != null) {
            val yBytes = yuv.yBytes
            var clipped = 0
            var total = 0
            var i = 0
            while (i < yBytes.size) {
                if ((yBytes[i].toInt() and 0xFF) >= 246) clipped++
                total++
                i += 16
            }
            return if (total > 0) clipped.toFloat() / total.toFloat() else 0f
        }
        val rgb = frame.linearRgbFallback ?: return 0f
        var clipped = 0
        var total = 0
        var i = 0
        while (i + 2 < rgb.size) {
            if (rgb[i] >= 0.95f || rgb[i + 1] >= 0.95f || rgb[i + 2] >= 0.95f) clipped++
            total++
            i += 24
        }
        return if (total > 0) clipped.toFloat() / total.toFloat() else 0f
    }

    suspend fun captureSingleFrameForCalibration(lockedFocusDistance: Float? = null): RawFrameData =
        withContext(Dispatchers.Default) {
            val profile = activeProfile ?: error("SensorProfile missing")
            captureSingleFrame(
                exposureNs = currentExposureNs,
                iso = currentIso,
                profile = profile,
                lockedFocusDistance = lockedFocusDistance
            )
        }

    fun triggerTapToFocus(normalizedX: Float, normalizedY: Float) {
        if (isStopping || isCapturing) return
        val profile = activeProfile ?: return
        val afModes = activeCharacteristics?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: return
        val tapAfMode = when {
            afModes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO) -> CaptureRequest.CONTROL_AF_MODE_AUTO
            afModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            else -> return
        }

        isManualFocusMode = false
        val meteringRect = if (profile.maxAfRegions > 0) {
            computeAfMeteringRectangle(
                normalizedX = normalizedX,
                normalizedY = normalizedY,
                sensorOrientation = profile.sensorOrientation,
                isFrontFacing = profile.isFrontFacing,
                activeWidth = profile.activeArrayWidth,
                activeHeight = profile.activeArrayHeight
            )
        } else null
        activeAfRegions = meteringRect?.let { arrayOf(it) }

        _telemetry.value = _telemetry.value.copy(
            isManualFocus = false,
            afStateLabel = "AF..."
        )

        synchronized(requestLock) {
            if (isStopping || isCapturing) return
            val session = captureSession ?: return
            val builder = previewRequestBuilder ?: return
            try {
                activeAfRegions?.let { regions ->
                    runCatching { builder.set(CaptureRequest.CONTROL_AF_REGIONS, regions) }
                }
                builder.set(CaptureRequest.CONTROL_AF_MODE, tapAfMode)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                session.capture(builder.build(), previewCaptureCallback, backgroundHandler)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                session.capture(builder.build(), previewCaptureCallback, backgroundHandler)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                session.setRepeatingRequest(builder.build(), previewCaptureCallback, backgroundHandler)
            } catch (e: Exception) {
                Log.w(TAG, "Tap-to-focus trigger failed", e)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun openCameraDevice(cameraId: String): CameraDevice =
        suspendCancellableCoroutine { cont ->
            cameraManager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (cont.isActive) {
                            cont.resume(camera)
                        } else {
                            runCatching { camera.close() }
                        }
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        runCatching { camera.close() }
                        if (cameraDevice === camera) cameraDevice = null
                        _telemetry.value = _telemetry.value.copy(cameraReady = false)
                        if (cont.isActive) cont.resumeWithException(IllegalStateException("Camera disconnected"))
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        runCatching { camera.close() }
                        if (cameraDevice === camera) cameraDevice = null
                        _telemetry.value = _telemetry.value.copy(
                            cameraReady = false,
                            errorMessage = "Camera device error ($error)"
                        )
                        if (cont.isActive) cont.resumeWithException(IllegalStateException("Camera error $error"))
                    }
                },
                backgroundHandler
            )
        }

    private suspend fun openCaptureSession(
        device: CameraDevice,
        surfaces: List<Surface>,
        physicalCameraId: String? = null
    ): CameraCaptureSession = suspendCancellableCoroutine { cont ->
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (cont.isActive) {
                    cont.resume(session)
                } else {
                    runCatching { session.close() }
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                if (cont.isActive) cont.resumeWithException(IllegalStateException("Session configuration failed"))
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val configs = surfaces.map { surface ->
                OutputConfiguration(surface).apply {
                    if (physicalCameraId != null) {
                        setPhysicalCameraId(physicalCameraId)
                    }
                }
            }
            val handlerExecutor = Executor { runnable ->
                val handler = backgroundHandler
                if (handler == null || isStopping || !handler.post(runnable)) {
                    runnable.run()
                }
            }
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                configs,
                handlerExecutor,
                callback
            )
            device.createCaptureSession(sessionConfig)
        } else {
            @Suppress("DEPRECATION")
            device.createCaptureSession(surfaces, callback, backgroundHandler)
        }
    }

    suspend fun stopCamera() {
        lifecycleMutex.withLock {
            stopCameraInternal()
        }
    }

    private fun stopCameraInternal() {
        isStopping = true
        activeSurfaceTexture = null
        try {
            runCatching { captureSession?.stopRepeating() }
            runCatching { captureSession?.close() }
            captureSession = null
            runCatching { cameraDevice?.close() }
            cameraDevice = null
            runCatching { rawImageReader?.close() }
            rawImageReader = null
            runCatching { analysisImageReader?.close() }
            analysisImageReader = null
            runCatching { previewSurface?.release() }
            previewSurface = null
            previewRequestBuilder = null
            _telemetry.value = _telemetry.value.copy(cameraReady = false)
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping camera", e)
        } finally {
            stopBackgroundThread()
        }
    }

    private fun startBackgroundThread() {
        if (backgroundThread != null) return
        backgroundThread = HandlerThread("LumenRawCameraThread").apply { start() }
        backgroundHandler = Handler(backgroundThread!!.looper)
    }

    private fun stopBackgroundThread() {
        val thread = backgroundThread
        backgroundThread = null
        backgroundHandler = null
        thread?.quitSafely()
        try {
            thread?.join(500)
        } catch (_: InterruptedException) {
        }
    }
}
