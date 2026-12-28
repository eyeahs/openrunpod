package com.openrunpod.ml

import com.openrunpod.algo.Vec3
import com.openrunpod.protocol.PodProtocol
import kotlin.math.exp
import kotlin.math.ln1p
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal data class LandingFrame(
    val seconds: Double,
    val acceleration: Double,
    val rotation: Double,
    val accelerationChange: Double,
    val rotationChange: Double,
    val accelerationExtrema: LandingExtrema? = null,
)

internal data class LandingExtrema(
    val minimumG: Double,
    val minimumOffsetSeconds: Double,
    val maximumG: Double,
    val maximumOffsetSeconds: Double,
)

/** Keep the averaged axes and the extrema of the original acceleration magnitude for each bin. */
internal class LandingFrames {
    private var gyro = Vec3.ZERO
    private var acc = Vec3.ZERO
    private var previousGyro: Vec3? = null
    private var previousAcc: Vec3? = null
    private var inBin = 0.0
    private var frameEnd = 0.0
    private var minAcceleration = Double.POSITIVE_INFINITY
    private var maxAcceleration = Double.NEGATIVE_INFINITY
    private var minOffset = 0.0
    private var maxOffset = 0.0

    fun reset(seconds: Double) {
        previousGyro = null
        previousAcc = null
        frameEnd = seconds
        clearBin()
    }

    fun push(gyroLsb: Vec3, accelLsb: Vec3, dt: Double, emit: (LandingFrame) -> Unit) {
        if (dt <= 1e-9) return
        // The sample timestamp belongs to this bin, even when its weighted mean spans two bins.
        val magnitude = accelLsb.norm() * PodProtocol.ACC_G_PER_LSB
        if (magnitude < minAcceleration) {
            minAcceleration = magnitude
            minOffset = inBin
        }
        if (magnitude > maxAcceleration) {
            maxAcceleration = magnitude
            maxOffset = inBin
        }
        var remaining = dt
        while (remaining > 1e-9) {
            val time = minOf(remaining, LANDING_BIN_SECONDS - inBin)
            gyro += gyroLsb * time
            acc += accelLsb * time
            remaining -= time
            inBin += time
            if (inBin + 1e-9 < LANDING_BIN_SECONDS) continue
            val w = gyro * (PodProtocol.GYRO_DPS_PER_LSB / inBin)
            val a = acc * (PodProtocol.ACC_G_PER_LSB / inBin)
            frameEnd += LANDING_BIN_SECONDS
            emit(LandingFrame(frameEnd - LANDING_BIN_SECONDS / 2, a.norm(), w.norm(),
                previousAcc?.let { (a - it).norm() } ?: 0.0,
                previousGyro?.let { (w - it).norm() } ?: 0.0,
                if (maxAcceleration.isFinite()) LandingExtrema(minAcceleration, minOffset, maxAcceleration, maxOffset) else null))
            previousAcc = a
            previousGyro = w
            clearBin()
        }
    }

    private fun clearBin() {
        gyro = Vec3.ZERO
        acc = Vec3.ZERO
        inBin = 0.0
        minAcceleration = Double.POSITIVE_INFINITY
        maxAcceleration = Double.NEGATIVE_INFINITY
        minOffset = 0.0
        maxOffset = 0.0
    }
}

internal const val LANDING_BIN_SECONDS = 0.005
private const val FEATURES_PER_FRAME = 8
private val FEATURE_OFFSETS = intArrayOf(-14, -11, -8, -5, -2, 0, 2, 4, 7, 11, 15)
private val LANDING_FEATURE_COUNT = FEATURE_OFFSETS.size * FEATURES_PER_FRAME

internal data class LandingCandidate(val frame: Int, val features: DoubleArray)

