package com.example.imaging

import com.example.camera.ColorFilterArrangement
import com.example.camera.FrameAlignmentOffset
import com.example.camera.RawFrameData
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Performs black-level subtraction, white-level normalization, and Malvar-He-Cutler (5x5)
 * gradient-corrected linear demosaicing strip-by-strip directly from 16-bit Bayer ShortArray
 * or direct native ByteBuffer (zero spatial smoothing/sharpening kernels, zero full-frame FloatArray allocations).
 */
object RawDemosaicProcessor {

    /**
     * Kept for small-buffer / unit-test inspection; production HDR pipeline uses strip-level
     * [demosaicFrameStripAligned] to keep peak heap minimal on 50MP sensors.
     */
    fun readNormalizedBayerRowBuffer(
        bayer: ShortArray,
        width: Int,
        height: Int,
        cfa: ColorFilterArrangement,
        blackLevels: FloatArray,
        whiteLevel: Float
    ): FloatArray {
        val out = FloatArray(width * height)
        val b0 = blackLevels.getOrElse(0) { 64f }
        val b1 = blackLevels.getOrElse(1) { 64f }
        val b2 = blackLevels.getOrElse(2) { 64f }
        val b3 = blackLevels.getOrElse(3) { 64f }

        val invRange0 = 1.0f / max(1f, whiteLevel - b0)
        val invRange1 = 1.0f / max(1f, whiteLevel - b1)
        val invRange2 = 1.0f / max(1f, whiteLevel - b2)
        val invRange3 = 1.0f / max(1f, whiteLevel - b3)

        for (y in 0 until height) {
            val rowOff = y * width
            val yParity = y and 1
            for (x in 0 until width) {
                val idx = rowOff + x
                val raw = (bayer[idx].toInt() and 0xFFFF).toFloat()
                val quadIdx = (yParity shl 1) or (x and 1)
                val norm = when (quadIdx) {
                    0 -> (raw - b0) * invRange0
                    1 -> (raw - b1) * invRange1
                    2 -> (raw - b2) * invRange2
                    else -> (raw - b3) * invRange3
                }
                out[idx] = norm.coerceIn(0f, 1f)
            }
        }
        return out
    }

    private fun sampleNormalizedBayerClamped(
        bayer: ShortArray,
        w: Int,
        h: Int,
        winStartY: Int,
        winEndY: Int,
        x: Int,
        y: Int,
        blackLevels: FloatArray,
        invRanges: FloatArray
    ): Float {
        val cx = when {
            x < 0 -> -x
            x >= w -> 2 * w - 2 - x
            else -> x
        }.coerceIn(0, w - 1)
        val cy = when {
            y < 0 -> -y
            y >= h -> 2 * h - 2 - y
            else -> y
        }.coerceIn(winStartY, winEndY)
        val quadIdx = ((cy and 1) shl 1) or (cx and 1)
        val raw = (bayer[(cy - winStartY) * w + cx].toInt() and 0xFFFF).toFloat()
        return ((raw - blackLevels[quadIdx]) * invRanges[quadIdx]).coerceIn(0f, 1f)
    }

    private fun sampleClamped(norm: FloatArray, w: Int, h: Int, x: Int, y: Int): Float {
        val cx = when {
            x < 0 -> -x
            x >= w -> 2 * w - 2 - x
            else -> x
        }.coerceIn(0, w - 1)
        val cy = when {
            y < 0 -> -y
            y >= h -> 2 * h - 2 - y
            else -> y
        }.coerceIn(0, h - 1)
        return norm[cy * w + cx]
    }

    /**
     * Returns CFA channel at (x, y): 0 = R, 1 = G (in R row), 2 = G (in B row), 3 = B
     */
    fun cfaChannelAt(cfa: ColorFilterArrangement, x: Int, y: Int): Int {
        val xEven = (x and 1) == 0
        val yEven = (y and 1) == 0
        return when (cfa) {
            ColorFilterArrangement.RGGB -> when {
                yEven && xEven -> 0
                yEven && !xEven -> 1
                !yEven && xEven -> 2
                else -> 3
            }
            ColorFilterArrangement.GRBG -> when {
                yEven && xEven -> 1
                yEven && !xEven -> 0
                !yEven && xEven -> 3
                else -> 2
            }
            ColorFilterArrangement.GBRG -> when {
                yEven && xEven -> 2
                yEven && !xEven -> 3
                !yEven && xEven -> 0
                else -> 1
            }
            ColorFilterArrangement.BGGR -> when {
                yEven && xEven -> 3
                yEven && !xEven -> 2
                !yEven && xEven -> 1
                else -> 0
            }
        }
    }

