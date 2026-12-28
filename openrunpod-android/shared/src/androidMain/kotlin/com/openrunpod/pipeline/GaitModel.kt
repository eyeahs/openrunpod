package com.openrunpod.pipeline

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs

internal class GaitModel private constructor(
    private val environment: OrtEnvironment,
    private val session: OrtSession,
    val supported: String,
) {
    fun predict(input: FloatArray): FloatArray =
        OnnxTensor.createTensor(environment, FloatBuffer.wrap(input), INPUT_SHAPE).use { tensor ->
            session.run(mapOf("imu" to tensor)).use { result ->
                val scores = (result[0].value as Array<*>).single() as FloatArray
                check(scores.size == 3 && scores.all { it in 0f..1f } && abs(scores.sum() - 1f) < 0.001f)
                check(scores.indices.all { supported[it] == '1' || scores[it] == 0f })
                scores
            }
        }

    fun close() = session.close()

    companion object {
        private val INPUT_SHAPE = longArrayOf(1, 12, GaitWindow.SAMPLES.toLong())

        fun load(bytes: ByteArray, fixture: ByteArray): GaitModel {
            val environment = OrtEnvironment.getEnvironment()
            val session = OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(1)
                options.setInterOpNumThreads(1)
                environment.createSession(bytes, options)
            }
            try {
                check(session.inputNames == setOf("imu") && session.outputNames == setOf("probabilities"))
                val supported = session.metadata.customMetadata.getValue("supported")
                check(supported.length == 3 && supported.all { it == '0' || it == '1' } && '1' in supported)
                val model = GaitModel(environment, session, supported)
                val buffer = ByteBuffer.wrap(fixture).order(ByteOrder.LITTLE_ENDIAN)
                val input = FloatArray(GaitWindow.SAMPLES * 12) { buffer.float }
                val expected = FloatArray(3) { buffer.float }
                check(!buffer.hasRemaining() && input.all { it.isFinite() })
                val actual = model.predict(input)
                check(actual.indices.all { abs(actual[it] - expected[it]) <= 0.0001f })
                return model
            } catch (error: Throwable) {
                session.close()
                throw error
            }
        }
    }
}
