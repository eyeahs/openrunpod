package com.openrunpod

import com.openrunpod.pipeline.SplitTreadmillModel
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SplitTreadmillModelTest {
    private fun asset(name: String) = listOf("app/src/main/assets", "../app/src/main/assets")
        .map { File(it, name) }.first(File::isFile)

    @Test
    fun packagedModelsMatchPyTorchAndApplyGradeCorrection() {
        val model = SplitTreadmillModel.read(asset("treadmill-m09-m03-v1.bin").inputStream())
        val wave = FloatArray(4800) { (it * 271 % 6001 - 3000).toFloat() }
        val estimate = checkNotNull(model.predict(wave, 0.2))
        assertEquals(7.283283233642578, estimate.speedKmh, 0.0001)
        assertEquals(1.99258553981781 - SplitTreadmillModel.gradeCorrectionPct(7.283283233642578), estimate.settingGradePct, 0.0001)
        assertNull(model.predict(FloatArray(4800), 0.2))
    }

    @Test
    fun packagedModelStartsWithM08SpeedAndUsesNewGradeHead() {
        val current = SplitTreadmillModel.read(asset(SplitTreadmillModel.ASSET).inputStream())
        val wave = FloatArray(4800) { (it * 271 % 6001 - 3000).toFloat() }
        for ((angle, speed, grade) in listOf(
            Triple(0.2, 7.660989761352539, 0.5228835344314575),
            Triple(-0.45, 7.549265384674072, 0.6208964586257935),
        )) {
            val estimate = checkNotNull(current.predict(wave, angle, SplitTreadmillModel.SpeedSwitch()))
            assertEquals(speed, estimate.speedKmh, 0.0001)
            assertEquals(grade, estimate.settingGradePct, 0.0001)
        }
        assertNull(current.predict(FloatArray(4800), 0.2))
    }

    @Test
    fun highSpeedMustPersistBeforeSwitchAndResetsAfterGap() {
        val switch = SplitTreadmillModel.SpeedSwitch()
        assertEquals(0.0, switch.weight(12.4, 0), 1e-8)
        assertEquals(0.0, switch.weight(12.4, 2001), 1e-8)
        assertEquals(0.25, switch.weight(12.4, 4000), 1e-8)
        assertEquals(0.75, switch.weight(12.4, 6000), 1e-8)
        assertEquals(1.0, switch.weight(12.4, 8000), 1e-8)
        assertEquals(0.5, switch.weight(11.4, 10000), 1e-8)
        assertEquals(0.0, switch.weight(11.4, 12000), 1e-8)
        assertEquals(0.0, switch.weight(12.4, 16000), 1e-8)
    }

    @Test
    fun speedAssistantBlendsOnlyInsideItsTwoBands() {
        for (start in listOf(6.0, 12.0)) {
            assertEquals(0.0, SplitTreadmillModel.bandWeight(start - 0.1, start), 1e-8)
            assertEquals(0.25, SplitTreadmillModel.bandWeight(start + 0.125, start), 1e-8)
            assertEquals(0.5, SplitTreadmillModel.bandWeight(start + 0.5, start), 1e-8)
            assertEquals(0.0, SplitTreadmillModel.bandWeight(start + 1.0, start), 1e-8)
        }
    }

    @Test
    fun correctionPassesThroughThreeTargetsAndClampsOutsideThem() {
        for ((speed, correction) in listOf(4.0 to 0.05, 6.0 to 0.05, 10.0 to 0.20, 15.0 to 0.0, 18.0 to 0.0)) {
            assertEquals(correction, SplitTreadmillModel.gradeCorrectionPct(speed), 1e-10)
        }
    }
}
