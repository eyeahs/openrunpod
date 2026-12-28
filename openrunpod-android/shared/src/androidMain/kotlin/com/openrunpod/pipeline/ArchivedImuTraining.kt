package com.openrunpod.pipeline

import com.openrunpod.algo.AccelCalibration
import com.openrunpod.algo.ImuCadenceEstimator
import com.openrunpod.algo.StrideEstimator
import com.openrunpod.data.SessionStore
import com.openrunpod.ml.ImuMetricExample
import com.openrunpod.ml.MIN_RAW_WINDOWS_PER_CASE
import com.openrunpod.ml.RAW_WINDOW_SECONDS
import com.openrunpod.ml.RAW_WINDOWS_PER_CASE
import com.openrunpod.ml.RawSpeedCase
import com.openrunpod.ml.RawSpeedExample
import com.openrunpod.ml.RawSpeedWindow
import com.openrunpod.ml.SpeedInput
import com.openrunpod.ml.StrideMotion
import com.openrunpod.ml.StrideMotionExample
import com.openrunpod.ml.ZuptCalibrationExample
import com.openrunpod.ml.meanImuFeatures
import com.openrunpod.ml.sampleEvenly
import com.openrunpod.protocol.ImuConverter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

internal class ArchivedImuTraining(
    val speedCases: Map<SpeedInput, Map<RawSpeedCase, List<RawSpeedExample>>>,
    val metricExamples: Map<String, ImuMetricExample>,
) {
    companion object {
        private data class TimedFeatures(val endSeconds: Double, val features: DoubleArray)
        private data class TimedStride(val endSeconds: Double, val periodSeconds: Double)

        suspend fun load(store: SessionStore): ArchivedImuTraining {
            val speed = linkedMapOf<RawSpeedCase, List<RawSpeedExample>>()
            val metrics = linkedMapOf<String, ImuMetricExample>()
            for (dir in store.root.listFiles().orEmpty().sortedByDescending { it.name }) {
                val case = ImuTrainingRecording.speedCase(dir.name) ?: continue
                if (ImuTrainingRecording.purpose(dir) == TreadmillCapture.Validation) continue
                val (rows, example) = try {
                    read(dir, case)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    continue
                }
                if (rows.isNotEmpty()) speed.putIfAbsent(case, rows)
                if (example != null) metrics[dir.name] = example
            }
            return ArchivedImuTraining(mapOf(SpeedInput.RAW to speed), balanceTreadmillMetrics(metrics))
        }

        private fun balanceTreadmillMetrics(records: Map<String, ImuMetricExample>): Map<String, ImuMetricExample> {
            val balanced = records.toMutableMap()
            val groups = records.entries.filter { it.value.strideMotion.isNotEmpty() }
                .groupBy { trainingBucket(checkNotNull(ImuTrainingRecording.speedCase(it.key))) }
            for (group in groups.values) {
                val budget = RAW_WINDOWS_PER_CASE
                if (group.sumOf { it.value.strideMotion.size } <= budget) continue
                val quotas = IntArray(group.size)
                repeat(budget) {
                    val index = group.indices.filter { quotas[it] < group[it].value.strideMotion.size }
                        .minBy { quotas[it] }
                    quotas[index]++
                }
                for ((index, record) in group.withIndex()) {
                    balanced[record.key] = record.value.copy(strideMotion = spreadWindows(record.value.strideMotion, quotas[index]))
                }
            }
            return balanced
        }

        internal suspend fun read(dir: File, case: RawSpeedCase, minimumWindows: Int = MIN_RAW_WINDOWS_PER_CASE): Pair<List<RawSpeedExample>, ImuMetricExample?> {
            val context = currentCoroutineContext()
            val recording = ImuTrainingRecording(dir, respectTrainingExclusions = true)
            val speedKmh = recording.labels.events.firstOrNull()?.labelKmh
            require(speedKmh != null && speedKmh.isFinite() && speedKmh > 0 && recording.labels.voids.isEmpty() &&
                recording.labels.events.all { it.labelKmh == speedKmh && (it.displayGradePct ?: it.gradePct) == case.grade })

            val corrections = recording.corrections
            val window = RawSpeedWindow()
            val axesForModel = DoubleArray(6)
            val rows = mutableListOf<RawSpeedExample>()
            val cadence = ImuCadenceEstimator()
            var strideSeconds = 0.0
            var strideSpeedSum = 0.0
            val converter = ImuConverter(corrections.accel ?: AccelCalibration.IDENTITY, corrections.gyroCalibration)
            val strides = StrideEstimator()
            val motionWindows = mutableListOf<TimedFeatures>()
            val observedStrides = mutableListOf<TimedStride>()
            var elapsed = 0.0
            recording.forEachSample(onWindowEnd = window::reset) { index, axes, dt, gap ->
                context.ensureActive()
                if (gap) {
                    cadence.interrupt()
                    window.reset()
                    strides.reset()
                }
                val gyro = axes.gyroLsb(0)
                val accel = axes.accelLsb(0)
                elapsed += dt
                cadence.push(gyro, dt)
                fillImuAxes(accel, gyro, axesForModel)
                window.push(axesForModel, dt)?.takeIf { it.all(Double::isFinite) }?.let { features ->
                    rows += RawSpeedExample(features, speedKmh / 3.6)
                    motionWindows += TimedFeatures(elapsed, features)
                }
                strides.push(converter.sample(index, axes, 0), dt)?.let {
                    strideSeconds += it.timeSec
                    strideSpeedSum += it.zuptSpeed
                    observedStrides += TimedStride(elapsed - (index - it.endIndex) * dt, it.timeSec)
                }
            }
            val meanFeatures = meanImuFeatures(rows.map { it.features })?.takeIf { it.all(Double::isFinite) }
            val rpm = if (strideSeconds > 0.0) observedStrides.size * 60.0 / strideSeconds else cadence.estimateRpm()
            val grade = recording.referenceGradePct
            val motion = if (grade == null) emptyList() else motionWindows.mapNotNull { window ->
                val start = window.endSeconds - RAW_WINDOW_SECONDS
                val contained = observedStrides.filter { it.endSeconds - it.periodSeconds >= start && it.endSeconds <= window.endSeconds }
                if (contained.size < 2) return@mapNotNull null
                val period = contained.map(TimedStride::periodSeconds).average()
                StrideMotion.fromBelt(speedKmh / 3.6, grade, period)?.let { StrideMotionExample(window.features, it) }
            }
            val speedRows = rows.takeIf { it.size in minimumWindows..RAW_WINDOWS_PER_CASE }.orEmpty()
            val metrics = meanFeatures?.let {
                ImuMetricExample(
                    features = it,
                    gradePct = grade,
                    cadenceRpm = rpm,
                    strideMotion = sampleEvenly(motion),
                    treadmillIncline = recording.treadmillIncline,
                    zuptSpeed = if (observedStrides.isEmpty()) null else ZuptCalibrationExample(strideSpeedSum / observedStrides.size, speedKmh / 3.6),
                )
            }
            return speedRows to metrics
        }
    }
}
