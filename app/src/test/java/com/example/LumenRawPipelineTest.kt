package com.example

import com.example.camera.Camera2RawController
import com.example.camera.ColorFilterArrangement
import com.example.camera.FrameAlignmentOffset
import com.example.camera.RawFrameData
import com.example.data.LumenRawRepository
import com.example.data.RadianceBundleStore
import com.example.imaging.AdaptiveToneMapper
import com.example.imaging.ColorCalibrationEngine
import com.example.imaging.HdrMergeEngine
import com.example.imaging.ImageAlignmentEngine
import com.example.imaging.PiecewiseResponseCurve
import com.example.imaging.RawDemosaicProcessor
import com.example.ui.LumenRawViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sin

class LumenRawPipelineTest {

    @Test
    fun malvarHeCutlerDemosaic_preservesUniformLinearColorWithoutSharpening() {
        val w = 8
        val h = 8
        val black = 64f
        val white = 1023f
        val bayer = ShortArray(w * h)
        // Uniform gray in linear space: R=0.4, G=0.4, B=0.4
        val targetSample = (black + (white - black) * 0.4f).toInt().toShort()
        bayer.fill(targetSample)

        val norm = RawDemosaicProcessor.readNormalizedBayerRowBuffer(
            bayer = bayer,
            width = w,
            height = h,
            cfa = ColorFilterArrangement.RGGB,
            blackLevels = floatArrayOf(black, black, black, black),
            whiteLevel = white
        )

        val outRgb = FloatArray(w * h * 3)
        RawDemosaicProcessor.demosaicStripMalvarHeCutler(
            normBayer = norm,
            width = w,
            height = h,
            cfa = ColorFilterArrangement.RGGB,
            startY = 0,
            endY = h,
            outRgb = outRgb
        )

        val centerIdx = (4 * w + 4) * 3
        assertEquals(0.4f, outRgb[centerIdx], 0.01f)
        assertEquals(0.4f, outRgb[centerIdx + 1], 0.01f)
        assertEquals(0.4f, outRgb[centerIdx + 2], 0.01f)
    }

    @Test
    fun proportionalToneMapping_preservesExactMidtoneRatios() {
        // Below shoulder knee (0.72), scene luminance ratios must remain strictly proportional
        val low = HdrMergeEngine.toneMapSceneReferredPixel(0.10f, 0.10f, 0.10f, 1.0f)
        val high = HdrMergeEngine.toneMapSceneReferredPixel(0.20f, 0.20f, 0.20f, 1.0f)
        val rLow = ((low shr 16) and 0xFF)
        val rHigh = ((high shr 16) and 0xFF)
        assertTrue("Expected brighter pixel to map strictly higher", rHigh > rLow)

        // +1 EV exposure gain on 0.15 linear must equal 1.0x gain on 0.30 linear
        val gained = HdrMergeEngine.toneMapSceneReferredPixel(0.15f, 0.12f, 0.09f, 2.0f)
        val doubled = HdrMergeEngine.toneMapSceneReferredPixel(0.30f, 0.24f, 0.18f, 1.0f)
        assertEquals(doubled, gained)
    }

    @Test
    fun empiricalResponseCurve_detectsSaturationAndSerializesCleanly() {
        val w = 32
        val h = 32
        val black = floatArrayOf(64f, 64f, 64f, 64f)
        val white = 1023f

        fun makeFrame(expNs: Long, level: Float): RawFrameData {
            val bayer = ShortArray(w * h)
            val valShort = (64f + (white - 64f) * level.coerceIn(0f, 1f)).toInt().toShort()
            bayer.fill(valShort)
            return RawFrameData(
                width = w,
                height = h,
                exposureTimeNs = expNs,
                iso = 100,
                bayerData = bayer,
                linearRgbFallback = null,
                cfaPattern = ColorFilterArrangement.RGGB,
                blackLevels = black,
                whiteLevel = white
            )
        }

        val frames = listOf(
            makeFrame(10_000_000L, 0.20f),
            makeFrame(20_000_000L, 0.40f),
            makeFrame(40_000_000L, 0.80f),
            makeFrame(80_000_000L, 0.99f) // Saturated plateau
        )
        val patches = frames.map { f ->
            ColorCalibrationEngine.extractReferencePatchesFromFrame(f)
        }

        val curve = HdrMergeEngine.buildEmpiricalResponseCurve(frames, patches)
        val roundTrip = PiecewiseResponseCurve.deserialize(curve.serialize())
        assertEquals(curve.detectedClipThreshold, roundTrip.detectedClipThreshold, 0.001f)
        assertEquals(curve.knotR.size, roundTrip.knotR.size)
        assertTrue(curve.dynamicRangeStops > 11f)
    }

