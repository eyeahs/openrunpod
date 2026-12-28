package com.openrunpod.ml

import com.openrunpod.protocol.PodProtocol
import kotlin.math.acos

private const val CONTEXT_BLOCKS = 4
private const val CHANNELS = 2
private const val BLOCK_VALUES = 10
private const val MOTION_EXTRA_COUNT = CHANNELS * 2 + CONTEXT_BLOCKS * BLOCK_VALUES
internal val MOTION_FEATURE_COUNT = RAW_FEATURE_COUNT + MOTION_EXTRA_COUNT

/** Directional slopes over two seconds, plus four ordered 500 ms summaries. */
internal class MotionBinFeatures {
    private val previous = DoubleArray(CHANNELS)
    private val rises = DoubleArray(CHANNELS)
    private val falls = DoubleArray(CHANNELS)
    private val riseCount = IntArray(CHANNELS)
    private val fallCount = IntArray(CHANNELS)
    private val blocks = Array(CONTEXT_BLOCKS) { DoubleArray(BLOCK_VALUES) }
    private val blockCounts = IntArray(CONTEXT_BLOCKS)
    private var previousDuration = 0.0
    private var gravityX = 0.0
    private var gravityY = 0.0
    private var gravityZ = 0.0
    private var hasGravity = false

    fun add(averaged: DoubleArray, duration: Double, elapsed: Double, gyro: Double, accel: Double) {
        val block = ((elapsed - duration / 2) / 0.5).toInt().coerceIn(0, CONTEXT_BLOCKS - 1)
        val summary = blocks[block]
        blockCounts[block]++
        addSlope(0, gyro * PodProtocol.GYRO_DPS_PER_LSB, 2.0, duration, summary)
        addSlope(1, accel * PodProtocol.ACC_G_PER_LSB, 0.02, duration, summary)
        previousDuration = duration

        // Quiet, near-1 g bins provide a gravity reference. No sensor yaw or mounting direction is assumed.
        if (gyro * PodProtocol.GYRO_DPS_PER_LSB < 20 && accel * PodProtocol.ACC_G_PER_LSB in 0.9..1.1) {
            if (hasGravity) {
                val alignment = (averaged[3] * gravityX + averaged[4] * gravityY + averaged[5] * gravityZ) / accel
                summary[9] += acos(alignment.coerceIn(-1.0, 1.0))
            }
            hasGravity = true
            gravityX = averaged[3] / accel
            gravityY = averaged[4] / accel
            gravityZ = averaged[5] / accel
            summary[8]++
        }
        summary[6] += PodProtocol.ACC_G_PER_LSB *
            (averaged[3] * gravityX + averaged[4] * gravityY + averaged[5] * gravityZ)
        summary[7] += PodProtocol.GYRO_DPS_PER_LSB *
            (averaged[0] * gravityX + averaged[1] * gravityY + averaged[2] * gravityZ)
    }

    private fun addSlope(channel: Int, value: Double, deadBand: Double, duration: Double, summary: DoubleArray) {
        summary[channel] += value
        if (previousDuration > 0) {
            val change = value - previous[channel]
            val slope = change / ((duration + previousDuration) / 2)
            when {
                change > deadBand -> {
                    rises[channel] += slope
                    riseCount[channel]++
                    summary[2 + channel] += slope
                }
                change < -deadBand -> {
                    falls[channel] += slope
                    fallCount[channel]++
                    summary[4 + channel] += slope
                }
            }
        }
        previous[channel] = value
    }

    fun write(features: DoubleArray) {
        for (channel in 0 until CHANNELS) {
            features[RAW_FEATURE_COUNT + channel * 2] = rises[channel] / riseCount[channel].coerceAtLeast(1)
            features[RAW_FEATURE_COUNT + channel * 2 + 1] = falls[channel] / fallCount[channel].coerceAtLeast(1)
        }
        for (block in blocks.indices) {
            val start = RAW_FEATURE_COUNT + CHANNELS * 2 + block * BLOCK_VALUES
            for (feature in 0 until BLOCK_VALUES) {
                features[start + feature] = blocks[block][feature] / blockCounts[block].coerceAtLeast(1)
            }
        }
    }

    fun reset() {
        previousDuration = 0.0
        rises.fill(0.0)
        falls.fill(0.0)
        riseCount.fill(0)
        fallCount.fill(0)
        blocks.forEach { it.fill(0.0) }
        blockCounts.fill(0)
        gravityX = 0.0
        gravityY = 0.0
        gravityZ = 0.0
        hasGravity = false
    }
}
