package com.openrunpod.pipeline

import com.openrunpod.algo.AccelCalibrator
import com.openrunpod.algo.ImuSample
import com.openrunpod.algo.Quat
import com.openrunpod.algo.Vec3
import kotlin.math.abs
import kotlin.math.exp

/** Motion estimation for recordings whose resting gyro samples regularly cross the sample-level threshold. */
internal class BlockMotionTracker(initialPosition: Vec3) {
    internal data class Update(val position: Vec3, val reconciled: Boolean = false)

    private data class Block(
        val index: Long,
        val seconds: Double,
        val acc: Vec3,
        val gyro: Vec3,
        val accelVariance: Double,
        val gyroVariance: Double,
    )

    private val recent = ArrayDeque<Block>()
    private var count = 0
    private var firstIndex = 0L
    private var seconds = 0.0
    private var acceleration = Vec3.ZERO
    private var rotation = Vec3.ZERO
    private var accSquares = 0.0
    private var gyroSquares = 0.0
    private var bias: Vec3? = null
    private var enabled = false
    private var settled = initialPosition
    private var estimate = initialPosition
    private var attitude = Quat.IDENTITY
    private var start: Long? = null
    private var sawRotation = false
    private var restingAcceleration: Vec3? = null
    private var latestMovement = Long.MIN_VALUE
    private var lastEnd = Long.MIN_VALUE
    private var fallbackAttitude: Quat? = null
    private var fallbackGravity = Vec3.ZERO
    private var filteredVelocity = Vec3.ZERO
    private var filteredBaseline = Vec3.ZERO
    private var previewVelocity = Vec3.ZERO

    fun push(sample: ImuSample, dt: Double, currentPosition: Vec3, currentAttitude: Quat): Update? {
        if (count == 0) firstIndex = sample.index
        count++
        seconds += dt
        acceleration += sample.acc
        rotation += sample.gyro
        accSquares += sample.acc.dot(sample.acc)
        gyroSquares += sample.gyro.dot(sample.gyro)
        if (seconds < BLOCK_SECONDS) return if (enabled) Update(estimate) else null

        val meanAcc = acceleration * (1.0 / count)
        val meanGyro = rotation * (1.0 / count)
        val block = Block(
            firstIndex,
            seconds,
            meanAcc,
            meanGyro,
            accSquares / count - meanAcc.dot(meanAcc),
            gyroSquares / count - meanGyro.dot(meanGyro),
        )
        count = 0
        seconds = 0.0
        acceleration = Vec3.ZERO
        rotation = Vec3.ZERO
        accSquares = 0.0
        gyroSquares = 0.0
        recent.addLast(block)
        while (recent.size > HISTORY_BLOCKS) recent.removeFirst()

        if (!enabled) {
            if (recent.size >= CALIBRATION_BLOCKS) {
                val reference = recent.toList().takeLast(CALIBRATION_BLOCKS)
                val candidateBias = bias ?: reference.map(Block::gyro).averageVector()
                val candidateGravity = reference.map(Block::acc).averageVector()
                if (candidateBias.norm() < 0.25 && abs(candidateGravity.norm() - AccelCalibrator.G) < 1.0 &&
                    reference.all {
                        (it.gyro - candidateBias).norm() < REST_GYRO &&
                            (it.acc - candidateGravity).norm() < REST_TRANSLATION_ACCEL &&
                            it.accelVariance < REST_ACCEL_VARIANCE
                    }
                ) {
                    enabled = reference.count {
                        it.gyroVariance >= STARTUP_NOISE_VARIANCE ||
                            bias == null && it.accelVariance >= STARTUP_ACCEL_VARIANCE
                    } >= CALIBRATION_BLOCKS / 2
                    bias = candidateBias
                    settled = currentPosition
                    estimate = currentPosition
                    restingAcceleration = candidateGravity
                    attitude = currentAttitude
                }
            }
            return if (enabled) Update(estimate) else null
        }
        val initialBias = checkNotNull(bias)

        val rotating = (block.gyro - initialBias).norm() >= REST_GYRO
        sawRotation = sawRotation || rotating
        val reference = restingAcceleration
        val accelChange = reference?.let { (block.acc - it).norm() } ?: 0.0
        val gravityChange = reference?.let { abs(block.acc.norm() - it.norm()) } ?: 0.0
        val quiet = !rotating && block.accelVariance < REST_ACCEL_VARIANCE &&
            (sawRotation || accelChange < REST_TRANSLATION_ACCEL) && gravityChange < REST_VERTICAL_ACCEL
        if (!quiet) {
            if (start == null) start = block.index
            latestMovement = block.index
        }
        val first = start ?: return Update(settled)
        val firstMotion = recent.indexOfFirst { it.index == first }
        val lastMotion = recent.indexOfLast { it.index == latestMovement }
        if (lastMotion < 0) return Update(settled)
        val quietBlocks = recent.lastIndex - lastMotion
        val finished = quietBlocks >= REST_CONFIRM_BLOCKS
        val verticalCoasting = !sawRotation && abs(previewVelocity.z) > MIN_VERTICAL_COAST_SPEED
        if (!finished && (lastMotion - firstMotion < MIN_MOVEMENT_BLOCKS || quietBlocks > 0 && !verticalCoasting)) {
            return Update(estimate)
        }
        val from = firstMotion - PRE_ROLL_BLOCKS
        val until = if (!finished && verticalCoasting) recent.size else
            (lastMotion + 1 + POST_ROLL_BLOCKS).coerceAtMost(recent.size)
        if (from < 1 || until - from > MAX_MOVEMENT_BLOCKS || recent[from].index <= lastEnd) {
            if (finished) {
                settled = estimate
                fallbackAttitude?.let { attitude = it }
                resetSegment(block.acc)
            } else {
                integrateFallback(block, initialBias)
            }
            return Update(estimate)
        }
        val blocks = recent.toList()
        val pre = blocks.subList((from - REFERENCE_BLOCKS).coerceAtLeast(0), from).filter { it.index >= lastEnd }
        if (pre.isEmpty()) return Update(estimate)
        val localGravity = pre.map(Block::acc).averageVector()
        var localAttitude = (Quat.fromTo(attitude.rotate(localGravity), Vec3.EZ) * attitude).normalized()
        val gravity = Vec3.EZ * localGravity.norm()
        val motion = blocks.subList(from, until)
        var position = Vec3.ZERO
        var velocity = Vec3.ZERO
        var duration = 0.0
        for (entry in motion) {
            val angularVelocity = entry.gyro - initialBias
            val midpoint = localAttitude.integrate(angularVelocity, entry.seconds * 0.5)
            val linearAcc = midpoint.rotate(entry.acc) - gravity
            position += (velocity + linearAcc * (0.5 * entry.seconds)) * entry.seconds
            velocity += linearAcc * entry.seconds
            localAttitude = localAttitude.integrate(angularVelocity, entry.seconds)
            duration += entry.seconds
        }
        if (!finished) {
            previewVelocity = velocity
            if (fallbackAttitude != null) {
                integrateFallback(block, initialBias)
            } else if (duration > 1.25 && velocity.norm() * duration > 0.45) {
                // Continue a long-running velocity estimate with filtered displacement while preserving the current coordinates.
                fallbackAttitude = localAttitude
                fallbackGravity = gravity
            } else {
                estimate = settled + position
            }
            return Update(estimate)
        }

        resetSegment(block.acc)
        if (lastMotion - firstMotion < MIN_MOVEMENT_BLOCKS) {
            estimate = settled
            return Update(estimate)
        }
        val post = blocks.subList(until, (until + REFERENCE_AFTER_BLOCKS).coerceAtMost(blocks.size))
        if (post.isEmpty()) return Update(settled)
        val gravityError = localAttitude.rotate(post.map(Block::acc).averageVector()) - gravity
        settled += position - velocity * (duration * 0.5) + gravityError * (duration * duration / 12.0)
        estimate = settled
        attitude = localAttitude
        lastEnd = blocks[until].index
        return Update(settled, reconciled = true)
    }

