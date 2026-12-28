package com.openrunpod.ml

import com.openrunpod.ui.localized

import com.openrunpod.platform.plainDecimal
import com.openrunpod.protocol.PodProtocol
import kotlin.math.abs
import kotlin.math.sqrt

internal data class RawSpeedCase(val grade: Double, val speed: Double) {
    constructor(grade: Int, speed: Int) : this(grade.toDouble(), speed.toDouble())

    val key get() = "${grade.toString().removeSuffix(".0")}_${speed.toString().removeSuffix(".0")}"
    val title get() = "${plainDecimal(grade)}% · ${plainDecimal(speed)} km/h"

    companion object {
        val stationary = RawSpeedCase(0, 0)

        fun exercise(grade: Double, speed: Double): RawSpeedCase? =
            if (grade in -30.0..30.0 && speed > 0.0 && speed <= MAX_EXERCISE_SPEED_KMH) {
                RawSpeedCase(if (grade == 0.0) 0.0 else grade, speed)
            } else null

        fun fromKey(key: String): RawSpeedCase? {
            if (key == stationary.key) return stationary
            val (grade, speed) = key.split('_').takeIf { it.size == 2 } ?: return null
            return exercise(grade.toDoubleOrNull() ?: return null, speed.toDoubleOrNull() ?: return null)
                ?.takeIf { it.key == key }
        }
    }
}

internal enum class SpeedInput(
    private val ko: String, private val en: String,
    private val detailKo: String, private val detailEn: String,
) {
    RAW("원시값", "Raw", "가속도·자이로 원시값", "Raw accelerometer and gyro readings"),
    PARTIAL("부분 보정", "Partial", "자이로 영점", "Gyro zero offset"),
    FULL("전체 보정", "Full", "가속도계 6면 + 자이로 영점·회전 보정", "Six-position accelerometer and gyro offset and rotation calibration"),
    HISTORY("원시·보정 시계열", "Raw and corrected history", "최근 1초의 원시·보정 신호와 그 직전 0.5초의 보정 신호", "One second of raw and corrected readings plus the previous 0.5 s of corrected data"),
    ;

    val title get() = localized(ko, en)
    val detail get() = localized(detailKo, detailEn)

    val needsFullCalibration get() = this == FULL || this == HISTORY
}

internal val legacyRawSpeedCases = listOf(0, 1).flatMap { grade ->
    listOf(6, 9, 12).map { speed -> RawSpeedCase(grade, speed) }
}

internal const val RAW_TRAINING_SECONDS = 60
internal const val MAX_EXERCISE_SPEED_KMH = 30.0
internal const val RAW_PREPARE_MS = 15_000L
internal const val REST_TRAINING_SECONDS = 10
internal const val RAW_WINDOW_SECONDS = 2
internal const val RAW_WINDOWS_PER_CASE = RAW_TRAINING_SECONDS / RAW_WINDOW_SECONDS
internal const val MIN_RAW_WINDOWS_PER_CASE = 20
internal const val LEGACY_RAW_FEATURE_COUNT = 18
private const val AXES = 6
private const val BIN_SECONDS = 0.025
private const val TIME_EPSILON = 1e-9
private val TIMESCALE_BINS = intArrayOf(4, 12) // nominally 100 ms and 300 ms
internal val TEMPORAL_RAW_FEATURE_COUNT = LEGACY_RAW_FEATURE_COUNT + AXES * TIMESCALE_BINS.size
internal val MAGNITUDE_RAW_FEATURE_COUNT = TEMPORAL_RAW_FEATURE_COUNT + 2 * (2 + TIMESCALE_BINS.size)
internal val RAW_FEATURE_COUNT = MAGNITUDE_RAW_FEATURE_COUNT + 1
internal val HISTORY_FEATURE_COUNT = 3 * RAW_FEATURE_COUNT
private const val HISTORY_RECENT_SECONDS = 1.0
private const val HISTORY_EARLIER_SECONDS = 0.5
internal const val HISTORY_WINDOW_SECONDS = HISTORY_RECENT_SECONDS + HISTORY_EARLIER_SECONDS
internal const val MIN_HISTORY_WINDOWS_PER_CASE = 16
private const val GYRO_AXES = 3

