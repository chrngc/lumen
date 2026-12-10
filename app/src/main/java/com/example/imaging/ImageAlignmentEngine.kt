package com.example.imaging

import com.example.camera.FrameAlignmentOffset
import com.example.camera.RawFrameData
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Exposure-invariant spatial stack alignment using Ward's Median Threshold Bitmap (MTB)
 * & gradient-edge correlation across a coarse-to-fine pyramid.
 * Aligns every frame in an exposure stack onto the reference frame without extra full-res allocations.
 */
object ImageAlignmentEngine {

    private const val PYRAMID_TARGET_WIDTH = 480
    private const val MAX_SEARCH_RADIUS_FULL_PX = 40

    /**
     * Computes integer pixel translation (dx, dy) for each frame relative to [referenceIndex].
     * Positive (dx, dy) means sampling (x + dx, y + dy) in frame i matches (x, y) in reference frame.
     */
    fun computeStackAlignments(
        frames: List<RawFrameData>,
        referenceIndex: Int = frames.size / 2
    ): List<FrameAlignmentOffset> {
        if (frames.size <= 1) return List(frames.size) { FrameAlignmentOffset(0, 0) }
        val refFrame = frames[referenceIndex]
        val w = refFrame.width
        val h = refFrame.height
        if (w < 32 || h < 32) return List(frames.size) { FrameAlignmentOffset(0, 0) }

        val scale = max(1, w / PYRAMID_TARGET_WIDTH)
        val pw = (w / scale).coerceAtLeast(16)
        val ph = (h / scale).coerceAtLeast(16)

        val refLuma = extractDownsampledLuma(refFrame, pw, ph, scale)
        val refEdge = computeGradientBitmask(refLuma, pw, ph)

        return frames.mapIndexed { idx, frame ->
            if (idx == referenceIndex || frame.width != w || frame.height != h) {
                FrameAlignmentOffset(0, 0)
            } else {
                val targetLuma = extractDownsampledLuma(frame, pw, ph, scale)
                val targetEdge = computeGradientBitmask(targetLuma, pw, ph)
                val (coarseDx, coarseDy) = findBestShift(
                    refMask = refEdge,
                    targetMask = targetEdge,
                    w = pw,
                    h = ph,
                    centerDx = 0,
                    centerDy = 0,
                    radius = max(4, MAX_SEARCH_RADIUS_FULL_PX / scale)
                )

                // Refine at full resolution around (coarseDx * scale, coarseDy * scale)
                refineShiftFullRes(
                    refFrame = refFrame,
                    targetFrame = frame,
                    initDx = coarseDx * scale,
                    initDy = coarseDy * scale,
                    searchRadius = min(2, scale)
                )
            }
        }
    }