    private fun resetSegment(acceleration: Vec3) {
        start = null
        sawRotation = false
        restingAcceleration = acceleration
        fallbackAttitude = null
        filteredVelocity = Vec3.ZERO
        filteredBaseline = Vec3.ZERO
        previewVelocity = Vec3.ZERO
    }

    private fun integrateFallback(block: Block, bias: Vec3) {
        val prior = fallbackAttitude ?: return
        val angularVelocity = block.gyro - bias
        val midpoint = prior.integrate(angularVelocity, block.seconds * 0.5)
        val acceleration = midpoint.rotate(block.acc) - fallbackGravity
        fallbackAttitude = prior.integrate(angularVelocity, block.seconds)
        val decay = exp(-block.seconds / FILTER_SECONDS)
        val next = filteredVelocity * decay + acceleration * (FILTER_SECONDS * (1.0 - decay))
        val meanVelocity = (filteredVelocity + next) * 0.5
        estimate += (meanVelocity - filteredBaseline) * block.seconds
        filteredVelocity = next
        filteredBaseline = filteredBaseline * decay + meanVelocity * (1.0 - decay)
    }

    private fun List<Vec3>.averageVector() = reduce(Vec3::plus) * (1.0 / size)

    private companion object {
        const val BLOCK_SECONDS = 0.046
        const val CALIBRATION_BLOCKS = 10
        const val STARTUP_NOISE_VARIANCE = 0.025 * 0.025
        const val STARTUP_ACCEL_VARIANCE = 0.03 * 0.03
        const val REST_GYRO = 0.12
        const val REST_ACCEL_VARIANCE = 0.24 * 0.24
        const val REST_TRANSLATION_ACCEL = 0.24
        const val REST_VERTICAL_ACCEL = 0.12
        const val MIN_VERTICAL_COAST_SPEED = 0.05
        const val REST_CONFIRM_BLOCKS = 8
        const val PRE_ROLL_BLOCKS = 2
        const val POST_ROLL_BLOCKS = 2
        const val MIN_MOVEMENT_BLOCKS = 3
        const val REFERENCE_BLOCKS = 8
        const val REFERENCE_AFTER_BLOCKS = 5
        const val MAX_MOVEMENT_BLOCKS = 125
        const val FILTER_SECONDS = 0.50
        const val HISTORY_BLOCKS = MAX_MOVEMENT_BLOCKS + REFERENCE_BLOCKS + REST_CONFIRM_BLOCKS
    }
}
