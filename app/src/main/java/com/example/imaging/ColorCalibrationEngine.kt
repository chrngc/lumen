package com.example.imaging

import com.example.camera.AwbCalibrationResult
import com.example.camera.AwbManualOverride
import com.example.camera.ColorFilterArrangement
import com.example.camera.FrameAlignmentOffset
import com.example.camera.RawFrameData
import com.example.camera.SensorProfile
import com.example.data.WhiteCalibrationProfile
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Physical Auto White Balance & Sensor Color Calibration engine.
 * Combines neutral/achromatic reference patch analysis across the linear demosaiced stack
 * with SENSOR_CALIBRATION_TRANSFORM1, SENSOR_COLOR_TRANSFORM1, and SENSOR_FORWARD_MATRIX1.
 */
object ColorCalibrationEngine {

    // CIE D50 XYZ -> Linear sRGB (Bradford adapted)
    private val XYZ_D50_TO_LINEAR_SRGB = floatArrayOf(
        3.1338561f, -1.6168667f, -0.4906146f,
        -0.9787684f, 1.9161415f, 0.0334540f,
        0.0719453f, -0.2289914f, 1.4052427f
    )

    sealed interface WhiteCalibrationOutcome {
        data class Success(val profile: WhiteCalibrationProfile) : WhiteCalibrationOutcome
        data class Failure(val reason: String) : WhiteCalibrationOutcome
    }

    fun calibrateFromReferencePatches(
        patchesRgb: List<FloatArray>,
        sensorProfile: SensorProfile?,
        hardwareNeutralPoint: FloatArray? = null,
        manualOverride: AwbManualOverride = AwbManualOverride()
    ): AwbCalibrationResult {
        // Anchor pre-balance gains from hardware neutral point (or typical D65 Bayer ratios)
        // so neutral gray detection evaluates true chromaticity instead of raw Bayer green imbalance.
        val hasHwNeutral = hardwareNeutralPoint != null && hardwareNeutralPoint.size >= 3
        val anchorR = if (hasHwNeutral) {
            (hardwareNeutralPoint!![1] / hardwareNeutralPoint[0].coerceAtLeast(0.05f)).coerceIn(0.65f, 3.2f)
        } else {
            1.85f
        }
        val anchorB = if (hasHwNeutral) {
            (hardwareNeutralPoint!![1] / hardwareNeutralPoint[2].coerceAtLeast(0.05f)).coerceIn(0.65f, 3.2f)
        } else {
            1.45f
        }

        // 1. Identify achromatic/neutral patches in pre-balanced linear space
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var weightSum = 0.0

        for (rgb in patchesRgb) {
            val r = rgb[0]
            val g = rgb[1]
            val b = rgb[2]
            val maxRaw = max(r, max(g, b))
            val minRaw = min(r, min(g, b))
            if (maxRaw >= 0.90f || minRaw <= 0.012f) continue

            val br = r * anchorR
            val bg = g
            val bb = b * anchorB
            val maxBal = max(br, max(bg, bb))
            val minBal = min(br, min(bg, bb))
            val chromaSpread = (maxBal - minBal) / max(0.01f, (br + bg + bb) / 3f)
            if (chromaSpread > 0.26f) continue

            val lum = 0.2126f * br + 0.7152f * bg + 0.0722f * bb
            // Prefer low-chroma midtone neutral surfaces after removing raw Bayer channel scaling
            val neutralityWeight = 1.0 / (0.02 + chromaSpread * chromaSpread * 16.0)
            val midtoneWeight = (1.0 - abs(lum - 0.40f).coerceIn(0f, 0.38f) * 1.8).coerceAtLeast(0.15)
            val w = neutralityWeight * midtoneWeight

            sumR += r * w
            sumG += g * w
            sumB += b * w
            weightSum += w
        }

        var gainR: Float
        var gainG = 1.0f
        var gainB: Float

        if (weightSum > 0.01) {
            val avgR = (sumR / weightSum).toFloat().coerceAtLeast(1e-4f)
            val avgG = (sumG / weightSum).toFloat().coerceAtLeast(1e-4f)
            val avgB = (sumB / weightSum).toFloat().coerceAtLeast(1e-4f)

            val rawPatchR = (avgG / avgR).coerceIn(0.65f, 3.2f)
            val rawPatchB = (avgG / avgB).coerceIn(0.65f, 3.2f)

            if (hasHwNeutral) {
                val clampedR = rawPatchR.coerceIn(anchorR * 0.86f, anchorR * 1.14f)
                val clampedB = rawPatchB.coerceIn(anchorB * 0.86f, anchorB * 1.14f)
                gainR = clampedR * 0.25f + anchorR * 0.75f
                gainB = clampedB * 0.25f + anchorB * 0.75f
            } else {
                gainR = rawPatchR
                gainB = rawPatchB
            }
        } else {
            gainR = anchorR
            gainB = anchorB
        }

        // Estimate physical Kelvin temperature & tint from channel gains
        val ratioRB = (gainR / gainB).coerceIn(0.4f, 2.8f)
        var kelvin = (5200f / ratioRB.coerceIn(0.55f, 1.85f)).roundToInt().coerceIn(2400, 8500)
        var tint = (((gainG - ((gainR + gainB) * 0.5f)) * 28f)).roundToInt().coerceIn(-50, 50)

        // Apply subtle manual fine-tune override if enabled
        if (manualOverride.isManual || manualOverride.temperatureOffsetKelvin != 0 || manualOverride.tintOffset != 0) {
            val tempScale = (manualOverride.temperatureOffsetKelvin / 5000f).coerceIn(-0.45f, 0.45f)
            val tintScale = (manualOverride.tintOffset / 100f).coerceIn(-0.5f, 0.5f)
            gainR = (gainR * (1f + tempScale * 0.55f)).coerceIn(0.5f, 4.0f)
            gainB = (gainB * (1f - tempScale * 0.55f)).coerceIn(0.5f, 4.0f)
            gainG = (gainG * (1f - tintScale * 0.35f)).coerceIn(0.6f, 1.8f)

            // Re-normalize so green stays near unity
            val invG = 1f / gainG
            gainR *= invG
            gainB *= invG
            gainG = 1f

            kelvin = (kelvin + manualOverride.temperatureOffsetKelvin).coerceIn(2200, 9500)
            tint = (tint + manualOverride.tintOffset).coerceIn(-50, 50)
        }

        val cameraToSrgb = buildCameraToLinearSrgbMatrix(sensorProfile)

        return AwbCalibrationResult(
            gainR = gainR,
            gainG = gainG,
            gainB = gainB,
            kelvin = kelvin,
            tint = tint,
            cameraToLinearSrgbMatrix = cameraToSrgb
        )
    }