    @Test
    fun stackAlignment_recoversShiftAcrossDifferentExposuresAndDirectBuffers() {
        val w = 240
        val h = 180
        val black = floatArrayOf(64f, 64f, 64f, 64f)
        val white = 1023f

        fun sceneIntensity(x: Int, y: Int): Float {
            // High-contrast edges + gradients that retain structure across exposures
            val checker = if (((x / 24) + (y / 24)) % 2 == 0) 0.35f else 0.08f
            val wave = 0.08f * (0.5f + 0.5f * sin(x * 0.11).toFloat() * sin(y * 0.09).toFloat())
            return (checker + wave).coerceIn(0.03f, 0.45f)
        }

        fun makeShiftedDirectFrame(expNs: Long, expScale: Float, shiftX: Int, shiftY: Int): RawFrameData {
            val buf = ByteBuffer.allocateDirect(w * h * 2).order(ByteOrder.LITTLE_ENDIAN)
            val sb = buf.asShortBuffer()
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val sx = (x - shiftX).coerceIn(0, w - 1)
                    val sy = (y - shiftY).coerceIn(0, h - 1)
                    val norm = (sceneIntensity(sx, sy) * expScale).coerceIn(0f, 0.98f)
                    val code = (64f + (white - 64f) * norm).toInt().toShort()
                    sb.put(y * w + x, code)
                }
            }
            buf.rewind()
            return RawFrameData(
                width = w,
                height = h,
                exposureTimeNs = expNs,
                iso = 100,
                bayerData = null,
                bayerDirectBuffer = buf,
                cfaPattern = ColorFilterArrangement.RGGB,
                blackLevels = black,
                whiteLevel = white
            )
        }

        val refFrame = makeShiftedDirectFrame(20_000_000L, 1.0f, shiftX = 0, shiftY = 0)
        // Frame 0 is shifted by (+6, -4) relative to reference; sampling (x + 6, y - 4) aligns it back
        val shiftedDark = makeShiftedDirectFrame(10_000_000L, 0.5f, shiftX = 6, shiftY = -4)
        val shiftedBright = makeShiftedDirectFrame(40_000_000L, 1.9f, shiftX = -5, shiftY = 5)

        val offsets = ImageAlignmentEngine.computeStackAlignments(
            frames = listOf(shiftedDark, refFrame, shiftedBright),
            referenceIndex = 1
        )

        assertTrue("Expected dark dx near 6, got ${offsets[0].dx}", abs(offsets[0].dx - 6) <= 1)
        assertTrue("Expected dark dy near -4, got ${offsets[0].dy}", abs(offsets[0].dy - (-4)) <= 1)
        assertEquals(FrameAlignmentOffset(0, 0), offsets[1])
        assertTrue("Expected bright dx near -5, got ${offsets[2].dx}", abs(offsets[2].dx - (-5)) <= 1)
        assertTrue("Expected bright dy near 5, got ${offsets[2].dy}", abs(offsets[2].dy - 5) <= 1)

        // Verify aligned strip demosaicing directly from native ByteBuffer matches reference coordinates
        val stripRef = FloatArray(w * 20 * 3)
        val stripAligned = FloatArray(w * 20 * 3)
        RawDemosaicProcessor.demosaicFrameStripAligned(refFrame, 60, 80, offsets[1], stripRef)
        RawDemosaicProcessor.demosaicFrameStripAligned(shiftedDark, 60, 80, offsets[0], stripAligned)

        val testIdx = (10 * w + 100) * 3
        assertEquals(stripRef[testIdx], stripAligned[testIdx] * 2f, 0.04f)
    }

    @Test
    fun highlightClipping_preventsMagentaSkewAndPreservesNeutralWhite() {
        // Simulates a clipped Bayer sensor highlight after WB gains (R*2.0, G*1.0, B*1.7)
        val argb = HdrMergeEngine.toneMapSceneReferredPixel(2.0f, 1.0f, 1.7f, 1.0f)
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF

        assertTrue("Expected bright highlight channel > 210, got R=$r G=$g B=$b", r > 210 && g > 210 && b > 210)
        assertTrue(
            "Expected desaturation to eliminate magenta spike (|R - G| <= 16), got R=$r G=$g B=$b",
            abs(r - g) <= 16 && abs(b - g) <= 16
        )
    }

    @Test
    fun logHighlightShoulder_distributesTonalLevelsAcrossBrightSkyRange() {
        val levels = listOf(1.5f, 3.0f, 6.0f, 12.0f, 16.0f).map { lum ->
            val argb = HdrMergeEngine.toneMapSceneReferredPixel(lum, lum, lum, 1.0f)
            (argb shr 16) and 0xFF
        }
        for (i in 0 until levels.size - 1) {
            assertTrue(
                "Expected strictly increasing bright highlight steps across HDR range, got $levels",
                levels[i + 1] > levels[i]
            )
        }
        assertTrue(
            "Expected wide tonal separation between 1.5x and 16.0x radiance, got $levels",
            (levels.last() - levels.first()) >= 20
        )
    }

    @Test
    fun autoOrientationFormula_producesUprightLandscapeAndPortraitAngles() {
        // Standard back camera (sensorOrientation = 90)
        assertEquals(90, LumenRawViewModel.computeCaptureOrientation(90, isFrontFacing = false, deviceCwDegrees = 0))
        assertEquals(0, LumenRawViewModel.computeCaptureOrientation(90, isFrontFacing = false, deviceCwDegrees = 270))
        assertEquals(180, LumenRawViewModel.computeCaptureOrientation(90, isFrontFacing = false, deviceCwDegrees = 90))
        assertEquals(270, LumenRawViewModel.computeCaptureOrientation(90, isFrontFacing = false, deviceCwDegrees = 180))
    }

    @Test
    fun awbCalibration_preventsGreenTintBiasInRawBayerSpace() {
        // Neutral wall has typical raw Bayer ratios (R ~0.5x G, B ~0.63x G),
        // alongside colored/magenta patches that previously pulled raw AWB toward green.
        val patches = listOf(
            floatArrayOf(0.25f, 0.50f, 0.315f), // True neutral gray in raw space
            floatArrayOf(0.30f, 0.60f, 0.378f), // True neutral gray in raw space
            floatArrayOf(0.45f, 0.48f, 0.44f),  // Reddish/magenta object that used to skew AWB green
            floatArrayOf(0.20f, 0.62f, 0.24f)   // Green wall/cabinet
        )
        val hwNeutral = floatArrayOf(0.50f, 1.00f, 0.63f)

        val awb = ColorCalibrationEngine.calibrateFromReferencePatches(
            patchesRgb = patches,
            sensorProfile = null,
            hardwareNeutralPoint = hwNeutral
        )

        // GainR should stay ~2.0 (not dragged down toward ~1.3), GainB should stay ~1.58
        assertEquals(2.0f, awb.gainR, 0.12f)
        assertEquals(1.587f, awb.gainB, 0.12f)
    }

    @Test
    fun pureWhiteCalibration_computesNeutralizingMultipliersForGreenCast() {
        val w = 64
        val h = 64
        val black = floatArrayOf(64f, 64f, 64f, 64f)
        val white = 1023f
        val bayer = ShortArray(w * h)

        // Construct Bayer frame where neutral target has extra +15% green response
        for (y in 0 until h) {
            for (x in 0 until w) {
                val cfa = RawDemosaicProcessor.cfaChannelAt(ColorFilterArrangement.RGGB, x, y)
                val level = when (cfa) {
                    0 -> 0.26f // R
                    1, 2 -> 0.58f // G (extra green cast relative to hwNeutral [0.50, 1.0, 0.60])
                    else -> 0.31f // B
                }
                bayer[y * w + x] = (64f + (white - 64f) * level).toInt().toShort()
            }
        }

        val frame = RawFrameData(
            width = w,
            height = h,
            exposureTimeNs = 16_000_000L,
            iso = 100,
            bayerData = bayer,
            cfaPattern = ColorFilterArrangement.RGGB,
            blackLevels = black,
            whiteLevel = white,
            neutralPoint = floatArrayOf(0.50f, 1.00f, 0.60f)
        )

        val outcome = ColorCalibrationEngine.computeWhiteCalibrationFromRawFrame(frame, null)
        assertTrue(outcome is ColorCalibrationEngine.WhiteCalibrationOutcome.Success)
        val profile = (outcome as ColorCalibrationEngine.WhiteCalibrationOutcome.Success).profile
        assertTrue(profile.isCalibrated)
        // Green multiplier must be reduced relative to Red & Blue to cancel green cast
        assertTrue(profile.corrG < profile.corrR && profile.corrG < profile.corrB)
        assertTrue("Expected positive green tint measurement, got ${profile.measuredTintPercent}", profile.measuredTintPercent > 0)
    }

    @Test
    fun camera2AfMeteringRectangle_mapsNormalizedCoordinatesAcrossOrientations() {
        val bounds90 = Camera2RawController.computeAfRegionBounds(
            normalizedX = 0.5f,
            normalizedY = 0.2f,
            sensorOrientation = 90,
            isFrontFacing = false,
            activeWidth = 4000,
            activeHeight = 3000
        )
        assertTrue(bounds90.centerX in 600..1000) // ny=0.2 -> ax=0.2 -> 800
        assertTrue(bounds90.centerY in 1300..1700) // nx=0.5 -> ay=0.5 -> 1500
        assertTrue(bounds90.weight > 0)
    }

    @Test
    fun float32LinearTiff_writesValidTiff6HeaderAndPreservesUnboundedHdrValues() {
        val w = 2
        val h = 2
        val hdrPixels = floatArrayOf(
            14.5f, 12.25f, 11.75f, // Bright unclipped sunlit sky (> 1.0)
            0.25f, 0.25f, 0.25f,   // Neutral midtone
            0.0005f, 0.001f, 0.002f, // Deep shadow detail
            3.8f, 1.9f, 0.4f       // High dynamic range highlight color
        )

        val baos = ByteArrayOutputStream()
        RadianceBundleStore.writeFloat32LinearTiff(baos, w, h, hdrPixels)
        val bytes = baos.toByteArray()

        assertEquals(148 + w * h * 3 * 4, bytes.size)

        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals('I'.code.toByte(), bb.get(0))
        assertEquals('I'.code.toByte(), bb.get(1))
        assertEquals(42.toShort(), bb.getShort(2))
        assertEquals(8, bb.getInt(4))

        // IFD0 entry count = 10
        assertEquals(10.toShort(), bb.getShort(8))
        // First tag: ImageWidth (256), type LONG (4), count 1, value = 2
        assertEquals(256.toShort(), bb.getShort(10))
        assertEquals(2, bb.getInt(18))
        // Last tag: SampleFormat (339), offset = 140 -> [3, 3, 3] (IEEEFP)
        val lastTagStart = 10 + 9 * 12
        assertEquals(339.toShort(), bb.getShort(lastTagStart))
        val sampleFormatOff = bb.getInt(lastTagStart + 8)
        assertEquals(3.toShort(), bb.getShort(sampleFormatOff))
        assertEquals(3.toShort(), bb.getShort(sampleFormatOff + 2))
        assertEquals(3.toShort(), bb.getShort(sampleFormatOff + 4))

        // Verify unbounded HDR float32 pixels survived bit-exact at offset 148
        assertEquals(14.5f, bb.getFloat(148), 0.0001f)
        assertEquals(12.25f, bb.getFloat(152), 0.0001f)
        assertEquals(0.0005f, bb.getFloat(148 + 6 * 4), 0.00001f)
    }

    @Test
    fun ultraHdrGainmapMath_recoversBrightHighlightHeadroomAboveWhite() {
        val eps = 0.015625f
        val hdrSky = 12.0f
        val sdrSky = 0.94f
        val minLog2 = log2(1.0f)
        val maxLog2 = log2(16.0f)

        val encodedByte = HdrMergeEngine.computeGainmapChannelByte(
            hdrLinear = hdrSky,
            sdrLinear = sdrSky,
            minLog2 = minLog2,
            maxLog2 = maxLog2,
            eps = eps
        )
        val decodedRatio = 2.0f.pow(minLog2 + (encodedByte / 255f) * (maxLog2 - minLog2))
        val recoveredHdr = (sdrSky + eps) * decodedRatio - eps
        assertEquals(hdrSky, recoveredHdr, 0.12f)

        // Verify unbounded EV adjustment preserves values > 1.0f for linear exports
        val adjusted = HdrMergeEngine.renderLinearAdjustedSrgb(
            width = 1,
            height = 1,
            linearSrgb = floatArrayOf(6.0f, 3.0f, 1.5f),
            exposureEvOffset = 1.0f
        )
        assertEquals(12.0f, adjusted[0], 0.001f)
        assertEquals(6.0f, adjusted[1], 0.001f)
        assertEquals(3.0f, adjusted[2], 0.001f)
    }

    @Test
    fun adaptiveToneMapper_fitsExtremeHdrRangeIntoFull8BitGamutWithoutClipping() {
        // Simulate 13-stop room + sunlit window scene: shadows at 0.004, interior 0.08, sky 12..28
        val samples = FloatArray(1000) { i ->
            when {
                i < 100 -> 0.004f + i * 0.0002f
                i < 650 -> 0.04f + (i - 100) * 0.0003f
                i < 950 -> 1.0f + (i - 650) * 0.05f
                else -> 16.0f + (i - 950) * 0.24f
            }
        }
        val curve = AdaptiveToneMapper.fitFromLuminanceSamples(samples)
        val lut = IntArray(8192) { idx ->
            val c = (idx / 8191f).coerceIn(0f, 1f)
            val s = if (c <= 0.0031308f) 12.92f * c else 1.055f * c.pow(1f / 2.4f) - 0.055f
            (s * 255f + 0.5f).toInt().coerceIn(0, 255)
        }

        val argbBlack = curve.toneMapPixelFast(0.004f, 0.004f, 0.004f, lut)
        val argbShadow = curve.toneMapPixelFast(0.02f, 0.02f, 0.02f, lut)
        val argbRoom = curve.toneMapPixelFast(0.08f, 0.08f, 0.08f, lut)
        val argbSkyMid = curve.toneMapPixelFast(12.0f, 12.0f, 12.0f, lut)
        val argbSkyPeak = curve.toneMapPixelFast(20.0f, 20.0f, 20.0f, lut)
        val argbSunPeak = curve.toneMapPixelFast(28.0f, 28.0f, 28.0f, lut)

        val bBlack = argbBlack and 0xFF
        val bShadow = argbShadow and 0xFF
        val bRoom = argbRoom and 0xFF
        val bSkyMid = argbSkyMid and 0xFF
        val bSkyPeak = argbSkyPeak and 0xFF
        val bSunPeak = argbSunPeak and 0xFF

        // Full 0..255 bit utilization & strictly monotonic preservation across all 13 stops
        assertTrue("Expected shadow floor near 0, got $bBlack", bBlack <= 12)
        assertTrue("Expected room shadow visible (> 35), got $bShadow", bShadow > 35)
        assertTrue("Expected room midtone natural (95..155), got $bRoom", bRoom in 95..155)
        assertTrue("Expected bright sky preserved below 255, got $bSkyMid -> $bSkyPeak", bSkyPeak > bSkyMid && bSkyMid >= 210)
        assertTrue("Expected peak highlight to reach top of 8-bit gamut (>= 253), got $bSunPeak", bSunPeak >= 253)
    }

    @Test
    fun adaptiveToneMapper_stretchesLowContrastSceneToUseFull8BitRange() {
        // Indoor scene peaking at 0.55 linear should still expand across 0..255 instead of stopping at ~195
        val samples = FloatArray(500) { i -> 0.03f + (i / 499f) * 0.52f }
        val curve = AdaptiveToneMapper.fitFromLuminanceSamples(samples)
        val lut = IntArray(8192) { idx ->
            val c = (idx / 8191f).coerceIn(0f, 1f)
            val s = if (c <= 0.0031308f) 12.92f * c else 1.055f * c.pow(1f / 2.4f) - 0.055f
            (s * 255f + 0.5f).toInt().coerceIn(0, 255)
        }

        val dark = curve.toneMapPixelFast(0.03f, 0.03f, 0.03f, lut) and 0xFF
        val peak = curve.toneMapPixelFast(0.55f, 0.55f, 0.55f, lut) and 0xFF

        assertTrue("Expected darkest pixel near 0..10, got $dark", dark <= 10)
        assertTrue("Expected brightest pixel to utilize top of 8-bit range (>= 252), got $peak", peak >= 252)
    }

    @Test
    fun empiricalResponseCurve_locksChannelsNeutralAcrossAllBrightnessKnots() {
        val w = 32
        val h = 32
        val black = floatArrayOf(64f, 64f, 64f, 64f)
        val white = 1023f

        fun makeAsymmetricBayerFrame(expNs: Long, expScale: Float): RawFrameData {
            val bayer = ShortArray(w * h)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val cfa = RawDemosaicProcessor.cfaChannelAt(ColorFilterArrangement.RGGB, x, y)
                    // Raw sensor disparity: Green is ~2x Red/Blue, plus slight cross-frame noise
                    val baseLevel = when (cfa) {
                        0 -> 0.14f
                        1, 2 -> 0.34f
                        else -> 0.17f
                    }
                    val level = (baseLevel * expScale).coerceIn(0f, 0.99f)
                    bayer[y * w + x] = (64f + (white - 64f) * level).toInt().toShort()
                }
            }
            return RawFrameData(
                width = w,
                height = h,
                exposureTimeNs = expNs,
                iso = 100,
                bayerData = bayer,
                cfaPattern = ColorFilterArrangement.RGGB,
                blackLevels = black,
                whiteLevel = white
            )
        }

        val frames = listOf(
            makeAsymmetricBayerFrame(8_000_000L, 0.4f),
            makeAsymmetricBayerFrame(20_000_000L, 1.0f),
            makeAsymmetricBayerFrame(50_000_000L, 2.5f)
        )
        val patches = frames.map { ColorCalibrationEngine.extractReferencePatchesFromFrame(it) }
        val curve = HdrMergeEngine.buildEmpiricalResponseCurve(frames, patches)

        for (i in curve.knotInputs.indices) {
            assertEquals("R and G knots must remain locked neutral at knot $i", curve.knotR[i], curve.knotG[i], 1e-6f)
            assertEquals("G and B knots must remain locked neutral at knot $i", curve.knotG[i], curve.knotB[i], 1e-6f)
            val center = curve.knotInputs[i]
            assertTrue(
                "Knot $i multiplier drifted too far from linearity: ${curve.knotG[i]} vs $center",
                curve.knotG[i] in (center * 0.93f)..(center * 1.08f)
            )
        }
    }

    @Test
    fun lensShadingGrid_correctsSpatialGreenMagentaEdgeCast() {
        val w = 64
        val h = 64
        val black = floatArrayOf(64f, 64f, 64f, 64f)
        val white = 1023f
        val cols = 3
        val rows = 3

        // True neutral gray wall is 0.40 everywhere, but optics drop R/B at corners (green edge cast)
        // or attenuate G on the right edge (magenta cast). LensShadingMap holds inverse correction gains.
        val gains = FloatArray(cols * rows * 4)
        for (ry in 0 until rows) {
            for (cx in 0 until cols) {
                val idx = (ry * cols + cx) * 4
                val (gR, gG, gB) = when (cx) {
                    0 -> Triple(1.50f, 1.00f, 1.40f) // Left edge suffered R/B vignetting -> green cast
                    2 -> Triple(1.00f, 1.45f, 1.00f) // Right edge suffered G drop -> magenta cast
                    else -> Triple(1.00f, 1.00f, 1.00f)
                }
                gains[idx] = gR
                gains[idx + 1] = gG
                gains[idx + 2] = gG
                gains[idx + 3] = gB
            }
        }
        val lsGrid = com.example.camera.LensShadingGrid(cols, rows, gains)
        val lsOut = floatArrayOf(1f, 1f, 1f)

        val bayer = ShortArray(w * h)
        for (y in 0 until h) {
            val ny = y.toFloat() / (h - 1)
            for (x in 0 until w) {
                val nx = x.toFloat() / (w - 1)
                lsGrid.sampleRgb(nx, ny, lsOut)
                val cfa = RawDemosaicProcessor.cfaChannelAt(ColorFilterArrangement.RGGB, x, y)
                val rawLevel = when (cfa) {
                    0 -> 0.40f / lsOut[0]
                    1, 2 -> 0.40f / lsOut[1]
                    else -> 0.40f / lsOut[2]
                }
                bayer[y * w + x] = (64f + (white - 64f) * rawLevel.coerceIn(0f, 1f)).toInt().toShort()
            }
        }

        val frame = RawFrameData(
            width = w,
            height = h,
            exposureTimeNs = 16_000_000L,
            iso = 100,
            bayerData = bayer,
            cfaPattern = ColorFilterArrangement.RGGB,
            blackLevels = black,
            whiteLevel = white,
            neutralPoint = floatArrayOf(1f, 1f, 1f),
            lensShadingGrid = lsGrid
        )

        val patches = ColorCalibrationEngine.extractReferencePatchesFromFrame(frame)
        for (p in patches) {
            assertEquals("Lens shading should flatten R to neutral 0.40", 0.40f, p[0], 0.025f)
            assertEquals("Lens shading should flatten G to neutral 0.40", 0.40f, p[1], 0.025f)
            assertEquals("Lens shading should flatten B to neutral 0.40", 0.40f, p[2], 0.025f)
        }

        val awb = ColorCalibrationEngine.calibrateFromReferencePatches(patches, null, frame.neutralPoint)
        assertEquals(1.0f, awb.gainR, 0.05f)
        assertEquals(1.0f, awb.gainG, 0.05f)
        assertEquals(1.0f, awb.gainB, 0.05f)
    }

    @Test
    fun lensZoomLabel_formatsUltrawideMainTeleAndFrontCleanly() {
        assertEquals("0.5x", Camera2RawController.formatLensZoomLabel(false, 13f, 25f, 1))
        assertEquals("1x", Camera2RawController.formatLensZoomLabel(false, 25f, 25f, 1))
        assertEquals("2x", Camera2RawController.formatLensZoomLabel(false, 50f, 25f, 1))
        assertEquals("5x", Camera2RawController.formatLensZoomLabel(false, 120f, 25f, 1))
        assertEquals("FRONT", Camera2RawController.formatLensZoomLabel(true, 20f, 25f, 1))
        assertEquals("F·0.7x", Camera2RawController.formatLensZoomLabel(true, 17f, 25f, 2))
    }

    @Test
    fun vaultRetention_keepsOnlyMostRecentFivePhotos() {
        val withinLimit = listOf("p5", "p4", "p3", "p2", "p1")
        assertTrue(LumenRawRepository.selectIdsToPrune(withinLimit, 5).isEmpty())

        val sevenNewestFirst = listOf("p7", "p6", "p5", "p4", "p3", "p2", "p1")
        val pruned = LumenRawRepository.selectIdsToPrune(sevenNewestFirst, 5)
        assertEquals(listOf("p2", "p1"), pruned)
    }
}
