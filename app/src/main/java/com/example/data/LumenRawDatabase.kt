package com.example.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [CalibrationCurveEntity::class, CapturedPhotoEntity::class],
    version = 1,
    exportSchema = false
)
abstract class LumenRawDatabase : RoomDatabase() {
    abstract fun calibrationCurveDao(): CalibrationCurveDao
    abstract fun capturedPhotoDao(): CapturedPhotoDao

    companion object {
        @Volatile
        private var INSTANCE: LumenRawDatabase? = null

        fun getInstance(context: Context): LumenRawDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    LumenRawDatabase::class.java,
                    "lumen_raw.db"
                ).build().also { INSTANCE = it }
            }
        }
    }
}
