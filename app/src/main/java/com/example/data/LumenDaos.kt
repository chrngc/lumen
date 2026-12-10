package com.example.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface CalibrationCurveDao {

    @Query("SELECT * FROM calibration_curves ORDER BY updatedAt DESC")
    fun getAllCurves(): Flow<List<CalibrationCurveEntity>>

    @Query("SELECT COUNT(*) FROM calibration_curves")
    fun getCurveCount(): Flow<Int>

    @Query(
        """
        SELECT * FROM calibration_curves
        WHERE cameraId = :cameraId
        ORDER BY ABS(ambientLuminanceLog2 - :ambientLog2) + ABS(iso - :iso) * 0.005 ASC
        LIMIT 1
        """
    )
    suspend fun findClosestCurve(
        cameraId: String,
        ambientLog2: Float,
        iso: Int
    ): CalibrationCurveEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCurve(curve: CalibrationCurveEntity)

    @Query("DELETE FROM calibration_curves")
    suspend fun clearAll()
}

@Dao
interface CapturedPhotoDao {

    @Query("SELECT * FROM captured_photos ORDER BY createdAt DESC")
    fun getAllPhotos(): Flow<List<CapturedPhotoEntity>>

    @Query("SELECT * FROM captured_photos WHERE id = :id LIMIT 1")
    suspend fun getPhotoById(id: String): CapturedPhotoEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPhoto(photo: CapturedPhotoEntity)

    @Query(
        """
        UPDATE captured_photos
        SET appliedEvOffset = :evOffset,
            appliedTempShift = :tempShift,
            appliedTintShift = :tintShift
        WHERE id = :id
        """
    )
    suspend fun updateEditParams(id: String, evOffset: Float, tempShift: Int, tintShift: Int)

    @Query("SELECT * FROM captured_photos ORDER BY createdAt DESC")
    suspend fun getAllPhotosOnce(): List<CapturedPhotoEntity>

    @Query("DELETE FROM captured_photos WHERE id = :id")
    suspend fun deletePhotoById(id: String)

    @Query("DELETE FROM captured_photos WHERE id IN (:ids)")
    suspend fun deletePhotosByIds(ids: List<String>)
}