    /**
     * Strip-based demosaicing directly from RawFrameData (Bayer ShortArray, direct native ByteBuffer,
     * YUV fallback, or RGB) with optional alignment shift (dx, dy) so output row [ly] aligns with
     * reference row [startY + ly].
     */
    fun demosaicFrameStripAligned(
        frame: RawFrameData,
        startY: Int,
        endY: Int,
        alignment: FrameAlignmentOffset,
        outRgb: FloatArray,
        scratchShortBuffer: ShortArray? = null
    ) {
        val w = frame.width
        val h = frame.height
        val rows = endY - startY
        if (rows <= 0 || w <= 0) return
        val dx = alignment.dx
        val dy = alignment.dy

        val bayerArray: ShortArray?
        val winStartY: Int
        val winEndY: Int

        if (frame.bayerData != null) {
            bayerArray = frame.bayerData
            winStartY = 0
            winEndY = h - 1
        } else if (frame.bayerDirectBuffer != null) {
            val firstSrcY = (startY + dy).coerceIn(0, h - 1)
            val lastSrcY = (endY - 1 + dy).coerceIn(0, h - 1)
            val minSrcY = min(firstSrcY, lastSrcY)
            val maxSrcY = max(firstSrcY, lastSrcY)
            winStartY = (minSrcY - 3).coerceAtLeast(0)
            winEndY = (maxSrcY + 3).coerceAtMost(h - 1)
            val winRows = winEndY - winStartY + 1
            val winShortCount = winRows * w
            val extracted = if (scratchShortBuffer != null && scratchShortBuffer.size >= winShortCount) {
                scratchShortBuffer
            } else {
                ShortArray(winShortCount)
            }
            val sb = frame.bayerDirectBuffer.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            sb.position(winStartY * w)
            sb.get(extracted, 0, winShortCount)
            bayerArray = extracted
        } else {
            bayerArray = null
            winStartY = 0
            winEndY = 0
        }

        if (bayerArray != null) {
            val blacks = frame.dynamicBlackLevels ?: frame.blackLevels
            val b0 = blacks.getOrElse(0) { 64f }
            val b1 = blacks.getOrElse(1) { 64f }
            val b2 = blacks.getOrElse(2) { 64f }
            val b3 = blacks.getOrElse(3) { 64f }
            val i0 = 1f / max(1f, frame.whiteLevel - b0)
            val i1 = 1f / max(1f, frame.whiteLevel - b1)
            val i2 = 1f / max(1f, frame.whiteLevel - b2)
            val i3 = 1f / max(1f, frame.whiteLevel - b3)
            val bArr = floatArrayOf(b0, b1, b2, b3)
            val invArr = floatArrayOf(i0, i1, i2, i3)
            val cfa = frame.cfaPattern

            for (ly in 0 until rows) {
                val sy = (startY + ly + dy).coerceIn(0, h - 1)
                val outRowOff = ly * w * 3
                val interiorY = (sy in 2 until (h - 2)) && (sy - 2 >= winStartY) && (sy + 2 <= winEndY)
                val q0 = (sy and 1) shl 1
                val qm1 = ((sy - 1) and 1) shl 1
                val qp1 = ((sy + 1) and 1) shl 1
                val ym2 = (sy - 2 - winStartY) * w
                val ym1 = (sy - 1 - winStartY) * w
                val y0 = (sy - winStartY) * w
                val yp1 = (sy + 1 - winStartY) * w
                val yp2 = (sy + 2 - winStartY) * w

                for (x in 0 until w) {
                    val sx = (x + dx).coerceIn(0, w - 1)
                    val interior = interiorY && (sx in 2 until (w - 2))

                    val c: Float
                    val n1: Float; val s1: Float; val w1: Float; val e1: Float
                    val n2: Float; val s2: Float; val w2: Float; val e2: Float
                    val nw: Float; val ne: Float; val sw: Float; val se: Float

                    if (interior) {
                        val qx = sx and 1
                        val qxm1 = (sx - 1) and 1
                        val qxp1 = (sx + 1) and 1

                        val qC = q0 or qx
                        val qN1 = qm1 or qx
                        val qS1 = qp1 or qx
                        val qW1 = q0 or qxm1
                        val qE1 = q0 or qxp1
                        val qNW = qm1 or qxm1
                        val qNE = qm1 or qxp1
                        val qSW = qp1 or qxm1
                        val qSE = qp1 or qxp1

                        c = (((bayerArray[y0 + sx].toInt() and 0xFFFF) - bArr[qC]) * invArr[qC]).coerceIn(0f, 1f)
                        n1 = (((bayerArray[ym1 + sx].toInt() and 0xFFFF) - bArr[qN1]) * invArr[qN1]).coerceIn(0f, 1f)
                        s1 = (((bayerArray[yp1 + sx].toInt() and 0xFFFF) - bArr[qS1]) * invArr[qS1]).coerceIn(0f, 1f)
                        w1 = (((bayerArray[y0 + sx - 1].toInt() and 0xFFFF) - bArr[qW1]) * invArr[qW1]).coerceIn(0f, 1f)
                        e1 = (((bayerArray[y0 + sx + 1].toInt() and 0xFFFF) - bArr[qE1]) * invArr[qE1]).coerceIn(0f, 1f)
                        n2 = (((bayerArray[ym2 + sx].toInt() and 0xFFFF) - bArr[qC]) * invArr[qC]).coerceIn(0f, 1f)
                        s2 = (((bayerArray[yp2 + sx].toInt() and 0xFFFF) - bArr[qC]) * invArr[qC]).coerceIn(0f, 1f)
                        w2 = (((bayerArray[y0 + sx - 2].toInt() and 0xFFFF) - bArr[qC]) * invArr[qC]).coerceIn(0f, 1f)
                        e2 = (((bayerArray[y0 + sx + 2].toInt() and 0xFFFF) - bArr[qC]) * invArr[qC]).coerceIn(0f, 1f)
                        nw = (((bayerArray[ym1 + sx - 1].toInt() and 0xFFFF) - bArr[qNW]) * invArr[qNW]).coerceIn(0f, 1f)
                        ne = (((bayerArray[ym1 + sx + 1].toInt() and 0xFFFF) - bArr[qNE]) * invArr[qNE]).coerceIn(0f, 1f)
                        sw = (((bayerArray[yp1 + sx - 1].toInt() and 0xFFFF) - bArr[qSW]) * invArr[qSW]).coerceIn(0f, 1f)
                        se = (((bayerArray[yp1 + sx + 1].toInt() and 0xFFFF) - bArr[qSE]) * invArr[qSE]).coerceIn(0f, 1f)
                    } else {
                        c = sampleNormalizedBayerClamped(bayerArray, w, h, winStartY, winEndY, sx, sy, bArr, invArr)
                        n1 = sampleNormalizedBayerClamped(bayerArray, w, h, winStartY, winEndY, sx, sy - 1, bArr, invArr)
                        s1 = sampleNormalizedBayerClamped(bayerArray, w, h, winStartY, winEndY, sx, sy + 1, bArr, invArr)
                        w1 = sampleNormalizedBayerClamped(bayerArray, w, h, winStartY, winEndY, sx - 1, sy, bArr, invArr)
                        e1 = sampleNormalizedBayerClamped(bayerArray, w, h, winStartY, winEndY, sx + 1, sy, bArr, invArr)
                        n2 = sampleNormalizedBayerClamped(bayerArray, w, h, winStartY, winEndY, sx, sy - 2, bArr, invArr)
                        s2 = sampleNormalizedBayerClamped(bayerArray, w, h, winStartY, winEndY, sx, sy + 2, bArr, invArr)
                        w2 = sampleNormalizedBayerClamped(bayerArray, w, h, winStartY, winEndY, sx - 2, sy, bArr, invArr)
                        e2 = sampleNormalizedBayerClamped(bayerArray, w, h, winStartY, winEndY, sx + 2, sy, bArr, invArr)
                        nw = sampleNormalizedBayerClamped(bayerArray, w, h, winStartY, winEndY, sx - 1, sy - 1, bArr, invArr)
                        ne = sampleNormalizedBayerClamped(bayerArray, w, h, winStartY, winEndY, sx + 1, sy - 1, bArr, invArr)
                        sw = sampleNormalizedBayerClamped(bayerArray, w, h, winStartY, winEndY, sx - 1, sy + 1, bArr, invArr)
                        se = sampleNormalizedBayerClamped(bayerArray, w, h, winStartY, winEndY, sx + 1, sy + 1, bArr, invArr)
                    }

                    val r: Float; val g: Float; val b: Float
                    when (cfaChannelAt(cfa, sx, sy)) {
                        0 -> {
                            r = c
                            g = ((4f * c + 2f * (n1 + s1 + w1 + e1) - (n2 + s2 + w2 + e2)) * 0.125f).coerceIn(0f, 1f)
                            b = ((6f * c + 2f * (nw + ne + sw + se) - 1.5f * (n2 + s2 + w2 + e2)) * 0.125f).coerceIn(0f, 1f)
                        }
                        1 -> {
                            r = ((5f * c + 4f * (w1 + e1) - (nw + ne + sw + se + w2 + e2) + 0.5f * (n2 + s2)) * 0.125f).coerceIn(0f, 1f)
                            g = c
                            b = ((5f * c + 4f * (n1 + s1) - (nw + ne + sw + se + n2 + s2) + 0.5f * (w2 + e2)) * 0.125f).coerceIn(0f, 1f)
                        }
                        2 -> {
                            r = ((5f * c + 4f * (n1 + s1) - (nw + ne + sw + se + n2 + s2) + 0.5f * (w2 + e2)) * 0.125f).coerceIn(0f, 1f)
                            g = c
                            b = ((5f * c + 4f * (w1 + e1) - (nw + ne + sw + se + w2 + e2) + 0.5f * (n2 + s2)) * 0.125f).coerceIn(0f, 1f)
                        }
                        else -> {
                            r = ((6f * c + 2f * (nw + ne + sw + se) - 1.5f * (n2 + s2 + w2 + e2)) * 0.125f).coerceIn(0f, 1f)
                            g = ((4f * c + 2f * (n1 + s1 + w1 + e1) - (n2 + s2 + w2 + e2)) * 0.125f).coerceIn(0f, 1f)
                            b = c
                        }
                    }

                    val outIdx = outRowOff + x * 3
                    outRgb[outIdx] = r
                    outRgb[outIdx + 1] = g
                    outRgb[outIdx + 2] = b
                }
            }
            return
        }

        val yuv = frame.yuvFallback
        if (yuv != null) {
            val yBytes = yuv.yBytes
            val uBytes = yuv.uBytes
            val vBytes = yuv.vBytes
            val yStride = yuv.yRowStride
            val uvStride = yuv.uvRowStride
            val uvPixStride = yuv.uvPixelStride

            for (ly in 0 until rows) {
                val sy = (startY + ly + dy).coerceIn(0, h - 1)
                val yRowOff = sy * yStride
                val uvRowOff = (sy / 2) * uvStride
                val outRowOff = ly * w * 3
                for (x in 0 until w) {
                    val sx = (x + dx).coerceIn(0, w - 1)
                    val yIdx = yRowOff + sx
                    val yVal = if (yIdx in yBytes.indices) (yBytes[yIdx].toInt() and 0xFF) / 255f else 0f
                    val uvIdx = uvRowOff + (sx / 2) * uvPixStride
                    val uVal = if (uvIdx in uBytes.indices) ((uBytes[uvIdx].toInt() and 0xFF) - 128) / 255f else 0f
                    val vVal = if (uvIdx in vBytes.indices) ((vBytes[uvIdx].toInt() and 0xFF) - 128) / 255f else 0f

                    val rSrgb = (yVal + 1.402f * vVal).coerceIn(0f, 1f)
                    val gSrgb = (yVal - 0.344136f * uVal - 0.714136f * vVal).coerceIn(0f, 1f)
                    val bSrgb = (yVal + 1.772f * uVal).coerceIn(0f, 1f)

                    val outIdx = outRowOff + x * 3
                    outRgb[outIdx] = srgbToLinear(rSrgb)
                    outRgb[outIdx + 1] = srgbToLinear(gSrgb)
                    outRgb[outIdx + 2] = srgbToLinear(bSrgb)
                }
            }
            return
        }

        val rgb = frame.linearRgbFallback
        if (rgb != null) {
            for (ly in 0 until rows) {
                val sy = (startY + ly + dy).coerceIn(0, h - 1)
                val outRowOff = ly * w * 3
                for (x in 0 until w) {
                    val sx = (x + dx).coerceIn(0, w - 1)
                    val sIdx = (sy * w + sx) * 3
                    val dIdx = outRowOff + x * 3
                    outRgb[dIdx] = rgb[sIdx]
                    outRgb[dIdx + 1] = rgb[sIdx + 1]
                    outRgb[dIdx + 2] = rgb[sIdx + 2]
                }
            }
        }
    }