    /**
     * Measures the residual color cast produced on a user-captured Pure White target frame
     * and computes luminance-preserving neutral correction multipliers saved for future captures.
     */
    fun computeWhiteCalibrationFromRawFrame(
        frame: RawFrameData,
        sensorProfile: SensorProfile?,
        manualOverride: AwbManualOverride = AwbManualOverride()
    ): WhiteCalibrationOutcome {
        val patches = extractReferencePatchesFromFrame(frame)
        val awb = calibrateFromReferencePatches(
            patchesRgb = patches,
            sensorProfile = sensorProfile,
            hardwareNeutralPoint = frame.neutralPoint,
            manualOverride = manualOverride
        )
        val m = awb.cameraToLinearSrgbMatrix

        val w = frame.width
        val h = frame.height
        val startX = (w * 0.36f).toInt().coerceIn(2, max(2, w - 4))
        val endX = (w * 0.64f).toInt().coerceIn(startX + 1, max(startX + 1, w - 2))
        val startY = (h * 0.36f).toInt().coerceIn(2, max(2, h - 4))
        val endY = (h * 0.64f).toInt().coerceIn(startY + 1, max(startY + 1, h - 2))

        val stepX = max(2, (endX - startX) / 14)
        val stepY = max(2, (endY - startY) / 14)

        var sumLinR = 0.0
        var sumLinG = 0.0
        var sumLinB = 0.0
        var validCount = 0
        var clippedCount = 0
        var darkCount = 0

        val lsOut = floatArrayOf(1f, 1f, 1f)
        val lsGrid = frame.lensShadingGrid
        var y = startY
        while (y < endY) {
            val ny = y.toFloat() / max(1, h - 1)
            var x = startX
            while (x < endX) {
                val rgb = RawDemosaicProcessor.sampleFrameQuadRgb(frame, x, y)
                val maxC = max(rgb[0], max(rgb[1], rgb[2]))
                val minC = min(rgb[0], min(rgb[1], rgb[2]))
                when {
                    maxC >= 0.94f -> clippedCount++
                    minC <= 0.025f -> darkCount++
                    else -> {
                        if (lsGrid != null) {
                            lsGrid.sampleRgb(x.toFloat() / max(1, w - 1), ny, lsOut)
                        } else {
                            lsOut[0] = 1f; lsOut[1] = 1f; lsOut[2] = 1f
                        }
                        val wbR = rgb[0] * lsOut[0] * awb.gainR
                        val wbG = rgb[1] * lsOut[1] * awb.gainG
                        val wbB = rgb[2] * lsOut[2] * awb.gainB
                        val linR = max(1e-4f, m[0] * wbR + m[1] * wbG + m[2] * wbB)
                        val linG = max(1e-4f, m[3] * wbR + m[4] * wbG + m[5] * wbB)
                        val linB = max(1e-4f, m[6] * wbR + m[7] * wbG + m[8] * wbB)
                        sumLinR += linR
                        sumLinG += linG
                        sumLinB += linB
                        validCount++
                    }
                }
                x += stepX
            }
            y += stepY
        }

        if (validCount < 12) {
            return if (clippedCount > darkCount) {
                WhiteCalibrationOutcome.Failure("White target overexposed — lower EV or aim at matte pure white")
            } else {
                WhiteCalibrationOutcome.Failure("White target too dark — aim at a well-lit pure white surface")
            }
        }

        val measR = (sumLinR / validCount).toFloat().coerceAtLeast(1e-4f)
        val measG = (sumLinG / validCount).toFloat().coerceAtLeast(1e-4f)
        val measB = (sumLinB / validCount).toFloat().coerceAtLeast(1e-4f)

        val lum = (0.2126f * measR + 0.7152f * measG + 0.0722f * measB).coerceAtLeast(1e-4f)
        val rawCorrR = (lum / measR).coerceIn(0.65f, 1.55f)
        val rawCorrG = (lum / measG).coerceIn(0.65f, 1.55f)
        val rawCorrB = (lum / measB).coerceIn(0.65f, 1.55f)

        val corrLum = (0.2126f * rawCorrR + 0.7152f * rawCorrG + 0.0722f * rawCorrB).coerceAtLeast(1e-4f)
        val corrR = rawCorrR / corrLum
        val corrG = rawCorrG / corrLum
        val corrB = rawCorrB / corrLum

        val measuredTintPct = (((measG / ((measR + measB) * 0.5f)) - 1.0f) * 100f)
            .roundToInt().coerceIn(-50, 50)

        return WhiteCalibrationOutcome.Success(
            WhiteCalibrationProfile(
                isCalibrated = true,
                corrR = corrR,
                corrG = corrG,
                corrB = corrB,
                measuredTintPercent = measuredTintPct,
                calibratedAtMs = System.currentTimeMillis()
            )
        )
    }