internal data class RawSpeedExample(val features: DoubleArray, val speedMps: Double)

/** Statistics of 25 ms means per axis. Use all six gyro and acceleration signals directly. */
internal class RawSpeedWindow(
    private val seconds: Double = RAW_WINDOW_SECONDS.toDouble(),
    includeMotionFeatures: Boolean = false,
) {
    private val motion = if (includeMotionFeatures) MotionBinFeatures() else null
    private val averagedAxes = motion?.let { DoubleArray(AXES) }
    private val bin = DoubleArray(6)
    private val sum = DoubleArray(AXES + 2)
    private val squares = DoubleArray(sum.size)
    private val change = DoubleArray(6)
    private val history = Array(TIMESCALE_BINS.last()) { DoubleArray(sum.size) }
    private val lagChanges = Array(TIMESCALE_BINS.size) { DoubleArray(sum.size) }
    private var binSeconds = 0.0
    private var bins = 0
    private var elapsed = 0.0
    private val previousAcceleration = DoubleArray(3)
    private var previousDt = 0.0
    private var maxJerk = 0.0

    fun push(values: DoubleArray, dt: Double): DoubleArray? {
        // Compute the derivative before binning. Acceleration inputs are in sensor counts.
        if (previousDt > 0.0) {
            val dx = values[3] - previousAcceleration[0]
            val dy = values[4] - previousAcceleration[1]
            val dz = values[5] - previousAcceleration[2]
            maxJerk = maxOf(maxJerk, sqrt(dx * dx + dy * dy + dz * dz) * PodProtocol.ACC_G_PER_LSB / previousDt)
        }
        values.copyInto(previousAcceleration, startIndex = 3, endIndex = 6)
        previousDt = dt
        for (axis in bin.indices) bin[axis] += values[axis] * dt
        binSeconds += dt
        elapsed += dt
        val fullBin = binSeconds + TIME_EPSILON >= BIN_SECONDS
        val fullWindow = elapsed + TIME_EPSILON >= seconds
        if (!fullBin && !fullWindow) return null

        // The norm of each averaged triad is invariant under a fixed change of sensor axes.
        for (channel in sum.indices) {
            val value = when (channel) {
                AXES -> magnitudeOfBin(0)
                AXES + 1 -> magnitudeOfBin(GYRO_AXES)
                else -> bin[channel] / binSeconds
            }
            sum[channel] += value
            squares[channel] += value * value
            if (channel < AXES && bins > 0) change[channel] += abs(value - history[(bins - 1) % history.size][channel])
            if (fullBin) {
                for ((lagIndex, lag) in TIMESCALE_BINS.withIndex()) {
                    if (bins >= lag) lagChanges[lagIndex][channel] += abs(value - history[(bins - lag) % history.size][channel])
                }
            }
            history[bins % history.size][channel] = value
        }
        if (motion != null && averagedAxes != null) {
            for (axis in averagedAxes.indices) averagedAxes[axis] = bin[axis] / binSeconds
            val latest = history[bins % history.size]
            motion.add(averagedAxes, binSeconds, elapsed, latest[AXES], latest[AXES + 1])
        }
        bin.fill(0.0)
        val completeBins = bins + if (fullBin) 1 else 0
        binSeconds = 0.0
        bins++
        if (!fullWindow) return null
        val features = DoubleArray(if (motion == null) RAW_FEATURE_COUNT else MOTION_FEATURE_COUNT)
        for (axis in bin.indices) {
            val mean = sum[axis] / bins
            features[axis] = mean
            features[axis + 6] = sqrt((squares[axis] / bins - mean * mean).coerceAtLeast(0.0))
            features[axis + 12] = change[axis] / (bins - 1).coerceAtLeast(1)
            for ((lagIndex, lag) in TIMESCALE_BINS.withIndex()) {
                features[LEGACY_RAW_FEATURE_COUNT + AXES * lagIndex + axis] =
                    lagChanges[lagIndex][axis] / (completeBins - lag).coerceAtLeast(1)
            }
        }
        for (channel in AXES until sum.size) {
            val featureStart = TEMPORAL_RAW_FEATURE_COUNT + (channel - AXES) * (2 + TIMESCALE_BINS.size)
            val mean = sum[channel] / bins
            features[featureStart] = mean
            features[featureStart + 1] = sqrt((squares[channel] / bins - mean * mean).coerceAtLeast(0.0))
            for ((lagIndex, lag) in TIMESCALE_BINS.withIndex()) {
                features[featureStart + 2 + lagIndex] = lagChanges[lagIndex][channel] / (completeBins - lag).coerceAtLeast(1)
            }
        }
        features[MAGNITUDE_RAW_FEATURE_COUNT] = maxJerk
        motion?.write(features)
        reset()
        return features
    }

    private fun magnitudeOfBin(offset: Int): Double {
        val x = bin[offset]
        val y = bin[offset + 1]
        val z = bin[offset + 2]
        return sqrt(x * x + y * y + z * z) / binSeconds
    }

    fun reset() {
        motion?.reset()
        bin.fill(0.0)
        sum.fill(0.0)
        squares.fill(0.0)
        change.fill(0.0)
        lagChanges.forEach { it.fill(0.0) }
        bins = 0
        binSeconds = 0.0
        elapsed = 0.0
        previousDt = 0.0
        maxJerk = 0.0
    }
}

