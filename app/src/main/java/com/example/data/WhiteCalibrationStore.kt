package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.whiteCalibrationDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "lumenraw_white_calibration"
)

data class WhiteCalibrationProfile(
    val isCalibrated: Boolean = false,
    val corrR: Float = 1.0f,
    val corrG: Float = 1.0f,
    val corrB: Float = 1.0f,
    val measuredTintPercent: Int = 0,
    val calibratedAtMs: Long = 0L
)

class WhiteCalibrationStore(private val context: Context) {

    private object Keys {
        val IS_CALIBRATED = booleanPreferencesKey("is_calibrated")
        val CORR_R = floatPreferencesKey("corr_r")
        val CORR_G = floatPreferencesKey("corr_g")
        val CORR_B = floatPreferencesKey("corr_b")
        val MEASURED_TINT_PCT = intPreferencesKey("measured_tint_pct")
        val CALIBRATED_AT_MS = longPreferencesKey("calibrated_at_ms")
    }

    val profileFlow: Flow<WhiteCalibrationProfile> = context.whiteCalibrationDataStore.data.map { prefs ->
        val calibrated = prefs[Keys.IS_CALIBRATED] ?: false
        if (!calibrated) {
            WhiteCalibrationProfile()
        } else {
            WhiteCalibrationProfile(
                isCalibrated = true,
                corrR = (prefs[Keys.CORR_R] ?: 1.0f).coerceIn(0.6f, 1.6f),
                corrG = (prefs[Keys.CORR_G] ?: 1.0f).coerceIn(0.6f, 1.6f),
                corrB = (prefs[Keys.CORR_B] ?: 1.0f).coerceIn(0.6f, 1.6f),
                measuredTintPercent = prefs[Keys.MEASURED_TINT_PCT] ?: 0,
                calibratedAtMs = prefs[Keys.CALIBRATED_AT_MS] ?: 0L
            )
        }
    }

    suspend fun saveCalibration(profile: WhiteCalibrationProfile) {
        context.whiteCalibrationDataStore.edit { prefs ->
            prefs[Keys.IS_CALIBRATED] = true
            prefs[Keys.CORR_R] = profile.corrR
            prefs[Keys.CORR_G] = profile.corrG
            prefs[Keys.CORR_B] = profile.corrB
            prefs[Keys.MEASURED_TINT_PCT] = profile.measuredTintPercent
            prefs[Keys.CALIBRATED_AT_MS] = profile.calibratedAtMs
        }
    }

    suspend fun resetCalibration() {
        context.whiteCalibrationDataStore.edit { prefs ->
            prefs.clear()
        }
    }
}