internal fun landingCandidates(frames: List<LandingFrame>): List<LandingCandidate> =
    (14 until frames.size - 15).mapNotNull { i ->
        val impact = frames[i].accelerationChange
        if (impact < 0.55 || maxOf(frames[i - 1].acceleration, frames[i].acceleration, frames[i + 1].acceleration) < 2.0) {
            return@mapNotNull null
        }
        if (impact <= frames[i - 2].accelerationChange || impact <= frames[i - 1].accelerationChange ||
            impact < frames[i + 1].accelerationChange || impact < frames[i + 2].accelerationChange) return@mapNotNull null
        val features = DoubleArray(LANDING_FEATURE_COUNT)
        for ((offset, frameOffset) in FEATURE_OFFSETS.withIndex()) {
            val frame = frames[i + frameOffset]
            val start = offset * FEATURES_PER_FRAME
            val extrema = frame.accelerationExtrema
            features[start] = ln1p(frame.acceleration)
            features[start + 1] = ln1p(frame.rotation / 100.0)
            features[start + 2] = ln1p(frame.accelerationChange)
            features[start + 3] = ln1p(frame.rotationChange / 100.0)
            features[start + 4] = ln1p(extrema?.minimumG ?: frame.acceleration)
            features[start + 5] = extrema?.let { it.minimumOffsetSeconds / LANDING_BIN_SECONDS } ?: -1.0
            features[start + 6] = ln1p(extrema?.maximumG ?: frame.acceleration)
            features[start + 7] = extrema?.let { it.maximumOffsetSeconds / LANDING_BIN_SECONDS } ?: -1.0
        }
        LandingCandidate(i, features)
    }

/** Weak labels from repeated angular-rate peaks and the leading edge of the associated impact transient. */
internal fun referenceLandingFrames(frames: List<LandingFrame>, candidates: List<LandingCandidate>): List<Int> {
    val gyro = frames.chunked(4).map { bin -> bin.map(LandingFrame::rotation).average() }
    if (gyro.size < 200 || candidates.isEmpty()) return emptyList()
    val mean = gyro.average()
    val centered = gyro.map { it - mean }
    val scores = DoubleArray(84)
    for (lag in 16..83) {
        var xy = 0.0
        var xx = 0.0
        var yy = 0.0
        for (i in 0 until centered.size - lag) {
            val x = centered[i]
            val y = centered[i + lag]
            xy += x * y
            xx += x * x
            yy += y * y
        }
        val norm = sqrt(xx * yy)
        if (norm > 0.0) scores[lag] = xy / norm
    }
    val peaks = (17..82).filter { scores[it] > scores[it - 1] && scores[it] >= scores[it + 1] }
    val top = peaks.maxOfOrNull { scores[it] } ?: return emptyList()
    val period = (peaks.firstOrNull { scores[it] >= maxOf(0.55, 0.9 * top) } ?: return emptyList()) * 4

    val rotation = DoubleArray(frames.size) { i ->
        val samples = maxOf(0, i - 2)..minOf(frames.lastIndex, i + 2)
        samples.sumOf { frames[it].rotation } / samples.count()
    }
    val minPeak = rotation.sorted().let { maxOf(180.0, it[(it.size * 0.78).toInt()]) }
    val gyroPeaks = (4 until rotation.size - 4).filter { i ->
        rotation[i] >= minPeak && rotation[i] > rotation[i - 1] && rotation[i] >= rotation[i + 1]
    }
    val anchors = suppressNearby(gyroPeaks, (period * 0.67).roundToInt()) { rotation[it] }
    if (anchors.size < 4) return emptyList()
    val typicalIntervals = anchors.zipWithNext { a, b -> (b - a).toDouble() }.count { it in (period * 0.8)..(period * 1.2) }
    if (typicalIntervals < 0.8 * (anchors.size - 1)) return emptyList()
    return anchors.mapNotNull { anchor ->
        val near = candidates.filter { it.frame in anchor - 14..anchor + 6 }
        val strongest = near.maxOfOrNull { frames[it.frame].accelerationChange } ?: return@mapNotNull null
        near.firstOrNull { frames[it.frame].accelerationChange >= maxOf(1.0, 0.50 * strongest) }?.frame
    }.distinct().sorted()
}

