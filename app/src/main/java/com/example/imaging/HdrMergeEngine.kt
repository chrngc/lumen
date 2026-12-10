package com.example.imaging

import android.graphics.Bitmap
import android.graphics.Gainmap
import android.os.Build
import androidx.annotation.RequiresApi
import com.example.camera.AwbCalibrationResult
import com.example.camera.AwbManualOverride
import com.example.camera.FrameAlignmentOffset
import com.example.camera.RawFrameData
import com.example.camera.SensorProfile
import com.example.data.WhiteCalibrationProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Piecewise empirical brightness and color-shift response curve derived from
 * multi-exposure spatial reference point tracking.
 */
data class PiecewiseResponseCurve(
    val knotInputs: FloatArray, // Normalized sensor levels [0.0 .. 1.0]
    val knotR: FloatArray,      // Empirical radiance correction multipliers for R
    val knotG: FloatArray,      // Empirical radiance correction multipliers for G
    val knotB: FloatArray,      // Empirical radiance correction multipliers for B
    val detectedClipThreshold: Float,
    val dynamicRangeStops: Float
) {
    fun evaluateR(x: Float): Float = evalPiecewise(knotInputs, knotR, x)
    fun evaluateG(x: Float): Float = evalPiecewise(knotInputs, knotG, x)
    fun evaluateB(x: Float): Float = evalPiecewise(knotInputs, knotB, x)

    fun buildChannelLut(channel: Int, size: Int = 4096): FloatArray {
        val ys = when (channel) {
            0 -> knotR
            1 -> knotG
            else -> knotB
        }
        val denom = (size - 1).toFloat()
        return FloatArray(size) { i ->
            evalPiecewise(knotInputs, ys, i / denom)
        }
    }

    private fun evalPiecewise(xs: FloatArray, ys: FloatArray, x: Float): Float {
        if (xs.isEmpty() || ys.isEmpty()) return x
        val v = x.coerceIn(0f, 1.5f)
        if (v <= xs[0]) return v * (ys[0] / max(1e-5f, xs[0]))
        for (i in 0 until xs.size - 1) {
            if (v <= xs[i + 1]) {
                val span = max(1e-6f, xs[i + 1] - xs[i])
                val t = (v - xs[i]) / span
                return ys[i] + t * (ys[i + 1] - ys[i])
            }
        }
        val last = xs.size - 1
        return ys[last] * (v / max(1e-5f, xs[last]))
    }

    fun serialize(): String {
        val sb = StringBuilder()
        sb.append(detectedClipThreshold).append('|')
        sb.append(dynamicRangeStops).append('|')
        sb.append(knotInputs.joinToString(",")).append('|')
        sb.append(knotR.joinToString(",")).append('|')
        sb.append(knotG.joinToString(",")).append('|')
        sb.append(knotB.joinToString(","))
        return sb.toString()
    }

    companion object {
        val DEFAULT_LINEAR = PiecewiseResponseCurve(
            knotInputs = floatArrayOf(0.01f, 0.05f, 0.15f, 0.35f, 0.65f, 0.90f, 0.96f),
            knotR = floatArrayOf(0.01f, 0.05f, 0.15f, 0.35f, 0.65f, 0.90f, 0.96f),
            knotG = floatArrayOf(0.01f, 0.05f, 0.15f, 0.35f, 0.65f, 0.90f, 0.96f),
            knotB = floatArrayOf(0.01f, 0.05f, 0.15f, 0.35f, 0.65f, 0.90f, 0.96f),
            detectedClipThreshold = 0.95f,
            dynamicRangeStops = 11.2f
        )

        fun deserialize(encoded: String): PiecewiseResponseCurve {
            return try {
                val parts = encoded.split('|')
                if (parts.size != 6) return DEFAULT_LINEAR
                val clip = parts[0].toFloat()
                val dr = parts[1].toFloat()
                val xs = parts[2].split(',').map { it.toFloat() }.toFloatArray()
                val rs = parts[3].split(',').map { it.toFloat() }.toFloatArray()
                val gs = parts[4].split(',').map { it.toFloat() }.toFloatArray()
                val bs = parts[5].split(',').map { it.toFloat() }.toFloatArray()
                PiecewiseResponseCurve(xs, rs, gs, bs, clip, dr)
            } catch (_: Exception) {
                DEFAULT_LINEAR
            }
        }
    }
}

data class HdrMergeOutput(
    val fullWidth: Int,
    val fullHeight: Int,
    val bundleWidth: Int,
    val bundleHeight: Int,
    val bundleLinearSrgb: FloatArray, // Interleaved scene-referred linear sRGB (AWB + matrix applied)
    val previewBitmap: Bitmap,        // Full physical sensor resolution Bitmap ready for JPEG export
    val responseCurve: PiecewiseResponseCurve,
    val awbResult: AwbCalibrationResult,
    val baseExposureNs: Long,
    val baseIso: Int,
    val ambientLuminanceLog2: Float,
    val isOriented: Boolean = false,
    val adaptiveCurve: AdaptiveToneCurve? = null
)

/**
 * Custom Reference-Point Multi-Exposure HDR & True-to-Life Proportional Tone Mapping Engine.
 * Uses precomputed 4096/8192 LUTs, parallel multi-core strip workers, and highlight color
 * reconstruction to prevent Bayer magenta clipping while preserving true-to-life tonal proportions.
 */
object HdrMergeEngine {

    private val CURVE_KNOTS = floatArrayOf(0.01f, 0.05f, 0.15f, 0.35f, 0.65f, 0.90f, 0.96f)
    private const val CURVE_LUT_SIZE = 4096
    private const val CURVE_LUT_MAX = 4095f

    private const val TONE_KNEE = 0.55f
    private const val TONE_HEADROOM = 1.0f - TONE_KNEE
    private const val TONE_LOG_A = 11.5f
    private const val TONE_MAX_EXCESS = 18.0f
    private val TONE_INV_NORM = 1.0f / ln(1.0f + TONE_LOG_A * TONE_MAX_EXCESS)

    private const val SRGB_LUT_SIZE = 8192
    private const val SRGB_LUT_MAX = 8191f
    private val SRGB_OETF_BYTE_LUT: IntArray by lazy {
        IntArray(SRGB_LUT_SIZE) { idx ->
            val c = (idx / SRGB_LUT_MAX).coerceIn(0f, 1f)
            val srgb = if (c <= 0.0031308f) {
                12.92f * c
            } else {
                1.055f * c.pow(1f / 2.4f) - 0.055f
            }
            (srgb * 255f + 0.5f).toInt().coerceIn(0, 255)
        }
    }

    private val SRGB_BYTE_TO_LINEAR_LUT: FloatArray by lazy {
        FloatArray(256) { b ->
            val v = b / 255.0f
            if (v <= 0.04045f) {
                v / 12.92f
            } else {
                ((v + 0.055f) / 1.055f).pow(2.4f)
            }
        }
    }

    private const val GAINMAP_EPSILON = 0.015625f // 1/64 per Android Ultra HDR spec

