package com.example.data

import android.graphics.Bitmap
import android.os.Build
import com.example.imaging.HdrMergeOutput
import com.example.imaging.PiecewiseResponseCurve
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class LumenRawRepository(
    private val curveDao: CalibrationCurveDao,
    private val photoDao: CapturedPhotoDao,
    private val bundleStore: RadianceBundleStore
) {

    companion object {
        const val MAX_IN_APP_PHOTOS = 5

        fun selectIdsToPrune(orderedNewestFirstIds: List<String>, maxKeep: Int = MAX_IN_APP_PHOTOS): List<String> {
            val safeKeep = maxKeep.coerceAtLeast(1)
            return if (orderedNewestFirstIds.size > safeKeep) {
                orderedNewestFirstIds.drop(safeKeep)
            } else {
                emptyList()
            }
        }
    }

    val allPhotos: Flow<List<CapturedPhotoEntity>> = photoDao.getAllPhotos()
    val allCurves: Flow<List<CalibrationCurveEntity>> = curveDao.getAllCurves()
    val cachedCurveCount: Flow<Int> = curveDao.getCurveCount()

    suspend fun findMatchingCalibrationCurve(
        cameraId: String,
        ambientLuminanceLog2: Float,
        iso: Int
    ): CalibrationCurveEntity? = withContext(Dispatchers.IO) {
        val candidate = curveDao.findClosestCurve(cameraId, ambientLuminanceLog2, iso) ?: return@withContext null
        // Match within ~2.5 EV ambient luminance and reasonable ISO delta
        val lumDelta = abs(candidate.ambientLuminanceLog2 - ambientLuminanceLog2)
        if (lumDelta <= 2.5f) candidate else null
    }

    suspend fun saveCalibrationCurve(
        cameraId: String,
        iso: Int,
        baseExposureNs: Long,
        ambientLuminanceLog2: Float,
        curve: PiecewiseResponseCurve,
        gainR: Float,
        gainG: Float,
        gainB: Float,
        kelvin: Int,
        tint: Int
    ) = withContext(Dispatchers.IO) {
        val existing = curveDao.findClosestCurve(cameraId, ambientLuminanceLog2, iso)
        val mergedCount = if (existing != null && abs(existing.ambientLuminanceLog2 - ambientLuminanceLog2) < 0.6f) {
            existing.sampleCount + 1
        } else {
            1
        }
        val entity = CalibrationCurveEntity(
            id = if (mergedCount > 1 && existing != null) existing.id else 0L,
            cameraId = cameraId,
            iso = iso,
            baseExposureNs = baseExposureNs,
            ambientLuminanceLog2 = ambientLuminanceLog2,
            piecewiseCurveSerialized = curve.serialize(),
            awbGainR = gainR,
            awbGainG = gainG,
            awbGainB = gainB,
            kelvin = kelvin,
            tint = tint,
            sampleCount = mergedCount,
            updatedAt = System.currentTimeMillis()
        )
        curveDao.insertCurve(entity)
    }

    suspend fun persistMergedCapture(
        mergeOutput: HdrMergeOutput,
        sensorOrientation: Int,
        usedSmartCache: Boolean,
        usedHighlightRecovery: Boolean
    ): CapturedPhotoEntity = withContext(Dispatchers.IO) {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val photoId = "LRAW_$stamp"

        val effectiveRotation = if (mergeOutput.isOriented) 0 else sensorOrientation
        val (jpegFile, bundleFile, rotBundleDims) = bundleStore.saveCaptureAndBundle(
            photoId = photoId,
            bitmap = mergeOutput.previewBitmap,
            sensorOrientation = effectiveRotation,
            bundleWidth = mergeOutput.bundleWidth,
            bundleHeight = mergeOutput.bundleHeight,
            bundleLinearSrgb = mergeOutput.bundleLinearSrgb,
            responseCurve = mergeOutput.responseCurve,
            baseIso = mergeOutput.baseIso,
            baseExposureNs = mergeOutput.baseExposureNs,
            awbKelvin = mergeOutput.awbResult.kelvin,
            awbTint = mergeOutput.awbResult.tint
        )

        val finalFullW = if (effectiveRotation % 180 == 90) mergeOutput.fullHeight else mergeOutput.fullWidth
        val finalFullH = if (effectiveRotation % 180 == 90) mergeOutput.fullWidth else mergeOutput.fullHeight

        val entity = CapturedPhotoEntity(
            id = photoId,
            jpegPath = jpegFile.absolutePath,
            radianceBundlePath = bundleFile.absolutePath,
            fullWidth = finalFullW,
            fullHeight = finalFullH,
            bundleWidth = rotBundleDims.first,
            bundleHeight = rotBundleDims.second,
            iso = mergeOutput.baseIso,
            baseExposureNs = mergeOutput.baseExposureNs,
            dynamicRangeStops = mergeOutput.responseCurve.dynamicRangeStops,
            awbKelvin = mergeOutput.awbResult.kelvin,
            awbTint = mergeOutput.awbResult.tint,
            usedSmartCache = usedSmartCache,
            usedHighlightRecovery = usedHighlightRecovery
        )
        photoDao.insertPhoto(entity)
        pruneExcessPhotos(MAX_IN_APP_PHOTOS)
        entity
    }

    suspend fun autoExportCaptureToGallery(photoId: String, bitmap: Bitmap): ExportResult =
        withContext(Dispatchers.IO) {
            val hasGainmap = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                runCatching { bitmap.hasGainmap() }.getOrDefault(false)
            val displayName = if (hasGainmap) "${photoId}_TRUE_UHDR" else "${photoId}_TRUE"
            bundleStore.exportJpegToGalleryWithResult(displayName, bitmap)
        }

    suspend fun pruneExcessPhotos(maxKeep: Int = MAX_IN_APP_PHOTOS): Int = withContext(Dispatchers.IO) {
        val all = photoDao.getAllPhotosOnce()
        val excessIds = selectIdsToPrune(all.map { it.id }, maxKeep)
        if (excessIds.isEmpty()) return@withContext 0
        val excessSet = excessIds.toHashSet()
        val toRemove = all.filter { it.id in excessSet }
        photoDao.deletePhotosByIds(excessIds)
        for (p in toRemove) {
            bundleStore.deletePhotoFiles(p.jpegPath, p.radianceBundlePath)
        }
        toRemove.size
    }

    suspend fun getPhotoById(id: String): CapturedPhotoEntity? = withContext(Dispatchers.IO) {
        photoDao.getPhotoById(id)
    }

    suspend fun loadRadianceBundle(bundlePath: String): LoadedRadianceBundle? = withContext(Dispatchers.IO) {
        bundleStore.loadRadianceBundle(bundlePath)
    }

    suspend fun saveEditedPhoto(
        photo: CapturedPhotoEntity,
        renderedBitmap: Bitmap,
        evOffset: Float,
        tempShift: Int,
        tintShift: Int,
        exportFormat: ExportFormat = ExportFormat.STANDARD_JPEG,
        bundleWidth: Int = 0,
        bundleHeight: Int = 0,
        linearRgb: FloatArray? = null
    ): ExportResult = withContext(Dispatchers.IO) {
        bundleStore.overwritePrivateJpeg(photo.jpegPath, renderedBitmap)
        photoDao.updateEditParams(photo.id, evOffset, tempShift, tintShift)
        val suffix = if (evOffset == 0f) "TRUE" else String.format(Locale.US, "EV%+.1f", evOffset)
        when (exportFormat) {
            ExportFormat.ULTRA_HDR_JPEG -> {
                bundleStore.exportJpegToGalleryWithResult("${photo.id}_${suffix}_UHDR", renderedBitmap)
            }
            ExportFormat.LINEAR_FLOAT32_TIFF -> {
                if (linearRgb != null && bundleWidth > 0 && bundleHeight > 0) {
                    bundleStore.exportTiffToGallery(
                        displayName = "${photo.id}_${suffix}_32F",
                        width = bundleWidth,
                        height = bundleHeight,
                        linearRgb = linearRgb
                    )
                } else {
                    ExportResult(false, "")
                }
            }
            ExportFormat.STANDARD_JPEG -> {
                bundleStore.exportJpegToGalleryWithResult("${photo.id}_$suffix", renderedBitmap)
            }
        }
    }

    suspend fun deletePhoto(photo: CapturedPhotoEntity) = withContext(Dispatchers.IO) {
        photoDao.deletePhotoById(photo.id)
        bundleStore.deletePhotoFiles(photo.jpegPath, photo.radianceBundlePath)
    }

    suspend fun deletePhotos(photos: List<CapturedPhotoEntity>) = withContext(Dispatchers.IO) {
        if (photos.isEmpty()) return@withContext
        photoDao.deletePhotosByIds(photos.map { it.id })
        for (p in photos) {
            bundleStore.deletePhotoFiles(p.jpegPath, p.radianceBundlePath)
        }
    }
}
