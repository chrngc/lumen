package com.example.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "calibration_curves")
data class CalibrationCurveEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val cameraId: String,
    val iso: Int,
    val baseExposureNs: Long,
    val ambientLuminanceLog2: Float,
    val piecewiseCurveSerialized: String,
    val awbGainR: Float,
    val awbGainG: Float,
    val awbGainB: Float,
    val kelvin: Int,
    val tint: Int,
    val sampleCount: Int = 1,
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "captured_photos")
data class CapturedPhotoEntity(
    @PrimaryKey val id: String,
    val jpegPath: String,
    val radianceBundlePath: String,
    val fullWidth: Int,
    val fullHeight: Int,
    val bundleWidth: Int,
    val bundleHeight: Int,
    val iso: Int,
    val baseExposureNs: Long,
    val dynamicRangeStops: Float,
    val awbKelvin: Int,
    val awbTint: Int,
    val usedSmartCache: Boolean,
    val usedHighlightRecovery: Boolean,
    val appliedEvOffset: Float = 0.0f,
    val appliedTempShift: Int = 0,
    val appliedTintShift: Int = 0,
    val createdAt: Long = System.currentTimeMillis()
)