    /**
     * Tracks spatial reference patches across all captured exposure frames, detects the exact
     * channel saturation threshold, builds the empirical piecewise brightness & color-shift curve,
     * and merges the stack in parallel across CPU cores into full-resolution true-to-life output.
     */
    suspend fun mergeFullExposureBracket(
        frames: List<RawFrameData>,
        sensorProfile: SensorProfile?,
        manualAwbOverride: AwbManualOverride = AwbManualOverride(),
        whiteCalibration: WhiteCalibrationProfile = WhiteCalibrationProfile(),
        sensorOrientation: Int = sensorProfile?.sensorOrientation ?: 0,
        onProgress: (String, Float) -> Unit = { _, _ -> }
    ): HdrMergeOutput = coroutineScope {
        require(frames.isNotEmpty()) { "At least one frame is required for HDR merge" }
        val sortedFrames = frames.sortedBy { it.exposureTimeNs }
        val midIdx = sortedFrames.size / 2
        val baseFrame = sortedFrames[midIdx]
        val w = baseFrame.width
        val h = baseFrame.height

        onProgress("Aligning exposure stack", 0.16f)
        val alignments = ImageAlignmentEngine.computeStackAlignments(sortedFrames, midIdx)

        onProgress("Tracking aligned reference grid", 0.30f)
        val patchGridPerFrame = sortedFrames.mapIndexed { idx, frame ->
            ColorCalibrationEngine.extractReferencePatchesFromFrame(
                frame = frame,
                alignment = alignments[idx]
            )
        }

        val responseCurve = buildEmpiricalResponseCurve(sortedFrames, patchGridPerFrame)

        onProgress("Calibrating physical AWB & color matrix", 0.44f)
        val midPatches = patchGridPerFrame[midIdx]
        val awb = ColorCalibrationEngine.calibrateFromReferencePatches(
            patchesRgb = midPatches,
            sensorProfile = sensorProfile,
            hardwareNeutralPoint = baseFrame.neutralPoint,
            manualOverride = manualAwbOverride
        )

        onProgress("Merging HDR linear radiance stack", 0.58f)
        val refExposureNs = baseFrame.exposureTimeNs.toDouble().coerceAtLeast(1.0)
        val invRelExposures = FloatArray(sortedFrames.size) { idx ->
            (refExposureNs / sortedFrames[idx].exposureTimeNs.toDouble().coerceAtLeast(1.0)).toFloat()
        }
        // SNR factor favors clean longer exposures below saturation without amplifying dark-frame noise
        val snrScales = FloatArray(sortedFrames.size) { idx ->
            (sortedFrames[idx].exposureTimeNs.toDouble() / refExposureNs).pow(0.45).toFloat().coerceIn(0.2f, 2.5f)
        }

        val rotDeg = ((sensorOrientation % 360) + 360) % 360
        val outFullW = if (rotDeg == 90 || rotDeg == 270) h else w
        val outFullH = if (rotDeg == 90 || rotDeg == 270) w else h

        val maxBundleLongEdge = 1920
        val downScale = max(1, (max(w, h) + maxBundleLongEdge - 1) / maxBundleLongEdge)
        val rawBundleW = max(1, w / downScale)
        val rawBundleH = max(1, h / downScale)
        val bundleOutW = if (rotDeg == 90 || rotDeg == 270) rawBundleH else rawBundleW
        val bundleOutH = if (rotDeg == 90 || rotDeg == 270) rawBundleW else rawBundleH
        val bundleLinearSrgb = FloatArray(bundleOutW * bundleOutH * 3)

        val fullBitmap = createBitmapSafe(outFullW, outFullH)
        val stripHeight = 64

        val lutR = responseCurve.buildChannelLut(0, CURVE_LUT_SIZE)
        val lutG = responseCurve.buildChannelLut(1, CURVE_LUT_SIZE)
        val lutB = responseCurve.buildChannelLut(2, CURVE_LUT_SIZE)
        val srgbLut = SRGB_OETF_BYTE_LUT

        val clipThresh = responseCurve.detectedClipThreshold
        val wcR = if (whiteCalibration.isCalibrated) whiteCalibration.corrR else 1f
        val wcG = if (whiteCalibration.isCalibrated) whiteCalibration.corrG else 1f
        val wcB = if (whiteCalibration.isCalibrated) whiteCalibration.corrB else 1f
        val m = awb.cameraToLinearSrgbMatrix
        val m0 = m[0] * wcR; val m1 = m[1] * wcR; val m2 = m[2] * wcR
        val m3 = m[3] * wcG; val m4 = m[4] * wcG; val m5 = m[5] * wcG
        val m6 = m[6] * wcB; val m7 = m[7] * wcB; val m8 = m[8] * wcB
        val gainR = awb.gainR
        val gainG = awb.gainG
        val gainB = awb.gainB

        val totalStrips = (h + stripHeight - 1) / stripHeight
        val workers = Runtime.getRuntime().availableProcessors().coerceIn(2, 6).coerceAtMost(max(1, totalStrips))
        val completedStrips = java.util.concurrent.atomic.AtomicInteger(0)
        val combinedMatrix = floatArrayOf(m0, m1, m2, m3, m4, m5, m6, m7, m8)
        val adaptiveCurve = AdaptiveToneMapper.fitFromAlignedRawStack(
            sortedFrames = sortedFrames,
            alignments = alignments,
            responseCurve = responseCurve,
            lutR = lutR,
            lutG = lutG,
            lutB = lutB,
            invRelExposures = invRelExposures,
            snrScales = snrScales,
            clipThresh = clipThresh,
            awb = awb,
            combinedMatrix = combinedMatrix
        )

        val jobs = (0 until workers).map { workerId ->
            async(Dispatchers.Default) {
                val demosaicStripBuffers = Array(sortedFrames.size) { FloatArray(w * stripHeight * 3) }
                val stripArgb = IntArray(w * stripHeight)
                val scratchShorts = ShortArray((stripHeight + 8) * w)
                val frameCount = sortedFrames.size
                val lsGrid = baseFrame.lensShadingGrid
                val lsOut = floatArrayOf(1f, 1f, 1f)
                val invW = 1f / max(1, w - 1)
                val invH = 1f / max(1, h - 1)

                var stripIdx = workerId
                while (stripIdx < totalStrips) {
                    val yStart = stripIdx * stripHeight
                    val yEnd = min(h, yStart + stripHeight)
                    val rows = yEnd - yStart

                    for (fIdx in 0 until frameCount) {
                        RawDemosaicProcessor.demosaicFrameStripAligned(
                            frame = sortedFrames[fIdx],
                            startY = yStart,
                            endY = yEnd,
                            alignment = alignments[fIdx],
                            outRgb = demosaicStripBuffers[fIdx],
                            scratchShortBuffer = scratchShorts
                        )
                    }

                    for (ly in 0 until rows) {
                        val y = yStart + ly
                        val ny = y * invH
                        val stripRowOff = ly * w * 3
                        val saveBundleRow = (y % downScale == 0) && (y / downScale < rawBundleH)
                        val by = y / downScale

                        for (x in 0 until w) {
                            val pixOff = stripRowOff + x * 3

                            var accR = 0f; var accG = 0f; var accB = 0f
                            var wSum = 0f

                            var sR = 0f; var sG = 0f; var sB = 0f
                            var shortestCorrR = 0f; var shortestCorrG = 0f; var shortestCorrB = 0f

                            for (fIdx in 0 until frameCount) {
                                val buf = demosaicStripBuffers[fIdx]
                                val rawR = buf[pixOff]
                                val rawG = buf[pixOff + 1]
                                val rawB = buf[pixOff + 2]
                                val invExp = invRelExposures[fIdx]

                                val corrR = lutR[(rawR * CURVE_LUT_MAX).toInt().coerceIn(0, CURVE_LUT_SIZE - 1)] * invExp
                                val corrG = lutG[(rawG * CURVE_LUT_MAX).toInt().coerceIn(0, CURVE_LUT_SIZE - 1)] * invExp
                                val corrB = lutB[(rawB * CURVE_LUT_MAX).toInt().coerceIn(0, CURVE_LUT_SIZE - 1)] * invExp

                                if (fIdx == 0) {
                                    sR = rawR; sG = rawG; sB = rawB
                                    shortestCorrR = corrR
                                    shortestCorrG = corrG
                                    shortestCorrB = corrB
                                }

                                val snr = snrScales[fIdx]
                                val isFirst = fIdx == 0
                                val isLast = fIdx == frameCount - 1
                                val peakRaw = max(rawR, max(rawG, rawB))
                                val wt = snrReliabilityWeight(peakRaw, clipThresh, isFirst, isLast, snr)

                                accR += corrR * wt
                                accG += corrG * wt
                                accB += corrB * wt
                                wSum += wt
                            }

                            var radR = if (wSum > 1e-6f) accR / wSum else shortestCorrR
                            var radG = if (wSum > 1e-6f) accG / wSum else shortestCorrG
                            var radB = if (wSum > 1e-6f) accB / wSum else shortestCorrB

                            if (lsGrid != null) {
                                lsGrid.sampleRgb(x * invW, ny, lsOut)
                                radR *= lsOut[0]
                                radG *= lsOut[1]
                                radB *= lsOut[2]
                            }

                            var wbR = radR * gainR
                            var wbG = radG * gainG
                            var wbB = radB * gainB

                            // Highlight color reconstruction & white-clip desaturation:
                            // Prevents Bayer green-channel early clipping from turning bright sky/sunlight magenta.
                            if (sG >= clipThresh - 0.08f || sR >= clipThresh - 0.06f || sB >= clipThresh - 0.06f) {
                                val cR = ((sR - (clipThresh - 0.06f)) / 0.06f).coerceIn(0f, 1f)
                                val cG = ((sG - (clipThresh - 0.08f)) / 0.07f).coerceIn(0f, 1f)
                                val cB = ((sB - (clipThresh - 0.06f)) / 0.06f).coerceIn(0f, 1f)

                                if (cG > 0f && cR < 0.85f && cB < 0.85f) {
                                    val estG = max(wbG, 0.5f * (wbR + wbB))
                                    wbG += (estG - wbG) * cG
                                }
                                val multiClip = ((cR + cG + cB) - 1.0f).coerceIn(0f, 1f)
                                if (multiClip > 0f) {
                                    val peakWhite = max(wbR, max(wbG, wbB))
                                    wbR += (peakWhite - wbR) * multiClip
                                    wbG += (peakWhite - wbG) * multiClip
                                    wbB += (peakWhite - wbB) * multiClip
                                }
                            }

                            val linR = max(0f, m0 * wbR + m1 * wbG + m2 * wbB)
                            val linG = max(0f, m3 * wbR + m4 * wbG + m5 * wbB)
                            val linB = max(0f, m6 * wbR + m7 * wbG + m8 * wbB)

                            if (saveBundleRow && (x % downScale == 0) && (x / downScale < rawBundleW)) {
                                val bx = x / downScale
                                val bIdx = orientedBundleIndex(bx, by, rawBundleW, rawBundleH, bundleOutW, rotDeg)
                                bundleLinearSrgb[bIdx] = linR
                                bundleLinearSrgb[bIdx + 1] = linG
                                bundleLinearSrgb[bIdx + 2] = linB
                            }

                            val argb = adaptiveCurve.toneMapPixelFast(linR, linG, linB, srgbLut)
                            val stripPixIdx = orientedStripIndex(x, ly, w, rows, rotDeg)
                            stripArgb[stripPixIdx] = argb
                        }
                    }

                    synchronized(fullBitmap) {
                        writeOrientedStripToBitmap(fullBitmap, stripArgb, w, h, yStart, yEnd, rows, rotDeg)
                    }
                    val done = completedStrips.incrementAndGet()
                    onProgress("Rendering true-to-life tone map", 0.60f + 0.35f * (done.toFloat() / totalStrips.toFloat()))
                    stripIdx += workers
                }
            }
        }
        jobs.awaitAll()

        val meanLum = midPatches.map { 0.2126f * it[0] + 0.7152f * it[1] + 0.0722f * it[2] }
            .average().toFloat().coerceIn(0.005f, 0.99f)
        val expSec = (baseFrame.exposureTimeNs / 1_000_000_000.0).coerceAtLeast(1e-6)
        val ambientLog2 = (ln(meanLum.toDouble() / (expSec * (baseFrame.iso / 100.0))) / ln(2.0)).toFloat()

        HdrMergeOutput(
            fullWidth = outFullW,
            fullHeight = outFullH,
            bundleWidth = bundleOutW,
            bundleHeight = bundleOutH,
            bundleLinearSrgb = bundleLinearSrgb,
            previewBitmap = fullBitmap,
            responseCurve = responseCurve,
            awbResult = awb,
            baseExposureNs = baseFrame.exposureTimeNs,
            baseIso = baseFrame.iso,
            ambientLuminanceLog2 = ambientLog2,
            isOriented = true,
            adaptiveCurve = adaptiveCurve
        )
    }

