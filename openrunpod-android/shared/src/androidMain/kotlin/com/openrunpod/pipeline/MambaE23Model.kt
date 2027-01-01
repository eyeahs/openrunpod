package com.openrunpod.pipeline

import com.openrunpod.ui.localized

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtLoggingLevel
import ai.onnxruntime.OrtSession
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs

/**
 * On-device ONNX Runtime wrapper for P121 speed estimation and E23-B4 grade estimation.
 * Both models share the fixed [1, 8, 12, 416] one-second time-weighted IMU input tensor.
 */
internal class MambaE23Model(
    private val environment: OrtEnvironment,
    private val mambaSession: OrtSession,
    private val e23Session: OrtSession,
    private val trendSession: OrtSession,
) {
    internal var correction: P121? = null
    /** Independent rolling 8-second window accumulator (one instance per stream/replay). */
    internal class WindowBuffer(private val strideSeconds: Int = 1) {
        private val ring = ShortArray(SAMPLES * 6)
        private val masks = IntArray(SAMPLES)
        private val native = P121.Buffer()
        private val accumulator = ModelSampleAccumulator()
        private val context = P05Context(strideSeconds)

        fun observation(input: FloatArray, deadlineMs: Long? = null): Observation {
            val grade = GradePhysics.compute(input)
            return Observation(input, grade, context.observe(P05Features.compute(input, grade), deadlineMs), native.snapshot(accumulator.remainderSeconds))
        }
        private var cursor = 0
        private var count = 0
        val collectedSeconds: Int get() = count / BLOCK
        private var sinceOutput = 0

        fun reset() {
            native.reset()
            accumulator.reset()
            context.reset()
            cursor = 0
            count = 0
            sinceOutput = 0
        }

        fun push(axes: ShortArray, offset: Int, dt: Double): FloatArray? {
            native.push(axes, offset, dt)
            if (!accumulator.push(axes, offset, dt)) return null
            accumulator.samples.copyInto(ring, cursor * 6)
            masks[cursor] = accumulator.mask
            cursor = (cursor + 1) % SAMPLES
            count = minOf(count + 1, SAMPLES)
            sinceOutput++
            if (count < SAMPLES || sinceOutput < strideSeconds * BLOCK) return null
            sinceOutput = 0
            val input = FloatArray(INPUT_SIZE)
            for (i in 0 until SAMPLES) {
                val base = (i / BLOCK) * CHANNELS * BLOCK + i % BLOCK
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
    }

    fun newWindow(): WindowBuffer = WindowBuffer()

    internal class Observation(val input: FloatArray, val grade: GradePhysics.Result, val speed: P05Features, val native: P121.Window? = null)

    @Synchronized
    fun predictSpeed(input: FloatArray, features: P05Features, baseOnly: Boolean = false): Float {
        val tensors = linkedMapOf<String, OnnxTensor>()
        try {
            tensors["imu"] = OnnxTensor.createTensor(environment, FloatBuffer.wrap(input), INPUT_SHAPE)
            tensors["cycles"] = OnnxTensor.createTensor(environment, FloatBuffer.wrap(features.cycles), CYCLE_SHAPE)
            tensors["quality"] = OnnxTensor.createTensor(environment, FloatBuffer.wrap(features.quality), QUALITY_SHAPE)
            tensors["context"] = OnnxTensor.createTensor(environment, FloatBuffer.wrap(features.context), CONTEXT_SHAPE)
            tensors["support"] = OnnxTensor.createTensor(environment, FloatBuffer.wrap(features.support), SUPPORT_SHAPE)
            val base = mambaSession.run(tensors).use {
                val speed = (it[0].value as FloatArray).single()
                if (baseOnly) return speed
                floatArrayOf(speed, (it.get("local2").get().value as FloatArray).single())
            }
            OnnxTensor.createTensor(environment, FloatBuffer.wrap(features.trendCycles), CYCLE_SHAPE).use { cycles ->
                OnnxTensor.createTensor(environment, FloatBuffer.wrap(features.times), longArrayOf(1, P05Features.WIDTH.toLong(), 2)).use { times ->
                    OnnxTensor.createTensor(environment, FloatBuffer.wrap(base), longArrayOf(1, 2)).use { pair ->
                        val inputs = mapOf("imu" to tensors.getValue("imu"), "cycles" to cycles, "times" to times, "base" to pair)
                        return trendSession.run(inputs).use { (it[0].value as FloatArray).single() }
                    }
                }
            }
        } finally {
            tensors.values.forEach { it.close() }
        }
    }

    @Synchronized
    fun predictGrade(input: FloatArray, physics: GradePhysics.Result): Float =
        OnnxTensor.createTensor(environment, FloatBuffer.wrap(input), INPUT_SHAPE).use { imu ->
            OnnxTensor.createTensor(environment, FloatBuffer.wrap(physics.features), PHYSICS_SHAPE).use { phys ->
                OnnxTensor.createTensor(
                    environment,
                    FloatBuffer.wrap(floatArrayOf(physics.coverage)),
                    COVERAGE_SHAPE,
                ).use { cov ->
                    e23Session.run(mapOf("imu" to imu, "physics" to phys, "coverage" to cov)).use { result ->
                        (result[0].value as FloatArray).single()
                    }
                }
            }
        }

    fun predict(observation: Observation): TemporalEstimate? {
        val base = predictSpeed(observation.input, observation.speed).toDouble()
        val speedKmh = observation.native?.let { correction?.correct(base, observation.input, observation.speed.times, it) } ?: base
        val settingGradePct = predictGrade(observation.input, observation.grade).toDouble()
        return if (speedKmh.isFinite() && speedKmh > 0 && speedKmh <= 36.0 &&
            settingGradePct.isFinite() && settingGradePct in -30.0..30.0
        ) {
            TemporalEstimate(speedKmh, settingGradePct)
        } else null
    }

    @Synchronized
    fun close() {
        try {
            mambaSession.close()
        } finally {
            try { e23Session.close() } finally { trendSession.close() }
        }
    }

    companion object {
        const val TREND_ASSET = "p66.onnx"
        const val MAMBA_ASSET = "mamba-speed.onnx"
        const val MAMBA_CHECK_ASSET = "mamba-speed-check.bin"
        const val E23_ASSET = "e23-b4-grade.onnx"
        const val E23_CHECK_ASSET = "e23-b4-grade-check.bin"

        private const val BLOCK = GradePhysics.BLOCK
        private const val STEPS = GradePhysics.STEPS
        private const val CHANNELS = GradePhysics.CHANNELS
        private const val SAMPLES = GradePhysics.SAMPLES
        private const val INPUT_SIZE = GradePhysics.INPUT_SIZE
        private const val PHYSICS_SIZE = GradePhysics.FEATURE_SIZE

        private val INPUT_SHAPE = longArrayOf(1, STEPS.toLong(), CHANNELS.toLong(), BLOCK.toLong())
        private val CYCLE_SHAPE = longArrayOf(1, P05Features.WIDTH.toLong(), P05Features.CYCLE_SIZE.toLong())
        private val QUALITY_SHAPE = longArrayOf(1, P05Features.QUALITY_SIZE.toLong())
        private val CONTEXT_SHAPE = longArrayOf(1, P05Features.CONTEXT_SIZE.toLong())
        private val SUPPORT_SHAPE = longArrayOf(1, P05Features.SUPPORT_SIZE.toLong())
        private val PHYSICS_SHAPE = longArrayOf(1, PHYSICS_SIZE.toLong())
        private val COVERAGE_SHAPE = longArrayOf(1)

        fun open(mambaPath: String, e23Path: String, optimized: Boolean = false): MambaE23Model {
            val optimization = if (optimized) OrtSession.SessionOptions.OptLevel.BASIC_OPT else OrtSession.SessionOptions.OptLevel.NO_OPT
            val environment = OrtEnvironment.getEnvironment()
            val mambaSession = OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(1)
                options.setOptimizationLevel(optimization)
                if (optimized) options.setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_ERROR)
                environment.createSession(mambaPath, options)
            }
            val e23Session = try {
                OrtSession.SessionOptions().use { options ->
                    options.setIntraOpNumThreads(1)
                    options.setOptimizationLevel(optimization)
                    if (optimized) options.setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_ERROR)
                    environment.createSession(e23Path, options)
                }
            } catch (failure: Exception) {
                mambaSession.close()
                throw failure
            }
            val trend = try {
                OrtSession.SessionOptions().use { options ->
                    options.setIntraOpNumThreads(1)
                    options.setOptimizationLevel(optimization)
                    environment.createSession(java.io.File(mambaPath).resolveSibling(TREND_ASSET).path, options)
                }
            } catch (failure: Exception) {
                mambaSession.close()
                e23Session.close()
                throw failure
            }
            return MambaE23Model(environment, mambaSession, e23Session, trend)
        }

        fun load(
            mambaPath: String,
            mambaFixture: ByteArray,
            e23Path: String,
            e23Fixture: ByteArray,
            optimized: Boolean = false,
        ): MambaE23Model {
            val model = open(mambaPath, e23Path, optimized)
            try {
                check(model.mambaSession.inputNames == setOf("imu", "cycles", "quality", "context", "support") &&
                    model.mambaSession.outputNames == if (optimized) setOf("speed", "local2", "blend_input", "transition_logit")
                    else setOf("speed", "local2")) { localized("P24 입력 또는 출력 구조 불일치", "Unexpected P24 inputs or outputs") }
                val mambaBytes = ByteBuffer.wrap(mambaFixture).order(ByteOrder.LITTLE_ENDIAN)
                repeat(2) {
                    val expected = mambaBytes.float
                    val input = FloatArray(INPUT_SIZE) { mambaBytes.float }
                    val features = P05Features.compute(input, GradePhysics.compute(input))
                    for (array in listOf(features.cycles, features.quality, features.context, features.support)) {
                        for (value in array) check(abs(value - mambaBytes.float) <= 0.001f) { "P24 feature mismatch" }
                    }
                    val actual = model.predictSpeed(input, features, baseOnly = true)
                    val corrected = model.predictSpeed(input, features)
                    check(abs(corrected - actual) <= .801f) { "P66 correction out of bounds" }
                    check(abs(actual - expected) < 0.002f) { "P24 replay mismatch: $actual vs $expected" }
                }
                check(!mambaBytes.hasRemaining()) { "Unexpected trailing bytes in $MAMBA_CHECK_ASSET" }

                val e23Bytes = ByteBuffer.wrap(e23Fixture).order(ByteOrder.LITTLE_ENDIAN)
                repeat(2) {
                    val expected = e23Bytes.float
                    val input = FloatArray(INPUT_SIZE) { e23Bytes.float }
                    val fixturePhys = FloatArray(PHYSICS_SIZE) { e23Bytes.float }
                    val fixtureCov = e23Bytes.float
                    val computed = GradePhysics.compute(input)
                    check(abs(computed.coverage - fixtureCov) < 1e-6f) {
                        "E23-B4 physics coverage mismatch: ${computed.coverage} vs $fixtureCov"
                    }
                    for (i in 0 until PHYSICS_SIZE) {
                        check(abs(computed.features[i] - fixturePhys[i]) < 1e-3f) {
                            "E23-B4 physics[$i] mismatch: ${computed.features[i]} vs ${fixturePhys[i]}"
                        }
                    }
                    val actual = model.predictGrade(input, computed)
                    check(abs(actual - expected) < 0.002f) { "E23-B4 replay mismatch: $actual vs $expected" }
                }
                check(!e23Bytes.hasRemaining()) { "Unexpected trailing bytes in $E23_CHECK_ASSET" }

                return model
            } catch (failure: Exception) {
                model.close()
                throw failure
            }
        }
    }
}