    fun demosaicStripMalvarHeCutler(
        normBayer: FloatArray,
        width: Int,
        height: Int,
        cfa: ColorFilterArrangement,
        startY: Int,
        endY: Int,
        outRgb: FloatArray
    ) {
        val stripRows = endY - startY
        for (ly in 0 until stripRows) {
            val y = startY + ly
            val outRowOff = ly * width * 3
            val interiorY = y in 2 until (height - 2)

            for (x in 0 until width) {
                val interior = interiorY && (x in 2 until (width - 2))
                val c = if (interior) {
                    normBayer[y * width + x]
                } else {
                    sampleClamped(normBayer, width, height, x, y)
                }

                val n1: Float; val s1: Float; val w1: Float; val e1: Float
                val n2: Float; val s2: Float; val w2: Float; val e2: Float
                val nw: Float; val ne: Float; val sw: Float; val se: Float

                if (interior) {
                    val ym2 = (y - 2) * width
                    val ym1 = (y - 1) * width
                    val y0 = y * width
                    val yp1 = (y + 1) * width
                    val yp2 = (y + 2) * width

                    n1 = normBayer[ym1 + x]
                    s1 = normBayer[yp1 + x]
                    w1 = normBayer[y0 + x - 1]
                    e1 = normBayer[y0 + x + 1]
                    n2 = normBayer[ym2 + x]
                    s2 = normBayer[yp2 + x]
                    w2 = normBayer[y0 + x - 2]
                    e2 = normBayer[y0 + x + 2]
                    nw = normBayer[ym1 + x - 1]
                    ne = normBayer[ym1 + x + 1]
                    sw = normBayer[yp1 + x - 1]
                    se = normBayer[yp1 + x + 1]
                } else {
                    n1 = sampleClamped(normBayer, width, height, x, y - 1)
                    s1 = sampleClamped(normBayer, width, height, x, y + 1)
                    w1 = sampleClamped(normBayer, width, height, x - 1, y)
                    e1 = sampleClamped(normBayer, width, height, x + 1, y)
                    n2 = sampleClamped(normBayer, width, height, x, y - 2)
                    s2 = sampleClamped(normBayer, width, height, x, y + 2)
                    w2 = sampleClamped(normBayer, width, height, x - 2, y)
                    e2 = sampleClamped(normBayer, width, height, x + 2, y)
                    nw = sampleClamped(normBayer, width, height, x - 1, y - 1)
                    ne = sampleClamped(normBayer, width, height, x + 1, y - 1)
                    sw = sampleClamped(normBayer, width, height, x - 1, y + 1)
                    se = sampleClamped(normBayer, width, height, x + 1, y + 1)
                }

                val r: Float; val g: Float; val b: Float
                when (cfaChannelAt(cfa, x, y)) {
                    0 -> {
                        r = c
                        g = ((4f * c + 2f * (n1 + s1 + w1 + e1) - (n2 + s2 + w2 + e2)) * 0.125f).coerceIn(0f, 1f)
                        b = ((6f * c + 2f * (nw + ne + sw + se) - 1.5f * (n2 + s2 + w2 + e2)) * 0.125f).coerceIn(0f, 1f)
                    }
                    1 -> {
                        r = ((5f * c + 4f * (w1 + e1) - (nw + ne + sw + se + w2 + e2) + 0.5f * (n2 + s2)) * 0.125f).coerceIn(0f, 1f)
                        g = c
                        b = ((5f * c + 4f * (n1 + s1) - (nw + ne + sw + se + n2 + s2) + 0.5f * (w2 + e2)) * 0.125f).coerceIn(0f, 1f)
                    }
                    2 -> {
                        r = ((5f * c + 4f * (n1 + s1) - (nw + ne + sw + se + n2 + s2) + 0.5f * (w2 + e2)) * 0.125f).coerceIn(0f, 1f)
                        g = c
                        b = ((5f * c + 4f * (w1 + e1) - (nw + ne + sw + se + w2 + e2) + 0.5f * (n2 + s2)) * 0.125f).coerceIn(0f, 1f)
                    }
                    else -> {
                        r = ((6f * c + 2f * (nw + ne + sw + se) - 1.5f * (n2 + s2 + w2 + e2)) * 0.125f).coerceIn(0f, 1f)
                        g = ((4f * c + 2f * (n1 + s1 + w1 + e1) - (n2 + s2 + w2 + e2)) * 0.125f).coerceIn(0f, 1f)
                        b = c
                    }
                }

                val outIdx = outRowOff + x * 3
                outRgb[outIdx] = r
                outRgb[outIdx + 1] = g
                outRgb[outIdx + 2] = b
            }
        }
    }