    /**
     * Fast Smart-Cache capture merge:
     * Applies cached piecewise curve immediately to the single base frame using parallel LUT workers,
     * and merges ONLY clipped highlight regions if a secondary highlight-recovery frame was captured.
     */
    suspend fun mergeWithCachedCurve(
        baseFrame: RawFrameData,
        highlightRecoveryFrame: RawFrameData?,
        cachedCurve: PiecewiseResponseCurve,
        cachedGainR: Float,
        cachedGainG: Float,
        cachedGainB: Float,
        sensorProfile: SensorProfile?,
        manualAwbOverride: AwbManualOverride = AwbManualOverride(),
        whiteCalibration: WhiteCalibrationProfile = WhiteCalibrationProfile(),
        sensorOrientation: Int = sensorProfile?.sensorOrientation ?: 0,
        onProgress: (String, Float) -> Unit = { _, _ -> }
    ): HdrMergeOutput = coroutineScope {
        val w = baseFrame.width
        val h = baseFrame.height

        onProgress("Aligning & applying Smart Calibration", 0.25f)
        val recoveryAlignment = if (highlightRecoveryFrame != null) {
            ImageAlignmentEngine.computeStackAlignments(
                listOf(baseFrame, highlightRecoveryFrame),
                referenceIndex = 0
            )[1]
        } else {
            FrameAlignmentOffset(0, 0)
        }

        val matrix = ColorCalibrationEngine.buildCameraToLinearSrgbMatrix(sensorProfile)
        val adjustedGains = if (manualAwbOverride.isManual) {
            ColorCalibrationEngine.applyTemperatureTintShift(
                cachedGainR, cachedGainG, cachedGainB,
                manualOverrideTemp(manualAwbOverride), manualAwbOverride.tintOffset
            )
        } else {
            floatArrayOf(cachedGainR, cachedGainG, cachedGainB)
        }
        val gainR = adjustedGains[0]
        val gainG = adjustedGains[1]
        val gainB = adjustedGains[2]

        val ratioRB = (gainR / gainB).coerceIn(0.4f, 2.8f)
        val kelvin = ((5200f / ratioRB.coerceIn(0.55f, 1.85f)) +
            if (manualAwbOverride.isManual) manualAwbOverride.temperatureOffsetKelvin else 0)
            .toInt().coerceIn(2200, 9500)
        val tint = (if (manualAwbOverride.isManual) manualAwbOverride.tintOffset else 0).coerceIn(-50, 50)
        val awb = AwbCalibrationResult(gainR, gainG, gainB, kelvin, tint, matrix)

        val rotDeg = ((sensorOrientation % 360) + 360) % 360
        val outFullW = if (rotDeg == 90 || rotDeg == 270) h else w
        val outFullH = if (rotDeg == 90 || rotDeg == 270) w else h

        val maxBundleLongEdge = 1920
        val downScale = max(1, (max(w, h) + maxBundleLongEdge - 1) / maxBundleLongEdge)
        val rawBundleW = max(1, w / downScale)
        val rawBundleH = max(1, h / downScale)
        val bundleOutW = if (rotDeg == 90 || rotDeg == 270) rawBundleH else rawBundleW
        val bundleOutH = if (rotDeg == 90 || rotDeg == 270) rawBundleW else rawBundleH
        val bundleLinearSrgb = FloatArray(bundleOutW * bundleOutH * 3)

        val fullBitmap = createBitmapSafe(outFullW, outFullH)
        val stripHeight = 64

        val lutR = cachedCurve.buildChannelLut(0, CURVE_LUT_SIZE)
        val lutG = cachedCurve.buildChannelLut(1, CURVE_LUT_SIZE)
        val lutB = cachedCurve.buildChannelLut(2, CURVE_LUT_SIZE)
        // Average into a unified neutral tone-linearity LUT so previously cached warped R/G/B curves
        // cannot induce brightness-dependent green/magenta color bands.
        val lutU = FloatArray(CURVE_LUT_SIZE) { i ->
            0.25f * lutR[i] + 0.50f * lutG[i] + 0.25f * lutB[i]
        }
        val srgbLut = SRGB_OETF_BYTE_LUT

        val clipThresh = cachedCurve.detectedClipThreshold
        val recRelExp = if (highlightRecoveryFrame != null) {
            (highlightRecoveryFrame.exposureTimeNs.toDouble() / baseFrame.exposureTimeNs.toDouble().coerceAtLeast(1.0)).toFloat()
        } else 1f
        val invRecExp = 1f / max(0.02f, recRelExp)

        val wcR = if (whiteCalibration.isCalibrated) whiteCalibration.corrR else 1f
        val wcG = if (whiteCalibration.isCalibrated) whiteCalibration.corrG else 1f
        val wcB = if (whiteCalibration.isCalibrated) whiteCalibration.corrB else 1f
        val m0 = matrix[0] * wcR; val m1 = matrix[1] * wcR; val m2 = matrix[2] * wcR
        val m3 = matrix[3] * wcG; val m4 = matrix[4] * wcG; val m5 = matrix[5] * wcG
        val m6 = matrix[6] * wcB; val m7 = matrix[7] * wcB; val m8 = matrix[8] * wcB

        val totalStrips = (h + stripHeight - 1) / stripHeight
        val workers = Runtime.getRuntime().availableProcessors().coerceIn(2, 6).coerceAtMost(max(1, totalStrips))
        val completedStrips = java.util.concurrent.atomic.AtomicInteger(0)
        val combinedMatrix = floatArrayOf(m0, m1, m2, m3, m4, m5, m6, m7, m8)
        val adaptiveCurve = AdaptiveToneMapper.fitFromCachedRawFrame(
            baseFrame = baseFrame,
            highlightRecoveryFrame = highlightRecoveryFrame,
            recoveryAlignment = recoveryAlignment,
            lutR = lutU,
            lutG = lutU,
            lutB = lutU,
            invRecExp = invRecExp,
            clipThresh = clipThresh,
            gainR = gainR,
            gainG = gainG,
            gainB = gainB,
            combinedMatrix = combinedMatrix
        )

        val jobs = (0 until workers).map { workerId ->
            async(Dispatchers.Default) {
                val baseStrip = FloatArray(w * stripHeight * 3)
                val recStrip = if (highlightRecoveryFrame != null) FloatArray(w * stripHeight * 3) else null
                val stripArgb = IntArray(w * stripHeight)
                val scratchShorts = ShortArray((stripHeight + 8) * w)
                val lsGrid = baseFrame.lensShadingGrid
                val lsOut = floatArrayOf(1f, 1f, 1f)
                val invW = 1f / max(1, w - 1)
                val invH = 1f / max(1, h - 1)

                var stripIdx = workerId
                while (stripIdx < totalStrips) {
                    val yStart = stripIdx * stripHeight
                    val yEnd = min(h, yStart + stripHeight)
                    val rows = yEnd - yStart

                    RawDemosaicProcessor.demosaicFrameStripAligned(
                        frame = baseFrame,
                        startY = yStart,
                        endY = yEnd,
                        alignment = FrameAlignmentOffset(0, 0),
                        outRgb = baseStrip,
                        scratchShortBuffer = scratchShorts
                    )
                    if (highlightRecoveryFrame != null && recStrip != null) {
                        RawDemosaicProcessor.demosaicFrameStripAligned(
                            frame = highlightRecoveryFrame,
                            startY = yStart,
                            endY = yEnd,
                            alignment = recoveryAlignment,
                            outRgb = recStrip,
                            scratchShortBuffer = scratchShorts
                        )
                    }

                    for (ly in 0 until rows) {
                        val y = yStart + ly
                        val ny = y * invH
                        val stripRowOff = ly * w * 3
                        val saveBundleRow = (y % downScale == 0) && (y / downScale < rawBundleH)
                        val by = y / downScale

                        for (x in 0 until w) {
                            val pixOff = stripRowOff + x * 3
                            val r0 = baseStrip[pixOff]
                            val g0 = baseStrip[pixOff + 1]
                            val b0 = baseStrip[pixOff + 2]

                            var radR = lutU[(r0 * CURVE_LUT_MAX).toInt().coerceIn(0, CURVE_LUT_SIZE - 1)]
                            var radG = lutU[(g0 * CURVE_LUT_MAX).toInt().coerceIn(0, CURVE_LUT_SIZE - 1)]
                            var radB = lutU[(b0 * CURVE_LUT_MAX).toInt().coerceIn(0, CURVE_LUT_SIZE - 1)]

                            var sR = r0; var sG = g0; var sB = b0
                            if (recStrip != null && (r0 >= clipThresh - 0.04f || g0 >= clipThresh - 0.04f || b0 >= clipThresh - 0.04f)) {
                                val sr = recStrip[pixOff]
                                val sg = recStrip[pixOff + 1]
                                val sb = recStrip[pixOff + 2]
                                val rr = lutU[(sr * CURVE_LUT_MAX).toInt().coerceIn(0, CURVE_LUT_SIZE - 1)] * invRecExp
                                val rg = lutU[(sg * CURVE_LUT_MAX).toInt().coerceIn(0, CURVE_LUT_SIZE - 1)] * invRecExp
                                val rb = lutU[(sb * CURVE_LUT_MAX).toInt().coerceIn(0, CURVE_LUT_SIZE - 1)] * invRecExp

                                val maxChan = max(r0, max(g0, b0))
                                val blend = ((maxChan - (clipThresh - 0.10f)) / 0.10f).coerceIn(0f, 1f)
                                radR = radR * (1f - blend) + rr * blend
                                radG = radG * (1f - blend) + rg * blend
                                radB = radB * (1f - blend) + rb * blend
                                sR = sr; sG = sg; sB = sb
                            }

                            if (lsGrid != null) {
                                lsGrid.sampleRgb(x * invW, ny, lsOut)
                                radR *= lsOut[0]
                                radG *= lsOut[1]
                                radB *= lsOut[2]
                            }

                            var wbR = radR * gainR
                            var wbG = radG * gainG
                            var wbB = radB * gainB

                            if (sG >= clipThresh - 0.04f || sR >= clipThresh - 0.04f || sB >= clipThresh - 0.04f) {
                                val cR = ((sR - (clipThresh - 0.05f)) / 0.05f).coerceIn(0f, 1f)
                                val cG = ((sG - (clipThresh - 0.05f)) / 0.05f).coerceIn(0f, 1f)
                                val cB = ((sB - (clipThresh - 0.05f)) / 0.05f).coerceIn(0f, 1f)
                                if (cG > 0f && cR < 0.8f && cB < 0.8f) {
                                    val estG = max(wbG, 0.5f * (wbR + wbB))
                                    wbG += (estG - wbG) * cG
                                }
                                val multiClip = ((cR + cG + cB) - 1.1f).coerceIn(0f, 1f)
                                if (multiClip > 0f) {
                                    val peakWhite = max(wbR, max(wbG, wbB))
                                    wbR += (peakWhite - wbR) * multiClip
                                    wbG += (peakWhite - wbG) * multiClip
                                    wbB += (peakWhite - wbB) * multiClip
                                }
                            }

                            val linR = max(0f, m0 * wbR + m1 * wbG + m2 * wbB)
                            val linG = max(0f, m3 * wbR + m4 * wbG + m5 * wbB)
                            val linB = max(0f, m6 * wbR + m7 * wbG + m8 * wbB)

                            if (saveBundleRow && (x % downScale == 0) && (x / downScale < rawBundleW)) {
                                val bx = x / downScale
                                val bIdx = orientedBundleIndex(bx, by, rawBundleW, rawBundleH, bundleOutW, rotDeg)
                                bundleLinearSrgb[bIdx] = linR
                                bundleLinearSrgb[bIdx + 1] = linG
                                bundleLinearSrgb[bIdx + 2] = linB
                            }

                            val argb = adaptiveCurve.toneMapPixelFast(linR, linG, linB, srgbLut)
                            val stripPixIdx = orientedStripIndex(x, ly, w, rows, rotDeg)
                            stripArgb[stripPixIdx] = argb
                        }
                    }

                    synchronized(fullBitmap) {
                        writeOrientedStripToBitmap(fullBitmap, stripArgb, w, h, yStart, yEnd, rows, rotDeg)
                    }
                    val done = completedStrips.incrementAndGet()
                    onProgress("Rendering Smart HDR JPEG", 0.35f + 0.60f * (done.toFloat() / totalStrips.toFloat()))
                    stripIdx += workers
                }
            }
        }
        jobs.awaitAll()

        HdrMergeOutput(
            fullWidth = outFullW,
            fullHeight = outFullH,
            bundleWidth = bundleOutW,
            bundleHeight = bundleOutH,
            bundleLinearSrgb = bundleLinearSrgb,
            previewBitmap = fullBitmap,
            responseCurve = cachedCurve,
            awbResult = awb,
            baseExposureNs = baseFrame.exposureTimeNs,
            baseIso = baseFrame.iso,
            ambientLuminanceLog2 = 0f,
            isOriented = true,
            adaptiveCurve = adaptiveCurve
        )
    }