    /**
     * Constructs 3x3 Camera Linear RGB -> Linear sRGB matrix using:
     * ForwardMatrix1 (since WB gains already normalize camera-unit channel sensitivities)
     * or inverted ColorTransform1 * CalibrationTransform1 -> XYZ D50 -> Linear sRGB.
     */
    fun buildCameraToLinearSrgbMatrix(sensorProfile: SensorProfile?): FloatArray {
        if (sensorProfile == null) {
            return identity3x3()
        }

        val fwd = sensorProfile.forwardMatrix1
        val cal = sensorProfile.calibrationTransform1
        val col = sensorProfile.colorTransform1

        val camToXyz = if (!isNearlyIdentity(fwd) && isInvertible(fwd)) {
            // ForwardMatrix1 already transforms white-balanced camera RGB directly to XYZ D50
            fwd
        } else if (!isNearlyIdentity(col) && isInvertible(col)) {
            val invCol = invert3x3(col)
            val invCal = invert3x3(cal)
            if (invCol != null) {
                if (invCal != null) multiply3x3(invCol, invCal) else invCol
            } else {
                identity3x3()
            }
        } else {
            return identity3x3()
        }

        val camToSrgb = multiply3x3(XYZ_D50_TO_LINEAR_SRGB, camToXyz)
        // Normalize rows so neutral white (1,1,1) maps cleanly to (1,1,1)
        return normalizeMatrixRows(camToSrgb)
    }

