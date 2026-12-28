package com.openrunpod.data

import com.openrunpod.platform.toDegrees
import com.openrunpod.algo.AccelCalibration
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.atan

data class MeasurementSettings(
    val displayKmh: Double = 10.0,
    val displayGrade: Double = 0.0,
    val deckOffsetPct: Double = 0.0,
) {
    /** Base angle measured at a displayed 0% grade. Convert legacy percentage values back to degrees. */
    val deckAngleDegrees: Double get() = toDegrees(atan(deckOffsetPct / 100.0))
}

data class Settings(
    val measurement: MeasurementSettings = MeasurementSettings(),
)

interface SettingsRepository {
    val settings: StateFlow<Settings>
    val accelCalibration: AccelCalibration?


    fun setDisplayKmh(value: Double)

    fun setDisplayGrade(value: Double)

    fun setDeckAngleDegrees(value: Double)

}