    private fun createBitmapSafe(width: Int, height: Int): Bitmap {
        return try {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            System.gc()
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        }
    }

    private fun orientedBundleIndex(
        bx: Int,
        by: Int,
        rawW: Int,
        rawH: Int,
        outW: Int,
        rotDeg: Int
    ): Int {
        return when (rotDeg) {
            90 -> (bx * outW + (rawH - 1 - by)) * 3
            180 -> ((rawH - 1 - by) * outW + (rawW - 1 - bx)) * 3
            270 -> ((rawW - 1 - bx) * outW + by) * 3
            else -> (by * outW + bx) * 3
        }
    }

    private fun orientedStripIndex(x: Int, ly: Int, w: Int, rows: Int, rotDeg: Int): Int {
        return when (rotDeg) {
            90 -> x * rows + (rows - 1 - ly)
            180 -> (rows - 1 - ly) * w + (w - 1 - x)
            270 -> (w - 1 - x) * rows + ly
            else -> ly * w + x
        }
    }

    private fun writeOrientedStripToBitmap(
        bitmap: Bitmap,
        stripArgb: IntArray,
        w: Int,
        h: Int,
        yStart: Int,
        yEnd: Int,
        rows: Int,
        rotDeg: Int
    ) {
        when (rotDeg) {
            90 -> bitmap.setPixels(stripArgb, 0, rows, h - yEnd, 0, rows, w)
            180 -> bitmap.setPixels(stripArgb, 0, w, 0, h - yEnd, w, rows)
            270 -> bitmap.setPixels(stripArgb, 0, rows, yStart, 0, rows, w)
            else -> bitmap.setPixels(stripArgb, 0, w, 0, yStart, w, rows)
        }
    }