    fun normalizeFrame(frame: RawFrameData): FloatArray {
        val bayer = frame.bayerData
        if (bayer != null) {
            val effectiveBlacks = frame.dynamicBlackLevels ?: frame.blackLevels
            return readNormalizedBayerRowBuffer(
                bayer = bayer,
                width = frame.width,
                height = frame.height,
                cfa = frame.cfaPattern,
                blackLevels = effectiveBlacks,
                whiteLevel = frame.whiteLevel
            )
        }
        return frame.linearRgbFallback ?: FloatArray(frame.width * frame.height * 3)
    }

    fun sampleBayerQuadRgb(
        normBayer: FloatArray,
        width: Int,
        height: Int,
        cfa: ColorFilterArrangement,
        qx: Int,
        qy: Int
    ): FloatArray {
        val x0 = (qx and 0x7FFFFFFE).coerceIn(0, max(0, width - 2))
        val y0 = (qy and 0x7FFFFFFE).coerceIn(0, max(0, height - 2))
        val p00 = normBayer[y0 * width + x0]
        val p10 = normBayer[y0 * width + min(x0 + 1, width - 1)]
        val p01 = normBayer[min(y0 + 1, height - 1) * width + x0]
        val p11 = normBayer[min(y0 + 1, height - 1) * width + min(x0 + 1, width - 1)]

        return when (cfa) {
            ColorFilterArrangement.RGGB -> floatArrayOf(p00, (p10 + p01) * 0.5f, p11)
            ColorFilterArrangement.GRBG -> floatArrayOf(p10, (p00 + p11) * 0.5f, p01)
            ColorFilterArrangement.GBRG -> floatArrayOf(p01, (p00 + p11) * 0.5f, p10)
            ColorFilterArrangement.BGGR -> floatArrayOf(p11, (p10 + p01) * 0.5f, p00)
        }
    }