    private fun extractDownsampledLuma(
        frame: RawFrameData,
        pw: Int,
        ph: Int,
        scale: Int
    ): FloatArray {
        val out = FloatArray(pw * ph)
        val w = frame.width
        val h = frame.height

        val bayer = frame.bayerData
        if (bayer != null) {
            val blacks = frame.dynamicBlackLevels ?: frame.blackLevels
            val avgBlack = blacks.average().toFloat()
            val invRange = 1f / max(1f, frame.whiteLevel - avgBlack)
            for (py in 0 until ph) {
                val sy = (py * scale).coerceIn(0, h - 2) and 0x7FFFFFFE
                val rowOff = sy * w
                val outOff = py * pw
                for (px in 0 until pw) {
                    val sx = (px * scale).coerceIn(0, w - 2) and 0x7FFFFFFE
                    val s00 = ((bayer[rowOff + sx].toInt() and 0xFFFF) - avgBlack) * invRange
                    val s10 = ((bayer[rowOff + sx + 1].toInt() and 0xFFFF) - avgBlack) * invRange
                    val s01 = ((bayer[rowOff + w + sx].toInt() and 0xFFFF) - avgBlack) * invRange
                    val s11 = ((bayer[rowOff + w + sx + 1].toInt() and 0xFFFF) - avgBlack) * invRange
                    out[outOff + px] = ((s00 + s10 + s01 + s11) * 0.25f).coerceIn(0f, 1f)
                }
            }
            return out
        }

        val bayerBuf = frame.bayerDirectBuffer
        if (bayerBuf != null) {
            val blacks = frame.dynamicBlackLevels ?: frame.blackLevels
            val avgBlack = blacks.average().toFloat()
            val invRange = 1f / max(1f, frame.whiteLevel - avgBlack)
            val sb = bayerBuf.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            for (py in 0 until ph) {
                val sy = (py * scale).coerceIn(0, h - 2) and 0x7FFFFFFE
                val rowOff = sy * w
                val outOff = py * pw
                for (px in 0 until pw) {
                    val sx = (px * scale).coerceIn(0, w - 2) and 0x7FFFFFFE
                    val s00 = ((sb.get(rowOff + sx).toInt() and 0xFFFF) - avgBlack) * invRange
                    val s10 = ((sb.get(rowOff + sx + 1).toInt() and 0xFFFF) - avgBlack) * invRange
                    val s01 = ((sb.get(rowOff + w + sx).toInt() and 0xFFFF) - avgBlack) * invRange
                    val s11 = ((sb.get(rowOff + w + sx + 1).toInt() and 0xFFFF) - avgBlack) * invRange
                    out[outOff + px] = ((s00 + s10 + s01 + s11) * 0.25f).coerceIn(0f, 1f)
                }
            }
            return out
        }

        val yuv = frame.yuvFallback
        if (yuv != null) {
            val yBytes = yuv.yBytes
            val yStride = yuv.yRowStride
            for (py in 0 until ph) {
                val sy = (py * scale).coerceIn(0, h - 1)
                val rowOff = sy * yStride
                val outOff = py * pw
                for (px in 0 until pw) {
                    val sx = (px * scale).coerceIn(0, w - 1)
                    val idx = rowOff + sx
                    out[outOff + px] = if (idx < yBytes.size) {
                        (yBytes[idx].toInt() and 0xFF) / 255f
                    } else 0f
                }
            }
            return out
        }

        val rgb = frame.linearRgbFallback
        if (rgb != null) {
            for (py in 0 until ph) {
                val sy = (py * scale).coerceIn(0, h - 1)
                val outOff = py * pw
                for (px in 0 until pw) {
                    val sx = (px * scale).coerceIn(0, w - 1)
                    val idx = (sy * w + sx) * 3
                    out[outOff + px] = (0.2126f * rgb[idx] + 0.7152f * rgb[idx + 1] + 0.0722f * rgb[idx + 2])
                        .coerceIn(0f, 1f)
                }
            }
        }
        return out
    }

    /**
     * Builds an exposure-invariant binary representation combining Ward's median-threshold
     * bitmap with local gradient sign so frames across -2 EV..+2 EV match reliably.
     */
    private fun computeGradientBitmask(luma: FloatArray, w: Int, h: Int): ByteArray {
        val sorted = luma.copyOf()
        sorted.sort()
        val median = sorted[sorted.size / 2]
        val tol = 0.015f

        val mask = ByteArray(w * h)
        for (y in 1 until h - 1) {
            val off = y * w
            for (x in 1 until w - 1) {
                val v = luma[off + x]
                val valid = if (abs(v - median) > tol) 1 else 0
                val aboveMed = if (v > median) 1 else 0
                val gx = if (luma[off + x + 1] > luma[off + x - 1]) 1 else 0
                val gy = if (luma[off + w + x] > luma[off - w + x]) 1 else 0
                mask[off + x] = ((valid shl 3) or (aboveMed shl 2) or (gx shl 1) or gy).toByte()
            }
        }
        return mask
    }

    private fun findBestShift(
        refMask: ByteArray,
        targetMask: ByteArray,
        w: Int,
        h: Int,
        centerDx: Int,
        centerDy: Int,
        radius: Int
    ): Pair<Int, Int> {
        var bestDx = centerDx
        var bestDy = centerDy
        var bestCost = Long.MAX_VALUE

        val marginX = max(8, w / 8)
        val marginY = max(8, h / 8)

        for (dy in (centerDy - radius)..(centerDy + radius)) {
            for (dx in (centerDx - radius)..(centerDx + radius)) {
                var cost = 0L
                var samples = 0
                var y = marginY
                while (y < h - marginY) {
                    val ryOff = y * w
                    val ty = y + dy
                    if (ty in 1 until h - 1) {
                        val tyOff = ty * w
                        var x = marginX
                        while (x < w - marginX) {
                            val tx = x + dx
                            if (tx in 1 until w - 1) {
                                val rm = refMask[ryOff + x].toInt()
                                if ((rm and 0x08) != 0) {
                                    val tm = targetMask[tyOff + tx].toInt()
                                    val diff = (rm xor tm) and 0x07
                                    cost += Integer.bitCount(diff)
                                    samples++
                                }
                            }
                            x += 2
                        }
                    }
                    y += 2
                }
                if (samples > 100) {
                    // Normalize cost by sample count + tiny penalty for large shifts to break ties at 0
                    val normCost = (cost * 10000L) / samples + (abs(dx) + abs(dy)) * 2L
                    if (normCost < bestCost) {
                        bestCost = normCost
                        bestDx = dx
                        bestDy = dy
                    }
                }
            }
        }
        return bestDx to bestDy
    }