    private fun manualOverrideTemp(o: AwbManualOverride): Int = o.temperatureOffsetKelvin

    /**
     * Tracks spatial reference patches across exposures to detect channel clipping threshold
     * and construct an empirical piecewise brightness & color-shift response curve.
     */
    fun buildEmpiricalResponseCurve(
        sortedFrames: List<RawFrameData>,
        patchGridPerFrame: List<List<FloatArray>>
    ): PiecewiseResponseCurve {
        if (sortedFrames.size < 2) return PiecewiseResponseCurve.DEFAULT_LINEAR

        val midIdx = sortedFrames.size / 2
        val midExp = sortedFrames[midIdx].exposureTimeNs.toDouble().coerceAtLeast(1.0)

        var detectedClip = 0.95f
        val clipCandidates = mutableListOf<Float>()
        for (k in 0 until sortedFrames.size - 1) {
            val expRatio = (sortedFrames[k + 1].exposureTimeNs.toDouble() /
                sortedFrames[k].exposureTimeNs.toDouble().coerceAtLeast(1.0)).toFloat()
            val patchesA = patchGridPerFrame[k]
            val patchesB = patchGridPerFrame[k + 1]
            for (p in patchesA.indices) {
                for (c in 0..2) {
                    val vA = patchesA[p][c]
                    val vB = patchesB[p][c]
                    if (vA in 0.12f..0.78f && vB > vA) {
                        val expectedB = vA * expRatio
                        if (expectedB > 0.90f && vB < expectedB * 0.82f) {
                            clipCandidates.add(vB)
                        }
                    }
                }
            }
        }
        if (clipCandidates.isNotEmpty()) {
            clipCandidates.sort()
            detectedClip = clipCandidates[(clipCandidates.size * 0.25f).toInt()].coerceIn(0.86f, 0.97f)
        }

        // Enforce channel-locked linearity: RAW sensors are strictly linear per color filter
        // prior to saturation, so fitting R/G/B separately causes brightness-dependent
        // green vs magenta shifts when Bayer G saturates or sits at different levels than R/B.
        val knotUnified = CURVE_KNOTS.copyOf()

        for (knotIdx in CURVE_KNOTS.indices) {
            val knotCenter = CURVE_KNOTS[knotIdx]
            val halfWindow = if (knotCenter < 0.1f) 0.045f else 0.10f
            var sumAll = 0.0
            var countAll = 0

            for (k in sortedFrames.indices) {
                if (k == midIdx) continue
                val relExp = (sortedFrames[k].exposureTimeNs.toDouble() / midExp).toFloat()
                val patchesK = patchGridPerFrame[k]
                val patchesMid = patchGridPerFrame[midIdx]

                for (p in patchesK.indices) {
                    val pk = patchesK[p]
                    val pm = patchesMid[p]
                    for (c in 0..2) {
                        if (pk[c] in 0.01f..(detectedClip - 0.02f) && pm[c] in 0.015f..(detectedClip - 0.03f)) {
                            if (kotlin.math.abs(pk[c] - knotCenter) <= halfWindow) {
                                sumAll += (pm[c] * relExp)
                                countAll++
                            }
                        }
                    }
                }
            }

            if (countAll >= 6) {
                knotUnified[knotIdx] = (sumAll / countAll).toFloat()
                    .coerceIn(knotCenter * 0.94f, knotCenter * 1.06f)
            }
        }

        for (i in 1 until CURVE_KNOTS.size) {
            knotUnified[i] = max(knotUnified[i], knotUnified[i - 1] + 0.002f)
        }

        val knotR = knotUnified.copyOf()
        val knotG = knotUnified.copyOf()
        val knotB = knotUnified.copyOf()

        val bracketRatio = (sortedFrames.last().exposureTimeNs.toDouble() /
            sortedFrames.first().exposureTimeNs.toDouble().coerceAtLeast(1.0)).coerceAtLeast(1.0)
        val drStops = (ln(bracketRatio) / ln(2.0)).toFloat() + 10.5f

        return PiecewiseResponseCurve(
            knotInputs = CURVE_KNOTS.copyOf(),
            knotR = knotR,
            knotG = knotG,
            knotB = knotB,
            detectedClipThreshold = detectedClip,
            dynamicRangeStops = drStops
        )
    }

