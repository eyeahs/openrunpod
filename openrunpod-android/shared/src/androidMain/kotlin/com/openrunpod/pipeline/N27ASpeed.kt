package com.openrunpod.pipeline

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 800Hz source samples are time-integrated into the deployed model’s fixed one-second tensor. */
internal class N27ASpeed(private val environment: OrtEnvironment, private val model: OrtSession) {
    private val ring = ShortArray(SAMPLES * 6)
    private val masks = IntArray(SAMPLES)
    private val accumulator = ModelSampleAccumulator()
    private var cursor = 0
    private var count = 0
    private var sinceOutput = 0

    fun reset() {
        accumulator.reset()
        cursor = 0
        count = 0
        sinceOutput = 0
    }

    fun push(axes: ShortArray, offset: Int, dt: Double): FloatArray? {
        if (!accumulator.push(axes, offset, dt)) return null
        return pushResampled()
    }

    private fun pushResampled(): FloatArray? {
        accumulator.samples.copyInto(ring, cursor * 6)
        masks[cursor] = accumulator.mask
        cursor = (cursor + 1) % SAMPLES
        count = minOf(count + 1, SAMPLES)
        sinceOutput++
        if (count < SAMPLES || sinceOutput < BLOCK) return null
        sinceOutput = 0
        val input = FloatArray(8 * 12 * BLOCK)
        for (i in 0 until SAMPLES) {
            val base = (i / BLOCK) * 12 * BLOCK + i % BLOCK
            val slot = (cursor + i) % SAMPLES
            val raw = slot * 6
            for (axis in 0 until 6) {
                val value = ring[raw + axis].toInt()
                input[base + axis * BLOCK] = value / 32768f
                input[base + (axis + 6) * BLOCK] = if (masks[slot] and (1 shl axis) != 0) 1f else 0f
            }
        }
        return input
    }

    fun predict(input: FloatArray): Float =
        OnnxTensor.createTensor(environment, FloatBuffer.wrap(input), longArrayOf(1, 8, 12, BLOCK.toLong())).use { tensor ->
            model.run(mapOf("imu" to tensor)).use { result ->
                (result[0].value as FloatArray).single()
            }
        }

    companion object {
        private const val BLOCK = 416 // Fixed ONNX tensor width, independent of the source ODR.
        private const val SAMPLES = BLOCK * 8

        fun load(path: String, fixture: ByteArray): N27ASpeed {
            val environment = OrtEnvironment.getEnvironment()
            val session = OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(1)
                options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT)
                environment.createSession(path, options)
            }
            val result = N27ASpeed(environment, session)
            val bytes = ByteBuffer.wrap(fixture).order(ByteOrder.LITTLE_ENDIAN)
            repeat(2) {
                val expected = bytes.float
                val input = FloatArray(8 * 12 * BLOCK) { bytes.float }
                check(kotlin.math.abs(result.predict(input) - expected) < .002f) { "N27A replay mismatch" }
            }
            check(!bytes.hasRemaining())
            return result
        }
    }
}