/** Start a two-second feature window every 0.5 seconds for live predictions. */
internal class LiveRawSpeedWindows(includeMotionFeatures: Boolean = false) {
    private val windows = List(RAW_WINDOW_SECONDS * 2) { RawSpeedWindow(includeMotionFeatures = includeMotionFeatures) }
    private var elapsed = 0.0

    fun push(values: DoubleArray, dt: Double): DoubleArray? {
        var features: DoubleArray? = null
        for ((index, window) in windows.withIndex()) {
            if (elapsed + 1e-9 < index * 0.5) break
            window.push(values, dt)?.let { features = it }
        }
        elapsed = (elapsed + dt).coerceAtMost(RAW_WINDOW_SECONDS.toDouble())
        return features
    }

    fun reset() {
        windows.forEach(RawSpeedWindow::reset)
        elapsed = 0.0
    }
}

/** Keep time bins of raw and corrected features for the last second and corrected features for the preceding 0.5 s. */
internal class HistorySpeedWindows(private val updateSeconds: Double) {
    private class Window {
        private val earlier = RawSpeedWindow(HISTORY_EARLIER_SECONDS)
        private val recentRaw = RawSpeedWindow(HISTORY_RECENT_SECONDS)
        private val recentCorrected = RawSpeedWindow(HISTORY_RECENT_SECONDS)
        private var earlierFeatures: DoubleArray? = null

        fun push(raw: DoubleArray, corrected: DoubleArray, dt: Double): DoubleArray? {
            val past = earlierFeatures
            if (past == null) {
                earlierFeatures = earlier.push(corrected, dt)
                return null
            }
            val latestRaw = recentRaw.push(raw, dt)
            val latestCorrected = recentCorrected.push(corrected, dt)
            if (latestRaw == null || latestCorrected == null) return null
            earlierFeatures = null
            return DoubleArray(HISTORY_FEATURE_COUNT).also { features ->
                latestRaw.copyInto(features)
                latestCorrected.copyInto(features, RAW_FEATURE_COUNT)
                past.copyInto(features, 2 * RAW_FEATURE_COUNT)
            }
        }

        fun reset() {
            earlier.reset()
            recentRaw.reset()
            recentCorrected.reset()
            earlierFeatures = null
        }
    }

    private val windows = List((HISTORY_WINDOW_SECONDS / updateSeconds).toInt()) { Window() }
    private var elapsed = 0.0

    fun push(raw: DoubleArray, corrected: DoubleArray, dt: Double): DoubleArray? {
        var features: DoubleArray? = null
        for ((index, window) in windows.withIndex()) {
            if (elapsed + TIME_EPSILON < index * updateSeconds) break
            window.push(raw, corrected, dt)?.let { features = it }
        }
        elapsed = (elapsed + dt).coerceAtMost(HISTORY_WINDOW_SECONDS)
        return features
    }

    fun reset() {
        windows.forEach(Window::reset)
        elapsed = 0.0
    }
}

internal fun hasRunningSignal(features: DoubleArray): Boolean =
    sqrt((6..8).sumOf { features[it] * features[it] }) * PodProtocol.GYRO_DPS_PER_LSB >= 20.0