    /**
     * SNR-optimal exposure weighting:
     * Favors cleaner longer exposures up to the highlight transition zone, then smoothly hands off
     * to shorter highlight frames before reaching saturation.
     */
    private fun snrReliabilityWeight(
        sample: Float,
        clipThreshold: Float,
        isShortest: Boolean,
        isLongest: Boolean,
        snrScale: Float
    ): Float {
        if (sample >= clipThreshold) {
            return if (isShortest) 0.04f else 0f
        }
        val lowGate = if (isLongest) max(0.002f, sample) else ((sample - 0.004f) / 0.04f).coerceIn(0f, 1f)
        val highMargin = ((clipThreshold - sample) / 0.12f).coerceIn(0f, 1f)
        val smoothHigh = highMargin * highMargin * (3f - 2f * highMargin)
        return (lowGate * smoothHigh * snrScale).coerceAtLeast(if (isShortest && sample >= clipThreshold * 0.75f) 0.02f else 0f)
    }

    /**
     * Re-renders an entire Bitmap directly from a saved linear radiance bundle with
     * real-time Exposure EV offset (-3.0 to +3.0 EV) and optional Temp/Tint fine-tuning.
     * Strictly preserves proportional scene-referred brightness ratios!
     */
    fun renderBitmapFromLinearRadiance(
        width: Int,
        height: Int,
        linearSrgb: FloatArray,
        exposureEvOffset: Float,
        tempShiftKelvin: Int = 0,
        tintShift: Int = 0
    ): Bitmap {
        val exposureGain = 2.0f.pow(exposureEvOffset.coerceIn(-3.5f, 3.5f))
        val wbMul = if (tempShiftKelvin != 0 || tintShift != 0) {
            ColorCalibrationEngine.applyTemperatureTintShift(1f, 1f, 1f, tempShiftKelvin, tintShift)
        } else null

        val mulR = wbMul?.get(0) ?: 1f
        val mulG = wbMul?.get(1) ?: 1f
        val mulB = wbMul?.get(2) ?: 1f

        val adaptiveCurve = AdaptiveToneMapper.fitFromLinearRgb(linearSrgb, mulR, mulG, mulB)
        val bitmap = createBitmapSafe(width, height)
        val pixels = IntArray(width * height)
        val srgbLut = SRGB_OETF_BYTE_LUT
        var p = 0
        var idx = 0
        val total = width * height
        while (p < total) {
            val r = linearSrgb[idx] * mulR
            val g = linearSrgb[idx + 1] * mulG
            val b = linearSrgb[idx + 2] * mulB
            pixels[p] = adaptiveCurve.toneMapPixelFast(r, g, b, srgbLut, exposureGain)
            p++
            idx += 3
        }
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        return bitmap
    }

    /**
     * Computes unbounded scene-referred linear sRGB floats (>= 0.0) with current EV and WB shifts
     * applied linearly, preserving full HDR highlights above 1.0 for 32-bit Float TIFF export.
     */
    fun renderLinearAdjustedSrgb(
        width: Int,
        height: Int,
        linearSrgb: FloatArray,
        exposureEvOffset: Float,
        tempShiftKelvin: Int = 0,
        tintShift: Int = 0
    ): FloatArray {
        val exposureGain = 2.0f.pow(exposureEvOffset.coerceIn(-3.5f, 3.5f))
        val wbMul = if (tempShiftKelvin != 0 || tintShift != 0) {
            ColorCalibrationEngine.applyTemperatureTintShift(1f, 1f, 1f, tempShiftKelvin, tintShift)
        } else null

        val mulR = (wbMul?.get(0) ?: 1f) * exposureGain
        val mulG = (wbMul?.get(1) ?: 1f) * exposureGain
        val mulB = (wbMul?.get(2) ?: 1f) * exposureGain

        val count = width * height * 3
        val out = FloatArray(count)
        for (i in 0 until count step 3) {
            val r = linearSrgb[i] * mulR
            val g = linearSrgb[i + 1] * mulG
            val b = linearSrgb[i + 2] * mulB
            out[i] = if (r.isFinite()) max(0f, r) else 0f
            out[i + 1] = if (g.isFinite()) max(0f, g) else 0f
            out[i + 2] = if (b.isFinite()) max(0f, b) else 0f
        }
        return out
    }