private fun suppressNearby(indices: List<Int>, separation: Int, score: (Int) -> Double): List<Int> {
    val selected = mutableListOf<Int>()
    for (i in indices.sortedByDescending(score)) {
        if (selected.none { kotlin.math.abs(it - i) < separation }) selected += i
    }
    return selected.sorted()
}

internal data class LandingExample(val features: DoubleArray, val contact: Boolean)

/** Binary classifier for local impact candidates. Narrow suppression resolves multiple peaks from one impact. */
internal class LandingModel private constructor(internal val classifier: LinearModel) {
    fun encode(): String = listOf(
        "openrunpod-landing-v$ML_MODEL_VERSION",
        classifier.intercept.toString(),
        classifier.mean.joinToString(","),
        classifier.std.joinToString(","),
        classifier.weights.joinToString(","),
    ).joinToString("\n", postfix = "\n")

    fun detect(candidates: List<LandingCandidate>): List<Int> {
        val scores = candidates.associate { it.frame to classifier.predict(it.features, clampFrom = 0) }
        return suppressNearby(scores.keys.filter { scores.getValue(it) >= 0.0 }, 44, scores::getValue)
    }

    companion object {
        fun decode(text: String?): LandingModel? {
            val lines = text?.trim()?.lines() ?: return null
            if (lines.size != 5 || lines[0] != "openrunpod-landing-v$ML_MODEL_VERSION") return null
            val intercept = lines[1].toDoubleOrNull() ?: return null
            val vectors = lines.drop(2).map { line ->
                line.split(',').map { it.toDoubleOrNull() ?: return null }.toDoubleArray()
            }
            return restore(vectors[0], vectors[1], vectors[2], intercept)
        }

        private fun restore(mean: DoubleArray, std: DoubleArray, weights: DoubleArray, intercept: Double): LandingModel? {
            val width = LANDING_FEATURE_COUNT
            if (mean.size != width || std.size != width || weights.size != width || !intercept.isFinite() ||
                !mean.all(Double::isFinite) || !std.all { it.isFinite() && it > 0.0 } || !weights.all(Double::isFinite)) return null
            return LandingModel(LinearModel(mean, std, weights, intercept))
        }

        fun fit(rows: List<LandingExample>, checkCancellation: () -> Unit = {}): LandingModel? {
            val positives = rows.count(LandingExample::contact)
            if (positives < 12 || rows.size - positives < 12) return null
            val features = rows.map(LandingExample::features)
            if (features.any { it.size != LANDING_FEATURE_COUNT || !it.all(Double::isFinite) }) return null
            val scale = FeatureStandardization.fit(features)
            val x = features.map { scale.normalizeClipped(it, 4.0) }
            val weights = DoubleArray(scale.mean.size)
            val gradient = DoubleArray(weights.size)
            var intercept = 0.0
            val positiveWeight = 0.5 / positives
            val negativeWeight = 0.5 / (rows.size - positives)
            repeat(120) {
                checkCancellation()
                gradient.fill(0.0)
                var biasGradient = 0.0
                for (row in x.indices) {
                    val values = x[row]
                    var logit = intercept
                    for (i in weights.indices) logit += values[i] * weights[i]
                    val prediction = 1.0 / (1.0 + exp(-logit))
                    val error = if (rows[row].contact) (prediction - 1.0) * positiveWeight else prediction * negativeWeight
                    for (i in weights.indices) gradient[i] += values[i] * error
                    biasGradient += error
                }
                for (i in weights.indices) weights[i] -= 0.6 * (gradient[i] + 0.01 * weights[i])
                intercept -= 0.6 * biasGradient
            }
            return restore(scale.mean, scale.std, weights, intercept)
        }
    }
}
