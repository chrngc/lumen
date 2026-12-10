package com.example.camera

import android.util.Size
import java.nio.ByteBuffer

enum class ColorFilterArrangement {
    RGGB,
    GRBG,
    GBRG,
    BGGR
}

data class CameraLensOption(
    val id: String,
    val openCameraId: String,
    val physicalCameraId: String?,
    val characteristicsCameraId: String,
    val label: String,
    val focalLengthMm: Float,
    val eq35mmFocalLength: Float,
    val isFrontFacing: Boolean,
    val supportsRaw: Boolean,
    val isDefaultMain: Boolean = false
)

data class SensorProfile(
    val cameraId: String,
    val openCameraId: String = cameraId,
    val physicalCameraId: String? = null,
    val isRawSupported: Boolean,
    val isMaxResolutionMode: Boolean,
    val captureSize: Size,
    val previewSize: Size,
    val sensorOrientation: Int,
    val isFrontFacing: Boolean = false,
    val cfaPattern: ColorFilterArrangement,
    val blackLevelPattern: FloatArray, // 4 CFA channel black levels
    val whiteLevel: Float,
    val exposureTimeRangeNs: LongRange,
    val sensitivityRangeIso: IntRange,
    val calibrationTransform1: FloatArray, // 3x3 row-major
    val colorTransform1: FloatArray,       // 3x3 row-major
    val forwardMatrix1: FloatArray,        // 3x3 row-major
    val minimumFocusDistance: Float = 0f,  // Diopters (0 = fixed/infinity, >0 = macro max)
    val maxAfRegions: Int = 0,
    val activeArrayWidth: Int = 0,
    val activeArrayHeight: Int = 0
) {
    val megapixels: Double
        get() = (captureSize.width.toLong() * captureSize.height.toLong()) / 1_000_000.0
}

class YuvFramePlanes(
    val yBytes: ByteArray,
    val uBytes: ByteArray,
    val vBytes: ByteArray,
    val yRowStride: Int,
    val uvRowStride: Int,
    val uvPixelStride: Int
)

class LensShadingGrid(
    val cols: Int,
    val rows: Int,
    val gains: FloatArray // Packed row-major [R, Geven, Godd, B] * cols * rows
) {
    fun sampleRgb(nx: Float, ny: Float, outRgb: FloatArray) {
        if (cols <= 0 || rows <= 0 || gains.size < cols * rows * 4) {
            outRgb[0] = 1f; outRgb[1] = 1f; outRgb[2] = 1f
            return
        }
        val fx = nx.coerceIn(0f, 1f) * (cols - 1)
        val fy = ny.coerceIn(0f, 1f) * (rows - 1)
        val c0 = fx.toInt().coerceIn(0, cols - 1)
        val r0 = fy.toInt().coerceIn(0, rows - 1)
        val c1 = (c0 + 1).coerceAtMost(cols - 1)
        val r1 = (r0 + 1).coerceAtMost(rows - 1)
        val tc = fx - c0
        val tr = fy - r0

        val w00 = (1f - tc) * (1f - tr)
        val w10 = tc * (1f - tr)
        val w01 = (1f - tc) * tr
        val w11 = tc * tr

        val i00 = (r0 * cols + c0) * 4
        val i10 = (r0 * cols + c1) * 4
        val i01 = (r1 * cols + c0) * 4
        val i11 = (r1 * cols + c1) * 4

        outRgb[0] = gains[i00] * w00 + gains[i10] * w10 + gains[i01] * w01 + gains[i11] * w11
        val g00 = 0.5f * (gains[i00 + 1] + gains[i00 + 2])
        val g10 = 0.5f * (gains[i10 + 1] + gains[i10 + 2])
        val g01 = 0.5f * (gains[i01 + 1] + gains[i01 + 2])
        val g11 = 0.5f * (gains[i11 + 1] + gains[i11 + 2])
        outRgb[1] = g00 * w00 + g10 * w10 + g01 * w01 + g11 * w11
        outRgb[2] = gains[i00 + 3] * w00 + gains[i10 + 3] * w10 + gains[i01 + 3] * w01 + gains[i11 + 3] * w11
    }
}

data class RawFrameData(
    val width: Int,
    val height: Int,
    val exposureTimeNs: Long,
    val iso: Int,
    val bayerData: ShortArray? = null,         // 16-bit RAW_SENSOR Bayer samples (in-heap / tests)
    val bayerDirectBuffer: ByteBuffer? = null, // Native-heap little-endian 16-bit Bayer samples for full-res bursts
    val yuvFallback: YuvFramePlanes? = null,   // Compact YUV planes (~1.5 bytes/px) when hardware lacks RAW_SENSOR
    val linearRgbFallback: FloatArray? = null, // Optional direct RGB buffer (used in unit tests)
    val cfaPattern: ColorFilterArrangement,
    val blackLevels: FloatArray,
    val whiteLevel: Float,
    val dynamicBlackLevels: FloatArray? = null,
    val neutralPoint: FloatArray? = null,
    val lensShadingGrid: LensShadingGrid? = null,
    val timestampNs: Long = 0L
)

data class FrameAlignmentOffset(
    val dx: Int = 0,
    val dy: Int = 0
)

data class LiveHistogramData(
    val luminanceBins: FloatArray = FloatArray(32),
    val redBins: FloatArray = FloatArray(32),
    val greenBins: FloatArray = FloatArray(32),
    val blueBins: FloatArray = FloatArray(32),
    val clippedHighlightPercent: Float = 0f,
    val dynamicRangeStops: Float = 0f,
    val averageLuminanceLinear: Float = 0.18f
)

data class AwbCalibrationResult(
    val gainR: Float,
    val gainG: Float,
    val gainB: Float,
    val kelvin: Int,
    val tint: Int,
    val cameraToLinearSrgbMatrix: FloatArray // 3x3 row-major combined sensor matrix
)

data class AwbManualOverride(
    val isManual: Boolean = false,
    val temperatureOffsetKelvin: Int = 0, // -1500K to +1500K fine-tune
    val tintOffset: Int = 0               // -50 to +50 fine-tune
)

data class ViewfinderTelemetry(
    val cameraReady: Boolean = false,
    val sensorProfile: SensorProfile? = null,
    val currentExposureNs: Long = 10_000_000L,
    val currentIso: Int = 100,
    val evBias: Float = 0f,
    val ambientLuminanceLog2: Float = 0f,
    val awbKelvin: Int = 5200,
    val awbTint: Int = 0,
    val isManualFocus: Boolean = false,
    val focusDistanceDiopters: Float = 0f,
    val minimumFocusDistance: Float = 0f,
    val afStateLabel: String = "AF",
    val cacheHitAvailable: Boolean = false,
    val availableLenses: List<CameraLensOption> = emptyList(),
    val selectedLensId: String? = null,
    val errorMessage: String? = null
)

data class BackgroundProcessingState(
    val pendingCount: Int = 0,
    val activeStepLabel: String? = null,
    val activeProgress: Float = 0f,
    val lastCompletedPhotoId: String? = null,
    val lastCompletedLabel: String? = null
)

sealed interface CaptureStatus {
    data object Idle : CaptureStatus
    data class Capturing(val stepLabel: String, val progress: Float) : CaptureStatus
    data class Completed(val photoId: String, val usedSmartCache: Boolean, val usedHighlightRecovery: Boolean) : CaptureStatus
    data class Error(val message: String) : CaptureStatus
}