    /**
     * Renders an Android 14+ Ultra HDR Bitmap containing both the scene-referred SDR base image
     * and an embedded logarithmic per-channel Gainmap preserving full multi-exposure highlight
     * headroom (up to 24x SDR white) inside a backwards-compatible .jpg container.
     */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    fun renderUltraHdrBitmapFromLinearRadiance(
        width: Int,
        height: Int,
        linearSrgb: FloatArray,
        exposureEvOffset: Float,
        tempShiftKelvin: Int = 0,
        tintShift: Int = 0
    ): Bitmap {
        val exposureGain = 2.0f.pow(exposureEvOffset.coerceIn(-3.5f, 3.5f))
        val wbMul = if (tempShiftKelvin != 0 || tintShift != 0) {
            ColorCalibrationEngine.applyTemperatureTintShift(1f, 1f, 1f, tempShiftKelvin, tintShift)
        } else null

        val mulR = wbMul?.get(0) ?: 1f
        val mulG = wbMul?.get(1) ?: 1f
        val mulB = wbMul?.get(2) ?: 1f

        val adaptiveCurve = AdaptiveToneMapper.fitFromLinearRgb(linearSrgb, mulR, mulG, mulB)
        val total = width * height
        val sdrPixels = IntArray(total)
        val hdrR = FloatArray(total)
        val hdrG = FloatArray(total)
        val hdrB = FloatArray(total)
        val srgbLut = SRGB_OETF_BYTE_LUT
        val invSrgbLut = SRGB_BYTE_TO_LINEAR_LUT

        var minRatioR = 1.0f
        var minRatioG = 1.0f
        var minRatioB = 1.0f
        var maxRatioR = 1.25f
        var maxRatioG = 1.25f
        var maxRatioB = 1.25f

        var p = 0
        var idx = 0
        while (p < total) {
            val lr = max(0f, linearSrgb[idx] * mulR)
            val lg = max(0f, linearSrgb[idx + 1] * mulG)
            val lb = max(0f, linearSrgb[idx + 2] * mulB)

            val hr = lr * exposureGain
            val hg = lg * exposureGain
            val hb = lb * exposureGain
            hdrR[p] = hr
            hdrG[p] = hg
            hdrB[p] = hb

            val argb = adaptiveCurve.toneMapPixelFast(lr, lg, lb, srgbLut, exposureGain)
            sdrPixels[p] = argb

            val sr = invSrgbLut[(argb ushr 16) and 0xFF]
            val sg = invSrgbLut[(argb ushr 8) and 0xFF]
            val sb = invSrgbLut[argb and 0xFF]

            val gR = computeGainRatio(hr, sr, GAINMAP_EPSILON)
            val gG = computeGainRatio(hg, sg, GAINMAP_EPSILON)
            val gB = computeGainRatio(hb, sb, GAINMAP_EPSILON)

            if (gR < minRatioR) minRatioR = gR
            if (gG < minRatioG) minRatioG = gG
            if (gB < minRatioB) minRatioB = gB
            if (gR > maxRatioR) maxRatioR = gR
            if (gG > maxRatioG) maxRatioG = gG
            if (gB > maxRatioB) maxRatioB = gB

            p++
            idx += 3
        }

        minRatioR = minRatioR.coerceIn(0.25f, 1.0f)
        minRatioG = minRatioG.coerceIn(0.25f, 1.0f)
        minRatioB = minRatioB.coerceIn(0.25f, 1.0f)
        maxRatioR = maxRatioR.coerceIn(1.25f, 24.0f)
        maxRatioG = maxRatioG.coerceIn(1.25f, 24.0f)
        maxRatioB = maxRatioB.coerceIn(1.25f, 24.0f)

        val minLogR = log2(minRatioR)
        val minLogG = log2(minRatioG)
        val minLogB = log2(minRatioB)
        val maxLogR = log2(maxRatioR)
        val maxLogG = log2(maxRatioG)
        val maxLogB = log2(maxRatioB)

        val gainmapPixels = IntArray(total)
        for (i in 0 until total) {
            val argb = sdrPixels[i]
            val sr = invSrgbLut[(argb ushr 16) and 0xFF]
            val sg = invSrgbLut[(argb ushr 8) and 0xFF]
            val sb = invSrgbLut[argb and 0xFF]

            val byteR = computeGainmapChannelByte(hdrR[i], sr, minLogR, maxLogR, GAINMAP_EPSILON)
            val byteG = computeGainmapChannelByte(hdrG[i], sg, minLogG, maxLogG, GAINMAP_EPSILON)
            val byteB = computeGainmapChannelByte(hdrB[i], sb, minLogB, maxLogB, GAINMAP_EPSILON)
            gainmapPixels[i] = (0xFF shl 24) or (byteR shl 16) or (byteG shl 8) or byteB
        }

        val sdrBitmap = createBitmapSafe(width, height)
        sdrBitmap.setPixels(sdrPixels, 0, width, 0, 0, width, height)

        val gainmapBitmap = createBitmapSafe(width, height)
        gainmapBitmap.setPixels(gainmapPixels, 0, width, 0, 0, width, height)

        val gainmap = Gainmap(gainmapBitmap).apply {
            setRatioMin(minRatioR, minRatioG, minRatioB)
            setRatioMax(maxRatioR, maxRatioG, maxRatioB)
            setGamma(1.0f, 1.0f, 1.0f)
            setEpsilonSdr(GAINMAP_EPSILON, GAINMAP_EPSILON, GAINMAP_EPSILON)
            setEpsilonHdr(GAINMAP_EPSILON, GAINMAP_EPSILON, GAINMAP_EPSILON)
            setMinDisplayRatioForHdrTransition(1.0f)
            setDisplayRatioForFullHdr(maxOf(maxRatioR, maxRatioG, maxRatioB).coerceAtLeast(1.5f))
        }
        sdrBitmap.setGainmap(gainmap)
        return sdrBitmap
    }

