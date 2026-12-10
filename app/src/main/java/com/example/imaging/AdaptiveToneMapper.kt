package com.example.imaging

import com.example.camera.AwbCalibrationResult
import com.example.camera.FrameAlignmentOffset
import com.example.camera.RawFrameData
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Scene-adaptive full-range perceptual tone curve.
 * Maps the entire captured linear HDR luminance span ([blackLum .. absMaxLum]) cleanly into
 * the full 8-bit display range ([0 .. 255]) without halo artifacts or highlight clipping,
 * using geometric-mean luminance anchoring and a hyperbolic 16384-entry LUT.
 */
class AdaptiveToneCurve(
    val blackLum: Float,
    val keyLum: Float,
    val whiteLum: Float,
    val absMaxLum: Float,
    val alpha: Float,
    val anchor: Float,
    private val lut: FloatArray
) {
    companion object {
        const val LUT_SIZE = 16384
        const val LUT_MAX = (LUT_SIZE - 1).toFloat()
    }

    fun mapLuminance(lum: Float): Float {
        if (lum <= 0f || !lum.isFinite()) return 0f
        if (lum <= blackLum) return 0f
        if (lum >= absMaxLum) return 1f
        val u = (lum / (lum + anchor)).coerceIn(0f, 1f)
        val fIdx = u * LUT_MAX
        val i0 = fIdx.toInt().coerceIn(0, LUT_SIZE - 2)
        val frac = fIdx - i0
        val v0 = lut[i0]
        val v1 = lut[i0 + 1]
        return (v0 + (v1 - v0) * frac).coerceIn(0f, 1f)
    }

    /**
     * Maps an unbounded scene-referred linear sRGB pixel into 8-bit ARGB utilizing the full
     * 0..255 sRGB gamut while preserving real-life color proportions and avoiding hue skew.
     */
    fun toneMapPixelFast(
        linR: Float,
        linG: Float,
        linB: Float,
        srgbLut: IntArray,
        exposureBias: Float = 1.0f
    ): Int {
        val r = max(0f, linR * exposureBias)
        val g = max(0f, linG * exposureBias)
        val b = max(0f, linB * exposureBias)

        val lum = 0.2126f * r + 0.7152f * g + 0.0722f * b
        if (lum <= 1e-6f) return 0xFF000000.toInt()

        val mappedLum = mapLuminance(lum)
        if (mappedLum <= 1e-6f) return 0xFF000000.toInt()

        val scale = mappedLum / lum
        var outLinR = r * scale
        var outLinG = g * scale
        var outLinB = b * scale

        val peak = max(outLinR, max(outLinG, outLinB))
        if (peak > 1.0f) {
            val fitDesat = ((peak - 1.0f) / (peak - mappedLum + 1e-5f)).coerceIn(0f, 1f)
            val magentaSkew = if (outLinR > outLinG * 1.12f && outLinB > outLinG * 1.12f) {
                (((min(outLinR, outLinB) / max(1e-4f, outLinG)) - 1.12f) * 2.5f).coerceIn(0f, 1f)
            } else {
                0f
            }
            val desat = max(fitDesat, magentaSkew).coerceIn(0f, 1f)
            outLinR += (mappedLum - outLinR) * desat
            outLinG += (mappedLum - outLinG) * desat
            outLinB += (mappedLum - outLinB) * desat
        }

        val lutMax = (srgbLut.size - 1).toFloat()
        val outR = srgbLut[(outLinR.coerceIn(0f, 1f) * lutMax).toInt()]
        val outG = srgbLut[(outLinG.coerceIn(0f, 1f) * lutMax).toInt()]
        val outB = srgbLut[(outLinB.coerceIn(0f, 1f) * lutMax).toInt()]
        return (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
    }
}

object AdaptiveToneMapper {

    private const val DEFAULT_TARGET_MID_LINEAR = 0.21f
    private const val TAIL_HEADROOM_START = 0.975f

    /**
     * Fits a monotonic, full-bit-range AdaptiveToneCurve from raw luminance samples of a scene.
     */
    fun fitFromLuminanceSamples(
        samples: FloatArray,
        targetMidLinear: Float = DEFAULT_TARGET_MID_LINEAR
    ): AdaptiveToneCurve {
        if (samples.isEmpty()) {
            return buildCurve(0f, 0.2f, 1.0f, 1.0f, targetMidLinear)
        }
        val sorted = samples.copyOf()
        sorted.sort()
        val n = sorted.size

        val blackLum = sorted[(n * 0.002f).toInt().coerceIn(0, n - 1)].coerceAtLeast(0f)
        val p15 = sorted[(n * 0.15f).toInt().coerceIn(0, n - 1)]
        val p50 = sorted[(n * 0.50f).toInt().coerceIn(0, n - 1)]
        val p75 = sorted[(n * 0.75f).toInt().coerceIn(0, n - 1)]
        val whiteLum = sorted[(n * 0.998f).toInt().coerceIn(0, n - 1)].coerceAtLeast(blackLum + 1e-3f)
        val absMaxLum = sorted[(n * 0.9998f).toInt().coerceIn(0, n - 1)].coerceAtLeast(whiteLum)

        // Geometric mean captures perceptual scene key accurately when sky dominates pixel count,
        // while min(..., p50) prevents bright windows from pulling indoor rooms too dark.
        var logSum = 0.0
        var validCount = 0
        val logFloor = max(1e-4, blackLum.toDouble() + 1e-4)
        for (i in 0 until n) {
            val v = sorted[i]
            if (v.isFinite() && v > 0f) {
                logSum += ln(max(logFloor, v.toDouble()))
                validCount++
            }
        }
        val rawGeoMean = if (validCount > 0) exp(logSum / validCount).toFloat() else (blackLum + whiteLum) * 0.25f
        val anchoredKey = min(rawGeoMean, p50)
        val keyLum = anchoredKey.coerceIn(
            max(blackLum + 1e-4f, p15),
            max(blackLum + 2e-4f, min(p75, whiteLum * 0.85f))
        )

        return buildCurve(blackLum, keyLum, whiteLum, absMaxLum, targetMidLinear)
    }

    private fun buildCurve(
        blackLum: Float,
        keyLum: Float,
        whiteLum: Float,
        absMaxLum: Float,
        targetMidLinear: Float
    ): AdaptiveToneCurve {
        val span = max(1e-5f, whiteLum - blackLum)
        val keySpan = max(1e-5f, keyLum - blackLum)
        val r = (span / keySpan).coerceAtLeast(1.05f)
        val hasSpecularTail = absMaxLum > whiteLum * 1.03f
        val mainCeiling = if (hasSpecularTail) TAIL_HEADROOM_START else 1.0f

        val targetNorm = (targetMidLinear / mainCeiling).coerceIn(0.08f, 0.65f)
        val alpha = if (targetNorm <= (1f / r) * 1.02f) {
            0f // Scene DR already fits naturally; pure linear stretch preserves 1:1 proportions
        } else {
            // Monotonic binary search: ln(1 + alpha) / ln(1 + alpha * r) == targetNorm
            var lo = 0.001f
            var hi = 2500f
            for (iter in 0 until 28) {
                val mid = 0.5f * (lo + hi)
                val valMid = ln(1.0 + mid) / ln(1.0 + mid * r.toDouble())
                if (valMid < targetNorm) {
                    lo = mid
                } else {
                    hi = mid
                }
            }
            0.5f * (lo + hi)
        }

        val anchor = max(1e-4f, keyLum)
        val logDenom = if (alpha > 1e-4f) ln(1f + alpha * r) else 1f
        val tailSpan = max(1e-4f, absMaxLum - whiteLum)

        val lut = FloatArray(AdaptiveToneCurve.LUT_SIZE) { i ->
            if (i == AdaptiveToneCurve.LUT_SIZE - 1) {
                1.0f
            } else {
                val u = i / AdaptiveToneCurve.LUT_MAX
                val lum = anchor * u / max(1e-6f, 1f - u)
                when {
                    lum <= blackLum -> 0f
                    lum >= absMaxLum -> 1.0f
                    lum <= whiteLum -> {
                        val x = ((lum - blackLum) / span).coerceIn(0f, 1f)
                        val norm = if (alpha <= 1e-4f) x else (ln(1f + alpha * r * x) / logDenom)
                        (norm * mainCeiling).coerceIn(0f, mainCeiling)
                    }
                    else -> {
                        val t = ((lum - whiteLum) / tailSpan).coerceIn(0f, 1f)
                        // Smooth shoulder into [mainCeiling .. 1.0] reaching 1.0 cleanly at absMaxLum
                        val compressedTail = t / (t + 0.35f) * 1.35f
                        (mainCeiling + (1f - mainCeiling) * compressedTail.coerceIn(0f, 1f)).coerceIn(0f, 1f)
                    }
                }
            }
        }

        return AdaptiveToneCurve(
            blackLum = blackLum,
            keyLum = keyLum,
            whiteLum = whiteLum,
            absMaxLum = absMaxLum,
            alpha = alpha,
            anchor = anchor,
            lut = lut
        )
    }

    /**
     * Fits an AdaptiveToneCurve directly from a merged linear sRGB float buffer.
     */
    fun fitFromLinearRgb(
        linearSrgb: FloatArray,
        mulR: Float = 1f,
        mulG: Float = 1f,
        mulB: Float = 1f,
        targetMidLinear: Float = DEFAULT_TARGET_MID_LINEAR
    ): AdaptiveToneCurve {
        val totalPixels = linearSrgb.size / 3
        if (totalPixels <= 0) return fitFromLuminanceSamples(FloatArray(0), targetMidLinear)

        val maxSamples = 20_000
        val step = max(1, totalPixels / maxSamples)
        val count = (totalPixels + step - 1) / step
        val samples = FloatArray(count)
        var sIdx = 0
        var p = 0
        while (p < totalPixels && sIdx < count) {
            val base = p * 3
            val r = max(0f, linearSrgb[base] * mulR)
            val g = max(0f, linearSrgb[base + 1] * mulG)
            val b = max(0f, linearSrgb[base + 2] * mulB)
            val lum = 0.2126f * r + 0.7152f * g + 0.0722f * b
            samples[sIdx++] = if (lum.isFinite()) lum else 0f
            p += step
        }
        val trimmed = if (sIdx == samples.size) samples else samples.copyOf(sIdx)
        return fitFromLuminanceSamples(trimmed, targetMidLinear)
    }

    /**
     * Fast pre-pass over aligned multi-exposure RAW frames (~160x120 grid, <10ms) so full-resolution
     * capture rendering knows the exact scene dynamic range and black/white endpoints up front.
     */
    fun fitFromAlignedRawStack(
        sortedFrames: List<RawFrameData>,
        alignments: List<FrameAlignmentOffset>,
        responseCurve: PiecewiseResponseCurve,
        lutR: FloatArray,
        lutG: FloatArray,
        lutB: FloatArray,
        invRelExposures: FloatArray,
        snrScales: FloatArray,
        clipThresh: Float,
        awb: AwbCalibrationResult,
        combinedMatrix: FloatArray,
        gridW: Int = 160,
        gridH: Int = 120
    ): AdaptiveToneCurve {
        val baseFrame = sortedFrames[sortedFrames.size / 2]
        val w = baseFrame.width
        val h = baseFrame.height
        val frameCount = sortedFrames.size
        val shortBuffers = Array<ShortBuffer?>(frameCount) { idx ->
            sortedFrames[idx].bayerDirectBuffer?.duplicate()?.order(ByteOrder.LITTLE_ENDIAN)?.asShortBuffer()
        }
        val lutMax = (lutR.size - 1).toFloat()
        val m0 = combinedMatrix[0]; val m1 = combinedMatrix[1]; val m2 = combinedMatrix[2]
        val m3 = combinedMatrix[3]; val m4 = combinedMatrix[4]; val m5 = combinedMatrix[5]
        val m6 = combinedMatrix[6]; val m7 = combinedMatrix[7]; val m8 = combinedMatrix[8]

        val lsGrid = baseFrame.lensShadingGrid
        val lsOut = floatArrayOf(1f, 1f, 1f)
        val invW = 1f / max(1, w - 1)
        val invH = 1f / max(1, h - 1)

        val samples = FloatArray(gridW * gridH)
        var sIdx = 0
        for (gy in 0 until gridH) {
            val y = ((gy + 0.5f) * h / gridH).toInt().coerceIn(0, h - 1)
            val ny = y * invH
            for (gx in 0 until gridW) {
                val x = ((gx + 0.5f) * w / gridW).toInt().coerceIn(0, w - 1)
                var accR = 0f; var accG = 0f; var accB = 0f
                var wSum = 0f
                var sR = 0f; var sG = 0f; var sB = 0f
                var shortR = 0f; var shortG = 0f; var shortB = 0f

                for (fIdx in 0 until frameCount) {
                    val f = sortedFrames[fIdx]
                    val off = alignments[fIdx]
                    val rgb = sampleQuadFast(f, shortBuffers[fIdx], x + off.dx, y + off.dy)
                    val rr = rgb[0]; val rg = rgb[1]; val rb = rgb[2]
                    val invExp = invRelExposures[fIdx]
                    val cR = lutR[(rr * lutMax).toInt().coerceIn(0, lutR.size - 1)] * invExp
                    val cG = lutG[(rg * lutMax).toInt().coerceIn(0, lutG.size - 1)] * invExp
                    val cB = lutB[(rb * lutMax).toInt().coerceIn(0, lutB.size - 1)] * invExp
                    if (fIdx == 0) {
                        sR = rr; sG = rg; sB = rb
                        shortR = cR; shortG = cG; shortB = cB
                    }
                    val snr = snrScales[fIdx]
                    val isFirst = fIdx == 0
                    val isLast = fIdx == frameCount - 1
                    val peakRaw = max(rr, max(rg, rb))
                    val wt = snrWeight(peakRaw, clipThresh, isFirst, isLast, snr)
                    accR += cR * wt
                    accG += cG * wt
                    accB += cB * wt
                    wSum += wt
                }

                var radR = if (wSum > 1e-6f) accR / wSum else shortR
                var radG = if (wSum > 1e-6f) accG / wSum else shortG
                var radB = if (wSum > 1e-6f) accB / wSum else shortB
                if (lsGrid != null) {
                    lsGrid.sampleRgb(x * invW, ny, lsOut)
                    radR *= lsOut[0]
                    radG *= lsOut[1]
                    radB *= lsOut[2]
                }

                var wbR = radR * awb.gainR
                var wbG = radG * awb.gainG
                var wbB = radB * awb.gainB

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
                samples[sIdx++] = 0.2126f * linR + 0.7152f * linG + 0.0722f * linB
            }
        }
        return fitFromLuminanceSamples(samples)
    }

    /**
     * Fast pre-pass for Smart-Cache captures (`baseFrame` + optional `highlightRecoveryFrame`).
     */
    fun fitFromCachedRawFrame(
        baseFrame: RawFrameData,
        highlightRecoveryFrame: RawFrameData?,
        recoveryAlignment: FrameAlignmentOffset,
        lutR: FloatArray,
        lutG: FloatArray,
        lutB: FloatArray,
        invRecExp: Float,
        clipThresh: Float,
        gainR: Float,
        gainG: Float,
        gainB: Float,
        combinedMatrix: FloatArray,
        gridW: Int = 160,
        gridH: Int = 120
    ): AdaptiveToneCurve {
        val w = baseFrame.width
        val h = baseFrame.height
        val baseBuf = baseFrame.bayerDirectBuffer?.duplicate()?.order(ByteOrder.LITTLE_ENDIAN)?.asShortBuffer()
        val recBuf = highlightRecoveryFrame?.bayerDirectBuffer?.duplicate()?.order(ByteOrder.LITTLE_ENDIAN)?.asShortBuffer()
        val lutMax = (lutR.size - 1).toFloat()
        val m0 = combinedMatrix[0]; val m1 = combinedMatrix[1]; val m2 = combinedMatrix[2]
        val m3 = combinedMatrix[3]; val m4 = combinedMatrix[4]; val m5 = combinedMatrix[5]
        val m6 = combinedMatrix[6]; val m7 = combinedMatrix[7]; val m8 = combinedMatrix[8]

        val lsGrid = baseFrame.lensShadingGrid
        val lsOut = floatArrayOf(1f, 1f, 1f)
        val invW = 1f / max(1, w - 1)
        val invH = 1f / max(1, h - 1)

        val samples = FloatArray(gridW * gridH)
        var sIdx = 0
        for (gy in 0 until gridH) {
            val y = ((gy + 0.5f) * h / gridH).toInt().coerceIn(0, h - 1)
            val ny = y * invH
            for (gx in 0 until gridW) {
                val x = ((gx + 0.5f) * w / gridW).toInt().coerceIn(0, w - 1)
                val baseRgb = sampleQuadFast(baseFrame, baseBuf, x, y)
                val r0 = baseRgb[0]; val g0 = baseRgb[1]; val b0 = baseRgb[2]
                var radR = lutR[(r0 * lutMax).toInt().coerceIn(0, lutR.size - 1)]
                var radG = lutG[(g0 * lutMax).toInt().coerceIn(0, lutG.size - 1)]
                var radB = lutB[(b0 * lutMax).toInt().coerceIn(0, lutB.size - 1)]

                if (highlightRecoveryFrame != null &&
                    (r0 >= clipThresh - 0.04f || g0 >= clipThresh - 0.04f || b0 >= clipThresh - 0.04f)
                ) {
                    val recRgb = sampleQuadFast(
                        highlightRecoveryFrame,
                        recBuf,
                        x + recoveryAlignment.dx,
                        y + recoveryAlignment.dy
                    )
                    val rr = lutR[(recRgb[0] * lutMax).toInt().coerceIn(0, lutR.size - 1)] * invRecExp
                    val rg = lutG[(recRgb[1] * lutMax).toInt().coerceIn(0, lutG.size - 1)] * invRecExp
                    val rb = lutB[(recRgb[2] * lutMax).toInt().coerceIn(0, lutB.size - 1)] * invRecExp
                    val maxChan = max(r0, max(g0, b0))
                    val blend = ((maxChan - (clipThresh - 0.10f)) / 0.10f).coerceIn(0f, 1f)
                    radR = radR * (1f - blend) + rr * blend
                    radG = radG * (1f - blend) + rg * blend
                    radB = radB * (1f - blend) + rb * blend
                }

                if (lsGrid != null) {
                    lsGrid.sampleRgb(x * invW, ny, lsOut)
                    radR *= lsOut[0]
                    radG *= lsOut[1]
                    radB *= lsOut[2]
                }

                val wbR = radR * gainR
                val wbG = radG * gainG
                val wbB = radB * gainB
                val linR = max(0f, m0 * wbR + m1 * wbG + m2 * wbB)
                val linG = max(0f, m3 * wbR + m4 * wbG + m5 * wbB)
                val linB = max(0f, m6 * wbR + m7 * wbG + m8 * wbB)
                samples[sIdx++] = 0.2126f * linR + 0.7152f * linG + 0.0722f * linB
            }
        }
        return fitFromLuminanceSamples(samples)
    }

    private fun snrWeight(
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

    private fun sampleQuadFast(frame: RawFrameData, shortBuf: ShortBuffer?, qx: Int, qy: Int): FloatArray {
        val w = frame.width
        val h = frame.height
        val bayer = frame.bayerData
        if (bayer == null && shortBuf == null) {
            return RawDemosaicProcessor.sampleFrameQuadRgb(frame, qx, qy)
        }
        val blacks = frame.dynamicBlackLevels ?: frame.blackLevels
        val b0 = blacks.getOrElse(0) { 64f }
        val b1 = blacks.getOrElse(1) { 64f }
        val b2 = blacks.getOrElse(2) { 64f }
        val b3 = blacks.getOrElse(3) { 64f }
        val inv0 = 1f / max(1f, frame.whiteLevel - b0)
        val inv1 = 1f / max(1f, frame.whiteLevel - b1)
        val inv2 = 1f / max(1f, frame.whiteLevel - b2)
        val inv3 = 1f / max(1f, frame.whiteLevel - b3)

        val x0 = (qx and 0x7FFFFFFE).coerceIn(0, max(0, w - 2))
        val y0 = (qy and 0x7FFFFFFE).coerceIn(0, max(0, h - 2))
        val x1 = min(x0 + 1, w - 1)
        val y1 = min(y0 + 1, h - 1)

        val s00: Int; val s10: Int; val s01: Int; val s11: Int
        if (bayer != null) {
            s00 = bayer[y0 * w + x0].toInt() and 0xFFFF
            s10 = bayer[y0 * w + x1].toInt() and 0xFFFF
            s01 = bayer[y1 * w + x0].toInt() and 0xFFFF
            s11 = bayer[y1 * w + x1].toInt() and 0xFFFF
        } else {
            val sb = shortBuf!!
            s00 = sb.get(y0 * w + x0).toInt() and 0xFFFF
            s10 = sb.get(y0 * w + x1).toInt() and 0xFFFF
            s01 = sb.get(y1 * w + x0).toInt() and 0xFFFF
            s11 = sb.get(y1 * w + x1).toInt() and 0xFFFF
        }

        val p00 = ((s00 - b0) * inv0).coerceIn(0f, 1f)
        val p10 = ((s10 - b1) * inv1).coerceIn(0f, 1f)
        val p01 = ((s01 - b2) * inv2).coerceIn(0f, 1f)
        val p11 = ((s11 - b3) * inv3).coerceIn(0f, 1f)

        return when (frame.cfaPattern) {
            com.example.camera.ColorFilterArrangement.RGGB -> floatArrayOf(p00, (p10 + p01) * 0.5f, p11)
            com.example.camera.ColorFilterArrangement.GRBG -> floatArrayOf(p10, (p00 + p11) * 0.5f, p01)
            com.example.camera.ColorFilterArrangement.GBRG -> floatArrayOf(p01, (p00 + p11) * 0.5f, p10)
            com.example.camera.ColorFilterArrangement.BGGR -> floatArrayOf(p11, (p10 + p01) * 0.5f, p00)
        }
    }
}