    fun applyTemperatureTintShift(
        baseGainR: Float,
        baseGainG: Float,
        baseGainB: Float,
        tempDeltaKelvin: Int,
        tintDelta: Int
    ): FloatArray {
        val tempScale = (tempDeltaKelvin / 5000f).coerceIn(-0.45f, 0.45f)
        val tintScale = (tintDelta / 100f).coerceIn(-0.5f, 0.5f)
        var r = (baseGainR * (1f + tempScale * 0.55f)).coerceIn(0.4f, 4.5f)
        var b = (baseGainB * (1f - tempScale * 0.55f)).coerceIn(0.4f, 4.5f)
        val g = (baseGainG * (1f - tintScale * 0.35f)).coerceIn(0.6f, 1.8f)
        val invG = 1f / g
        r *= invG
        b *= invG
        return floatArrayOf(r, 1f, b)
    }

    private fun normalizeMatrixRows(m: FloatArray): FloatArray {
        val out = FloatArray(9)
        for (r in 0 until 3) {
            val rowSum = m[r * 3] + m[r * 3 + 1] + m[r * 3 + 2]
            if (abs(rowSum) < 0.05f) return identity3x3()
            val inv = 1f / rowSum
            out[r * 3] = m[r * 3] * inv
            out[r * 3 + 1] = m[r * 3 + 1] * inv
            out[r * 3 + 2] = m[r * 3 + 2] * inv
        }
        return out
    }

    private fun multiply3x3(a: FloatArray, b: FloatArray): FloatArray {
        val c = FloatArray(9)
        for (row in 0 until 3) {
            for (col in 0 until 3) {
                c[row * 3 + col] =
                    a[row * 3] * b[col] +
                    a[row * 3 + 1] * b[3 + col] +
                    a[row * 3 + 2] * b[6 + col]
            }
        }
        return c
    }

    private fun invert3x3(m: FloatArray): FloatArray? {
        val a00 = m[0]; val a01 = m[1]; val a02 = m[2]
        val a10 = m[3]; val a11 = m[4]; val a12 = m[5]
        val a20 = m[6]; val a21 = m[7]; val a22 = m[8]

        val c00 = a11 * a22 - a12 * a21
        val c01 = -(a10 * a22 - a12 * a20)
        val c02 = a10 * a21 - a11 * a20
        val det = a00 * c00 + a01 * c01 + a02 * c02
        if (abs(det) < 1e-6f) return null
        val invDet = 1f / det

        return floatArrayOf(
            c00 * invDet,
            (-(a01 * a22 - a02 * a21)) * invDet,
            (a01 * a12 - a02 * a11) * invDet,
            c01 * invDet,
            (a00 * a22 - a02 * a20) * invDet,
            (-(a00 * a12 - a02 * a10)) * invDet,
            c02 * invDet,
            (-(a00 * a21 - a01 * a20)) * invDet,
            (a00 * a11 - a01 * a10) * invDet
        )
    }

    private fun isInvertible(m: FloatArray): Boolean = invert3x3(m) != null

    private fun isNearlyIdentity(m: FloatArray): Boolean {
        val id = identity3x3()
        var diff = 0f
        for (i in 0 until 9) diff += abs(m[i] - id[i])
        return diff < 0.02f
    }

    private fun identity3x3(): FloatArray = floatArrayOf(
        1f, 0f, 0f,
        0f, 1f, 0f,
        0f, 0f, 1f
    )