    /**
     * Attaches an Android 14+ Ultra HDR Gainmap directly onto a full-resolution SDR capture Bitmap
     * using its companion scene-referred linear radiance map, preserving full sensor resolution in the
     * base JPEG while encoding full highlight headroom inside the embedded Gainmap.
     */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    fun attachUltraHdrGainmapFromLinearBundle(
        baseBitmap: Bitmap,
        bundleWidth: Int,
        bundleHeight: Int,
        bundleLinearSrgb: FloatArray,
        adaptiveCurve: AdaptiveToneCurve? = null
    ) {
        if (bundleWidth <= 0 || bundleHeight <= 0 || bundleLinearSrgb.size < bundleWidth * bundleHeight * 3) return
        val curve = adaptiveCurve ?: AdaptiveToneMapper.fitFromLinearRgb(bundleLinearSrgb)
        val srgbLut = SRGB_OETF_BYTE_LUT
        val invSrgbLut = SRGB_BYTE_TO_LINEAR_LUT

        // Downsample gainmap to <= 960px long edge for fast encoding and low RAM per Ultra HDR spec
        val step = max(1, max(bundleWidth, bundleHeight) / 960)
        val gw = max(1, bundleWidth / step)
        val gh = max(1, bundleHeight / step)
        val gTotal = gw * gh

        val hdrR = FloatArray(gTotal)
        val hdrG = FloatArray(gTotal)
        val hdrB = FloatArray(gTotal)
        val sdrArgbs = IntArray(gTotal)

        var minRatioR = 1.0f; var minRatioG = 1.0f; var minRatioB = 1.0f
        var maxRatioR = 1.25f; var maxRatioG = 1.25f; var maxRatioB = 1.25f

        var gp = 0
        for (gy in 0 until gh) {
            val sy = min(bundleHeight - 1, gy * step)
            for (gx in 0 until gw) {
                val sx = min(bundleWidth - 1, gx * step)
                val sIdx = (sy * bundleWidth + sx) * 3
                val lr = max(0f, bundleLinearSrgb[sIdx])
                val lg = max(0f, bundleLinearSrgb[sIdx + 1])
                val lb = max(0f, bundleLinearSrgb[sIdx + 2])

                hdrR[gp] = lr
                hdrG[gp] = lg
                hdrB[gp] = lb

                val argb = curve.toneMapPixelFast(lr, lg, lb, srgbLut, 1.0f)
                sdrArgbs[gp] = argb

                val sr = invSrgbLut[(argb ushr 16) and 0xFF]
                val sg = invSrgbLut[(argb ushr 8) and 0xFF]
                val sb = invSrgbLut[argb and 0xFF]

                val gR = computeGainRatio(lr, sr, GAINMAP_EPSILON)
                val gG = computeGainRatio(lg, sg, GAINMAP_EPSILON)
                val gB = computeGainRatio(lb, sb, GAINMAP_EPSILON)

                if (gR < minRatioR) minRatioR = gR
                if (gG < minRatioG) minRatioG = gG
                if (gB < minRatioB) minRatioB = gB
                if (gR > maxRatioR) maxRatioR = gR
                if (gG > maxRatioG) maxRatioG = gG
                if (gB > maxRatioB) maxRatioB = gB
                gp++
            }
        }

        minRatioR = minRatioR.coerceIn(0.25f, 1.0f)
        minRatioG = minRatioG.coerceIn(0.25f, 1.0f)
        minRatioB = minRatioB.coerceIn(0.25f, 1.0f)
        maxRatioR = maxRatioR.coerceIn(1.25f, 24.0f)
        maxRatioG = maxRatioG.coerceIn(1.25f, 24.0f)
        maxRatioB = maxRatioB.coerceIn(1.25f, 24.0f)

        val minLogR = log2(minRatioR); val minLogG = log2(minRatioG); val minLogB = log2(minRatioB)
        val maxLogR = log2(maxRatioR); val maxLogG = log2(maxRatioG); val maxLogB = log2(maxRatioB)

        val gainmapPixels = IntArray(gTotal)
        for (i in 0 until gTotal) {
            val argb = sdrArgbs[i]
            val sr = invSrgbLut[(argb ushr 16) and 0xFF]
            val sg = invSrgbLut[(argb ushr 8) and 0xFF]
            val sb = invSrgbLut[argb and 0xFF]

            val byteR = computeGainmapChannelByte(hdrR[i], sr, minLogR, maxLogR, GAINMAP_EPSILON)
            val byteG = computeGainmapChannelByte(hdrG[i], sg, minLogG, maxLogG, GAINMAP_EPSILON)
            val byteB = computeGainmapChannelByte(hdrB[i], sb, minLogB, maxLogB, GAINMAP_EPSILON)
            gainmapPixels[i] = (0xFF shl 24) or (byteR shl 16) or (byteG shl 8) or byteB
        }

        val gainmapBitmap = createBitmapSafe(gw, gh)
        gainmapBitmap.setPixels(gainmapPixels, 0, gw, 0, 0, gw, gh)

        val gainmap = Gainmap(gainmapBitmap).apply {
            setRatioMin(minRatioR, minRatioG, minRatioB)
            setRatioMax(maxRatioR, maxRatioG, maxRatioB)
            setGamma(1.0f, 1.0f, 1.0f)
            setEpsilonSdr(GAINMAP_EPSILON, GAINMAP_EPSILON, GAINMAP_EPSILON)
            setEpsilonHdr(GAINMAP_EPSILON, GAINMAP_EPSILON, GAINMAP_EPSILON)
            setMinDisplayRatioForHdrTransition(1.0f)
            setDisplayRatioForFullHdr(maxOf(maxRatioR, maxRatioG, maxRatioB).coerceAtLeast(1.5f))
        }
        baseBitmap.setGainmap(gainmap)
    }

    fun computeGainRatio(hdrLinear: Float, sdrLinear: Float, eps: Float = GAINMAP_EPSILON): Float {
        return ((max(0f, hdrLinear) + eps) / (max(0f, sdrLinear) + eps)).coerceIn(0.25f, 24.0f)
    }

    fun computeGainmapChannelByte(
        hdrLinear: Float,
        sdrLinear: Float,
        minLog2: Float,
        maxLog2: Float,
        eps: Float = GAINMAP_EPSILON
    ): Int {
        val ratio = computeGainRatio(hdrLinear, sdrLinear, eps)
        val span = max(1e-4f, maxLog2 - minLog2)
        val norm = ((log2(ratio) - minLog2) / span).coerceIn(0f, 1f)
        return (norm * 255f).roundToInt().coerceIn(0, 255)
    }

    /**
     * True-to-life proportional scene-referred tone mapping:
     * - Strict linear 1:1 preservation below shoulder knee (K = 0.55) so shadow & midtone ratios match reality
     * - Perceptual log-compressed highlight headroom up to ~18x scene radiance (allocates ~35 sRGB levels
     *   for bright sky/clouds instead of crushing into 250..255)
     * - Smooth highlight desaturation when a channel exceeds 1.0 to eliminate hue-skew / purple highlights
     */
    fun toneMapSceneReferredPixel(
        linR: Float,
        linG: Float,
        linB: Float,
        exposureGain: Float
    ): Int = toneMapSceneReferredPixelFast(linR, linG, linB, exposureGain, SRGB_OETF_BYTE_LUT)

    private fun toneMapSceneReferredPixelFast(
        linR: Float,
        linG: Float,
        linB: Float,
        exposureGain: Float,
        srgbLut: IntArray
    ): Int {
        val r = max(0f, linR * exposureGain)
        val g = max(0f, linG * exposureGain)
        val b = max(0f, linB * exposureGain)

        val lum = 0.2126f * r + 0.7152f * g + 0.0722f * b
        if (lum <= 1e-6f) return 0xFF000000.toInt()

        val mappedLum = if (lum <= TONE_KNEE) {
            lum
        } else {
            val excess = lum - TONE_KNEE
            (TONE_KNEE + TONE_HEADROOM * ln(1.0f + TONE_LOG_A * excess) * TONE_INV_NORM)
                .coerceAtMost(0.996f)
        }

        val scale = mappedLum / lum
        var outLinR = r * scale
        var outLinG = g * scale
        var outLinB = b * scale

        val peak = max(outLinR, max(outLinG, outLinB))
        if (peak > 1.0f) {
            val fitDesat = ((peak - 1.0f) / (peak - mappedLum + 1e-5f)).coerceIn(0f, 1f)
            val lumExcess = ((lum - 0.85f) / 0.65f).coerceIn(0f, 1f)
            val magentaSkew = if (outLinR > outLinG * 1.12f && outLinB > outLinG * 1.12f) {
                (((min(outLinR, outLinB) / max(1e-4f, outLinG)) - 1.12f) * 2.5f).coerceIn(0f, 1f)
            } else {
                0f
            }
            val desat = max(fitDesat, max(lumExcess * lumExcess, magentaSkew)).coerceIn(0f, 1f)
            outLinR += (mappedLum - outLinR) * desat
            outLinG += (mappedLum - outLinG) * desat
            outLinB += (mappedLum - outLinB) * desat
        }

        val outR = srgbLut[(outLinR.coerceIn(0f, 1f) * SRGB_LUT_MAX).toInt()]
        val outG = srgbLut[(outLinG.coerceIn(0f, 1f) * SRGB_LUT_MAX).toInt()]
        val outB = srgbLut[(outLinB.coerceIn(0f, 1f) * SRGB_LUT_MAX).toInt()]

        return (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
    }

    fun linearToSrgbByte(c: Float): Int {
        val clamped = c.coerceIn(0f, 1f)
        return SRGB_OETF_BYTE_LUT[(clamped * SRGB_LUT_MAX).toInt()]
    }
}