    /**
     * Full-resolution refinement in a central patch grid using normalized relative gradient matching.
     */
    private fun refineShiftFullRes(
        refFrame: RawFrameData,
        targetFrame: RawFrameData,
        initDx: Int,
        initDy: Int,
        searchRadius: Int
    ): FrameAlignmentOffset {
        val w = refFrame.width
        val h = refFrame.height
        val roiW = min(320, w / 3).coerceAtLeast(32)
        val roiH = min(320, h / 3).coerceAtLeast(32)
        val startX = (w - roiW) / 2
        val startY = (h - roiH) / 2

        val expRatio = (targetFrame.exposureTimeNs.toDouble() /
            refFrame.exposureTimeNs.toDouble().coerceAtLeast(1.0)).toFloat().coerceIn(0.05f, 20f)

        val refSb = refFrame.bayerDirectBuffer?.duplicate()?.order(java.nio.ByteOrder.LITTLE_ENDIAN)?.asShortBuffer()
        val tgtSb = targetFrame.bayerDirectBuffer?.duplicate()?.order(java.nio.ByteOrder.LITTLE_ENDIAN)?.asShortBuffer()

        var bestDx = initDx
        var bestDy = initDy
        var bestSad = Float.MAX_VALUE

        for (dy in (initDy - searchRadius)..(initDy + searchRadius)) {
            for (dx in (initDx - searchRadius)..(initDx + searchRadius)) {
                var sad = 0f
                var count = 0
                var y = startY
                while (y < startY + roiH) {
                    val ty = y + dy
                    if (ty in 0 until h) {
                        var x = startX
                        while (x < startX + roiW) {
                            val tx = x + dx
                            if (tx in 0 until w) {
                                val rVal = sampleFastLuma(refFrame, refSb, x, y)
                                val tVal = sampleFastLuma(targetFrame, tgtSb, tx, ty)
                                if (rVal in 0.02f..0.88f && tVal in 0.02f..0.88f) {
                                    sad += abs(rVal * expRatio - tVal)
                                    count++
                                }
                            }
                            x += 4
                        }
                    }
                    y += 4
                }
                if (count > 64) {
                    val normSad = sad / count
                    if (normSad < bestSad) {
                        bestSad = normSad
                        bestDx = dx
                        bestDy = dy
                    }
                }
            }
        }
        return FrameAlignmentOffset(bestDx, bestDy)
    }

    private fun sampleFastLuma(
        frame: RawFrameData,
        directSb: java.nio.ShortBuffer?,
        x: Int,
        y: Int
    ): Float {
        val bayer = frame.bayerData
        if (bayer != null) {
            val raw = (bayer[y * frame.width + x].toInt() and 0xFFFF).toFloat()
            val b = frame.blackLevels[0]
            return ((raw - b) / max(1f, frame.whiteLevel - b)).coerceIn(0f, 1f)
        }
        if (directSb != null) {
            val raw = (directSb.get(y * frame.width + x).toInt() and 0xFFFF).toFloat()
            val b = frame.blackLevels[0]
            return ((raw - b) / max(1f, frame.whiteLevel - b)).coerceIn(0f, 1f)
        }
        val yuv = frame.yuvFallback
        if (yuv != null) {
            val idx = y * yuv.yRowStride + x
            return if (idx < yuv.yBytes.size) (yuv.yBytes[idx].toInt() and 0xFF) / 255f else 0f
        }
        val rgb = frame.linearRgbFallback
        if (rgb != null) {
            val idx = (y * frame.width + x) * 3
            return 0.2126f * rgb[idx] + 0.7152f * rgb[idx + 1] + 0.0722f * rgb[idx + 2]
        }
        return 0f
    }
}
