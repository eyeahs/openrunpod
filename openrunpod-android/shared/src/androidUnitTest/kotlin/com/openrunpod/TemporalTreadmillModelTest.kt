package com.openrunpod

import com.openrunpod.algo.AccelCalibrator
import com.openrunpod.algo.Vec3
import com.openrunpod.ml.RawSpeedCase
import com.openrunpod.ml.RestLearningMonitor
import com.openrunpod.pipeline.CutoffRule
import com.openrunpod.data.SessionStore
import com.openrunpod.pipeline.TemporalRetraining
import com.openrunpod.pipeline.TemporalEstimate
import com.openrunpod.pipeline.TemporalImuWindow
import com.openrunpod.pipeline.TemporalTreadmillModel
import com.openrunpod.pipeline.TreadmillCutoffEvaluation
import com.openrunpod.pipeline.TreadmillCutoffs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.io.File

class TemporalTreadmillModelTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun fullRetrainingUpdatesConvolutionGruAndOutputWeights() {
        val store = SessionStore(folder.newFolder())
        val conditions = listOf(0 to 7, 1 to 9, 3 to 11, 5 to 12)
        val records = conditions.mapIndexed { index, (grade, speed) ->
            File(store.root, "20261202_12000${index}_ml_${grade}_${speed}").apply { mkdirs() }.also { dir ->
                val purpose = if (index == 3) "Validation" else "Training"
                File(dir, "meta.txt").writeText(
                    "source=imu_speed_training\ninitial_incline_degrees=0.3\ntreadmill_grade_pct=$grade\ncapture_purpose=$purpose\n",
                )
                File(dir, "labels.txt").writeText("1795844205996,0,$speed,$speed,$grade,$grade,0\n")
                File(dir, "training_windows.csv").bufferedWriter().use { windows ->
                    windows.appendLine("first_idx,last_idx,seconds")
                    repeat(10) { windows.appendLine("${it * 1600},${it * 1600 + 1599},2.0") }
                }
                File(dir, "raw.csv").bufferedWriter().use { raw ->
                    raw.appendLine("idx,gx,gy,gz,ax,ay,az")
                    repeat(16000) { sample ->
                        val gyro = if (sample % (400 + index * 8) < 200) 1800 else -1800
                        raw.appendLine("$sample,$gyro,500,0,0,0,2048")
                    }
                }
            }
        }
        val asset = listOf(File("../app/src/main/assets"), File("app/src/main/assets"))
            .map { File(it, TemporalTreadmillModel.ASSET) }.first(File::isFile).readBytes()
        val trained = TemporalRetraining.train(asset, store) {}
        val model = TemporalTreadmillModel.read(trained.inputStream())
        assertTrue(records.take(3).all { it.name in model.knownSessions })
        assertTrue(records.last().name !in model.knownSessions)
        fun firstWeights(asset: ByteArray): FloatArray {
            val buffer = ByteBuffer.wrap(asset)
            buffer.position(8)
            repeat(buffer.int) {
                val length = buffer.short.toInt() and 65535
                buffer.position(buffer.position() + length)
            }
            assertEquals(3, buffer.int)
            buffer.position(buffer.position() + 19 * 4)
            return FloatArray(8548) { buffer.float }
        }
        val before = firstWeights(asset)
        val after = firstWeights(trained)
        for (layer in listOf(0 until 880, 880 until 3592, 3592 until 6496, 6496 until 8512, 8512 until 8548)) {
            assertTrue(layer.any { before[it] != after[it] })
        }
    }

    @Test
    fun packagedModelMatchesPyTorchOnIdenticalRawWaveform() {
        val asset = listOf(File("../app/src/main/assets"), File("app/src/main/assets"))
            .map { File(it, TemporalTreadmillModel.ASSET) }.first(File::isFile)
        val model = TemporalTreadmillModel.read(asset.inputStream())
        val wave = FloatArray(800 * 6) { i ->
            val frame = i / 6
            val channel = i % 6
            (((frame * 13 + channel * 53) % 641 - 320) * 4 + if (channel == 5) 2048 else 0).toFloat()
        }
        val prediction = checkNotNull(model.predict(wave, 0.3))
        assertEquals(5.62352840, prediction.speedKmh, 1e-4)
        assertEquals(3.27440698, prediction.settingGradePct, 1e-4)
        val corrections = model.correction(TemporalEstimate(8.75, 2.4))
        assertEquals(0.035471439, corrections.speedKmh, 1e-5)
        assertEquals(0.096236822, corrections.settingGradePct, 1e-5)
        assertTrue(model.knownSessions.isNotEmpty())
    }

    @Test
    fun packagedStartupModelsMatchPyTorch() {
        val asset = listOf(File("../app/src/main/assets"), File("app/src/main/assets"))
            .map { File(it, TemporalTreadmillModel.STARTUP_ASSET) }.first(File::isFile)
        val predict = TemporalTreadmillModel.readStartup(asset.inputStream())
        val wave = FloatArray(1200) { i ->
            val frame = i / 6
            val channel = i % 6
            (((frame * 13 + channel * 53) % 641 - 320) * 4 + if (channel == 5) 2048 else 0).toFloat()
        }
        val first = checkNotNull(predict(wave.copyOf(600), 0.3))
        assertEquals(5.37275025, first.speedKmh, 1e-4)
        assertEquals(3.09077880, first.settingGradePct, 1e-4)
        val second = checkNotNull(predict(wave, 0.3))
        assertEquals(5.56577140, second.speedKmh, 1e-4)
        assertEquals(2.88324891, second.settingGradePct, 1e-4)
        assertNull(predict(FloatArray(4800), 0.3))
    }

    @Test
    fun startupEmitsShortWindowsThenRollsEightSeconds() {
        val window = TemporalImuWindow()
        val snapshots = (1..1000).mapNotNull { frame ->
            val axes = ShortArray(6) { frame.toShort() }
            window.push(axes, 0, 0.01, startup = true)?.let { frame to it }
        }
        assertEquals(
            listOf(100 to 600, 200 to 1200, 400 to 1200, 600 to 1200, 800 to 4800, 1000 to 4800),
            snapshots.map { (frame, wave) -> frame to wave.size },
        )
        assertEquals(201f, snapshots[2].second.first(), 0f)
        assertEquals(1f, snapshots[4].second.first(), 0f)
        assertEquals(201f, snapshots[5].second.first(), 0f)
        window.reset()
        val axes = ShortArray(6)
        repeat(99) { assertNull(window.push(axes, 0, 0.01, startup = true)) }
        assertEquals(600, window.push(axes, 0, 0.01, startup = true)?.size)
    }

    @Test
    fun resamplingWaitsForEightSecondsAndResetsHistory() {
        val window = TemporalImuWindow()
        val axes = shortArrayOf(1, 2, 3, 4, 5, 6)
        repeat(799) { assertNull(window.push(axes, 0, 0.01)) }
        val wave = checkNotNull(window.push(axes, 0, 0.01))
        assertEquals(4800, wave.size)
        assertEquals(6f, wave.last(), 0f)
        window.reset()
        repeat(200) { assertNull(window.push(axes, 0, 0.01)) }
    }

    @Test
    fun cutoffRequiresUnusedLowAndHighValidation() {
        fun capture(speed: Int, grade: Int, validation: Boolean, predictedSpeed: Double, delta: Double) =
            TreadmillCutoffEvaluation.Record(
                "$speed:$grade:$validation", RawSpeedCase(grade, speed), validation,
                listOf(TreadmillCutoffEvaluation.Trial(
                    TemporalEstimate(speed.toDouble(), grade.toDouble()),
                    TemporalEstimate(predictedSpeed, grade.toDouble()),
                    TemporalEstimate(delta, 0.0),
                )),
            )
        val previous = TreadmillCutoffs(CutoffRule(10.0), CutoffRule(10.0))
        val training = listOf(capture(9, 1, false, 9.0, 0.5), capture(11, 1, false, 11.0, 0.5))
        val lowTest = capture(9, 2, true, 9.0, 0.5)
        val highTest = capture(11, 2, true, 11.0, 0.5)
        assertEquals(previous, TreadmillCutoffEvaluation.compare(training + lowTest, previous).cutoffs)
        val result = TreadmillCutoffEvaluation.compare(training + lowTest + highTest, previous)
        assertEquals(0.0, result.cutoffs.speed.stopKmh, 0.0)
        assertEquals(previous.grade, result.cutoffs.grade)
        assertEquals(result.cutoffs, TreadmillCutoffs.decode(result.cutoffs.encode()))
    }

    @Test
    fun highSpeedCorrectionNeedsIndependentImprovement() {
        fun record(speed: Double, predicted: Double, validation: Boolean = false) =
            TreadmillCutoffEvaluation.Record(
                "$speed-$validation", RawSpeedCase(0.0, speed), validation,
                listOf(TreadmillCutoffEvaluation.Trial(
                    TemporalEstimate(speed, 0.0), TemporalEstimate(predicted, 0.0), TemporalEstimate(0.0, 0.0),
                )),
            )
        val development = listOf(record(14.5, 14.0), record(15.5, 15.0))
        val current = TreadmillCutoffs()
        assertNull(TreadmillCutoffEvaluation.compare(development, current).cutoffs.highSpeed)
        assertNull(TreadmillCutoffEvaluation.compare(development + record(15.0, 14.5), current).cutoffs.highSpeed)
        val chosen = TreadmillCutoffEvaluation.compare(
            development + record(15.0, 14.5, validation = true), current,
        ).cutoffs
        assertNotNull(chosen.highSpeed)
        assertEquals(chosen, TreadmillCutoffs.decode(chosen.encode()))
        assertEquals(12.3, chosen.apply(TemporalEstimate(12.3, 1.0), TemporalEstimate(0.0, 0.0)).speedKmh, 1e-6)
        val worse = TreadmillCutoffEvaluation.compare(
            development + record(15.0, 15.0, validation = true), chosen,
        ).cutoffs
        assertNull(worse.highSpeed)
    }

    @Test
    fun restLearningAcceptsShortVibrationAndRejectsFootRotation() {
        val rest = RestLearningMonitor(10.0)
        val gravity = AccelCalibrator.G
        val bias = Vec3(0.01, -0.025, 0.015)
        var result: Vec3? = null
        repeat(1000) { i ->
            val vibration = if (i % 2 == 0) 1.0 else -1.0
            result = rest.push(Vec3(0.65 * vibration, 0.0, gravity), bias + Vec3(0.05 * vibration, 0.0, 0.0), 0.01) ?: result
        }
        assertNotNull(result)
        assertEquals(bias.x, checkNotNull(result).x, 1e-8)
        repeat(400) { rest.push(Vec3(0.0, 0.0, gravity), bias, 0.01) }
        assertTrue(rest.seconds > 3.9)
        assertNull(rest.push(Vec3(0.0, 0.0, gravity), Vec3(0.5, 0.0, 0.0), 0.01))
        assertEquals(0.0, rest.seconds, 0.0)
    }
}