    /**
     * Samples a grid of spatial reference patches directly from a RawFrameData at aligned coordinates
     * without allocating any full-frame intermediate FloatArray.
     */
    fun extractReferencePatchesFromFrame(
        frame: RawFrameData,
        alignment: FrameAlignmentOffset = FrameAlignmentOffset(0, 0),
        gridCols: Int = 24,
        gridRows: Int = 18
    ): List<FloatArray> {
        val w = frame.width
        val h = frame.height
        val patches = ArrayList<FloatArray>(gridCols * gridRows)
        val stepX = max(4, w / (gridCols + 1))
        val stepY = max(4, h / (gridRows + 1))
        val hasBayer = frame.bayerData != null || frame.bayerDirectBuffer != null

        val lsGrid = frame.lensShadingGrid
        val lsOut = floatArrayOf(1f, 1f, 1f)

        for (gy in 1..gridRows) {
            val baseCy = (gy * stepY).coerceIn(2, max(2, h - 4))
            val cy = (baseCy + alignment.dy).coerceIn(2, max(2, h - 4))
            val ny = cy.toFloat() / max(1, h - 1)
            for (gx in 1..gridCols) {
                val baseCx = (gx * stepX).coerceIn(2, max(2, w - 4))
                val cx = (baseCx + alignment.dx).coerceIn(2, max(2, w - 4))

                var rAcc = 0f
                var gAcc = 0f
                var bAcc = 0f
                var samples = 0
                if (hasBayer) {
                    // Average a 4x4 Bayer region (4 quads) to suppress shot noise cleanly
                    for (dy in 0..2 step 2) {
                        for (dx in 0..2 step 2) {
                            val rgb = RawDemosaicProcessor.sampleFrameQuadRgb(frame, cx + dx, cy + dy)
                            rAcc += rgb[0]
                            gAcc += rgb[1]
                            bAcc += rgb[2]
                            samples++
                        }
                    }
                } else {
                    for (dy in 0..1) {
                        for (dx in 0..1) {
                            val rgb = RawDemosaicProcessor.sampleFrameQuadRgb(frame, cx + dx, cy + dy)
                            rAcc += rgb[0]
                            gAcc += rgb[1]
                            bAcc += rgb[2]
                            samples++
                        }
                    }
                }
                val inv = 1f / max(1, samples)
                if (lsGrid != null) {
                    lsGrid.sampleRgb(cx.toFloat() / max(1, w - 1), ny, lsOut)
                } else {
                    lsOut[0] = 1f; lsOut[1] = 1f; lsOut[2] = 1f
                }
                patches.add(
                    floatArrayOf(
                        (rAcc * inv * lsOut[0]).coerceAtLeast(0f),
                        (gAcc * inv * lsOut[1]).coerceAtLeast(0f),
                        (bAcc * inv * lsOut[2]).coerceAtLeast(0f)
                    )
                )
            }
        }
        return patches
    }

    fun extractReferencePatches(
        normFrame: FloatArray,
        width: Int,
        height: Int,
        isBayer: Boolean,
        cfa: ColorFilterArrangement,
        gridCols: Int = 24,
        gridRows: Int = 18
    ): List<FloatArray> {
        val patches = ArrayList<FloatArray>(gridCols * gridRows)
        val stepX = max(4, width / (gridCols + 1))
        val stepY = max(4, height / (gridRows + 1))

        for (gy in 1..gridRows) {
            val cy = (gy * stepY).coerceIn(2, max(2, height - 4))
            for (gx in 1..gridCols) {
                val cx = (gx * stepX).coerceIn(2, max(2, width - 4))
                var rAcc = 0f
                var gAcc = 0f
                var bAcc = 0f
                var samples = 0
                if (isBayer) {
                    // Average a 4x4 Bayer region (4 quads) to suppress shot noise cleanly
                    for (dy in 0..2 step 2) {
                        for (dx in 0..2 step 2) {
                            val rgb = RawDemosaicProcessor.sampleBayerQuadRgb(
                                normFrame, width, height, cfa, cx + dx, cy + dy
                            )
                            rAcc += rgb[0]
                            gAcc += rgb[1]
                            bAcc += rgb[2]
                            samples++
                        }
                    }
                } else {
                    for (dy in 0..1) {
                        for (dx in 0..1) {
                            val idx = ((cy + dy).coerceIn(0, height - 1) * width + (cx + dx).coerceIn(0, width - 1)) * 3
                            rAcc += normFrame[idx]
                            gAcc += normFrame[idx + 1]
                            bAcc += normFrame[idx + 2]
                            samples++
                        }
                    }
                }
                val inv = 1f / max(1, samples)
                patches.add(floatArrayOf(rAcc * inv, gAcc * inv, bAcc * inv))
            }
        }
        return patches
    }
}
