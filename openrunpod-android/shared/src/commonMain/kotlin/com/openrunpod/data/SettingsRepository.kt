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
    /** 트레드밀 표시 0%에서 수평계로 측정한 기본 각도. 저장된 기존 경사율도 역변환한다. */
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