    fun sampleFrameQuadRgb(
        frame: RawFrameData,
        qx: Int,
        qy: Int
    ): FloatArray {
        val w = frame.width
        val h = frame.height
        val bayer = frame.bayerData
        val bayerBuf = frame.bayerDirectBuffer
        if (bayer != null || bayerBuf != null) {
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
                val sb = bayerBuf!!.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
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
                ColorFilterArrangement.RGGB -> floatArrayOf(p00, (p10 + p01) * 0.5f, p11)
                ColorFilterArrangement.GRBG -> floatArrayOf(p10, (p00 + p11) * 0.5f, p01)
                ColorFilterArrangement.GBRG -> floatArrayOf(p01, (p00 + p11) * 0.5f, p10)
                ColorFilterArrangement.BGGR -> floatArrayOf(p11, (p10 + p01) * 0.5f, p00)
            }
        }

        val yuv = frame.yuvFallback
        if (yuv != null) {
            val sx = qx.coerceIn(0, w - 1)
            val sy = qy.coerceIn(0, h - 1)
            val yIdx = sy * yuv.yRowStride + sx
            val uvIdx = (sy / 2) * yuv.uvRowStride + (sx / 2) * yuv.uvPixelStride
            val yVal = if (yIdx in yuv.yBytes.indices) (yuv.yBytes[yIdx].toInt() and 0xFF) / 255f else 0f
            val uVal = if (uvIdx in yuv.uBytes.indices) ((yuv.uBytes[uvIdx].toInt() and 0xFF) - 128) / 255f else 0f
            val vVal = if (uvIdx in yuv.vBytes.indices) ((yuv.vBytes[uvIdx].toInt() and 0xFF) - 128) / 255f else 0f
            return floatArrayOf(
                srgbToLinear((yVal + 1.402f * vVal).coerceIn(0f, 1f)),
                srgbToLinear((yVal - 0.344136f * uVal - 0.714136f * vVal).coerceIn(0f, 1f)),
                srgbToLinear((yVal + 1.772f * uVal).coerceIn(0f, 1f))
            )
        }

        val rgb = frame.linearRgbFallback ?: return floatArrayOf(0f, 0f, 0f)
        val sx = qx.coerceIn(0, w - 1)
        val sy = qy.coerceIn(0, h - 1)
        val idx = (sy * w + sx) * 3
        return floatArrayOf(rgb[idx], rgb[idx + 1], rgb[idx + 2])
    }

    private fun srgbToLinear(c: Float): Float {
        return if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
    }
}
