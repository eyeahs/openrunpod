package com.openrunpod.pipeline

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtLoggingLevel
import ai.onnxruntime.OrtSession
import android.content.Context
import com.openrunpod.data.SessionStore
import com.openrunpod.ui.MlTrainingMode
import com.openrunpod.ui.MlCoverage
import com.openrunpod.ui.localized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.time.temporal.ChronoUnit
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.random.Random

/** Runs the exported reverse-mode graphs on the phone using the existing ONNX Runtime. */
internal class PhoneMlTrainer(private val context: Context, private val sessions: SessionStore) {
    private val environment = OrtEnvironment.getEnvironment()
    private val assets = context.assets
    private val layout = JSONObject(assets.open("phone-training/layout.json").bufferedReader().use { it.readText() })

    private data class Section(val offset: Int, val count: Int) {
        fun read(bytes: ByteArray): FloatArray = FloatArray(count).also {
            ByteBuffer.wrap(bytes, offset, count * 4).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(it)
        }
        fun write(bytes: ByteArray, values: FloatArray) {
            require(values.size == count)
            ByteBuffer.wrap(bytes, offset, count * 4).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().put(values)
        }
    }

    private data class Network(
        val prefix: String,
        val assetName: String,
        val template: ByteArray,
        val parameters: Section,
        val statistics: Section,
        val weights: FloatArray,
        val stats: FloatArray,
    )

    private fun asset(name: String) = assets.open("phone-training/$name").use { it.readBytes() }

    private fun network(prefix: String, name: String, active: MlModelRepository.ModelFiles, full: Boolean): Network {
        val template = asset("$prefix-inference.onnx")
        val spec = layout.getJSONObject(prefix)
        fun section(key: String) = spec.getJSONObject(key).let { Section(it.getInt("offset"), it.getInt("count")) }
        val parameters = section("parameters")
        val statistics = section("statistics")
        val (weights, stats) = if (full) {
            val fresh = ByteBuffer.wrap(asset("$prefix-fresh.bin")).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val w = FloatArray(parameters.count).also(fresh::get)
            val s = FloatArray(statistics.count).also(fresh::get)
            require(!fresh.hasRemaining())
            w to s
        } else {
            val previous = if (active.manifest.optString("phone_training_layout") == layout.getString("id")) {
                File(active.dir, name).readBytes().also { require(it.size == template.size) { localized("학습 모델 버전이 다릅니다.", "Incompatible training model version.") } }
            } else {
                require(active.manifest.getJSONObject("asset_sha256").getString(name) ==
                    layout.getJSONObject("base_hashes").getString(name)) {
                    localized("현재 모델의 학습 가중치를 불러올 수 없습니다. 완전 재학습을 선택하세요.", "Cannot load the current model weights. Choose full retraining.")
                }
                template
            }
            parameters.read(previous) to statistics.read(previous)
        }
        return Network(prefix, name, template, parameters, statistics, weights, stats)
    }

    private fun plan(data: PhoneTrainingData, active: MlModelRepository.ModelFiles, fingerprint: String): MlTrainingPlan {
        val issue = data.trainingIssue() ?: if (layout.getInt("revision") != 4) {
            localized("P66 학습 그래프 버전이 다릅니다.", "Incompatible P66 training graph version.")
        } else null
        val recentIssue = when {
            active.manifest.optString("training_exclusion_fingerprint") != fingerprint -> localized(
                "학습 제외 설정이 변경되었습니다. 완전 재학습을 선택하세요.",
                "Training exclusions have changed. Choose full retraining.",
            )
            !supportsRecent(active) -> localized(
                "현재 모델의 학습 가중치를 불러올 수 없습니다. 완전 재학습을 선택하세요.",
                "Cannot load the current model weights. Choose full retraining.",
            )
            else -> null
        }
        return MlTrainingPlan(data.rows, data.skippedRecords.size, issue, recentIssue)
    }

    private fun supportsRecent(active: MlModelRepository.ModelFiles): Boolean {
        val compatible = active.manifest.optString("phone_training_layout") == layout.getString("id")
        return listOf("speed" to MambaE23Model.MAMBA_ASSET, "grade" to MambaE23Model.E23_ASSET).all { (prefix, name) ->
            if (compatible) {
                assets.open("phone-training/$prefix-inference.onnx").use { it.available().toLong() } == File(active.dir, name).length()
            } else active.manifest.getJSONObject("asset_sha256").getString(name) ==
                layout.getJSONObject("base_hashes").getString(name)
        }
    }

    suspend fun inspect(repository: MlModelRepository): MlCoverage {
        val active = repository.current()
        val basis = active.basis
        val temporary = basis?.let { File.createTempFile("ml-comparison-", ".bin", context.cacheDir) }
        try {
            return PhoneTrainingData(temporary, basis).use { data ->
                data.collect(sessions)
                val coverage = plan(data, active, WorkoutBlockExclusions.fingerprint(sessions.root)).coverage()
                if (basis != null) {
                    val updated = try {
                        MlModelComparison.compare(repository, active, data, basis)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        android.util.Log.w("PhoneMlTrainer", "Model comparison unavailable", failure)
                        basis.copy(status = com.openrunpod.ui.MlComparisonStatus.Failed, digest = null)
                    }
                    currentCoroutineContext().ensureActive()
                    repository.updateComparison(active, updated)
                }
                coverage
            }
        } finally {
            temporary?.delete()
        }
    }

    suspend fun train(
        mode: MlTrainingMode,
        active: MlModelRepository.ModelFiles,
        stage: File,
        progress: suspend (String, Int) -> Unit,
    ) {
        val full = mode == MlTrainingMode.Full
        val exclusionFingerprint = WorkoutBlockExclusions.fingerprint(sessions.root)
        val coroutine = currentCoroutineContext()
        PhoneTrainingData(File(stage, "windows.bin")).use { data ->
            data.collect(sessions) { progress(it, 0) }
            val rows = plan(data, active, exclusionFingerprint).select(mode)
            val latest = rows.maxOf { it.day }
            val pairs = P24Statistics.pairs(rows)
            val epochs = if (full) maxOf(1, (100 * BATCH + rows.size - 1) / rows.size) else
                maxOf(1, (30 * BATCH + rows.size - 1) / rows.size)
            val batches = List(epochs) { epoch -> rows.shuffled(Random(42 + epoch)).chunked(BATCH) }.flatten()
            progress(localized("속도·경사 학습창 ${rows.size}개 준비 완료", "${rows.size} speed and grade windows ready"), 1)

            // Only one reverse-mode session is resident at a time.
            for ((index, names) in listOf(
                "speed" to MambaE23Model.MAMBA_ASSET,
                "grade" to MambaE23Model.E23_ASSET,
            ).withIndex()) {
                val net = network(names.first, names.second, active, full)
                if (full && net.prefix == "grade") data.gradeStatistics().copyInto(net.stats)
                if (net.prefix == "speed") {
                    val speed = layout.getJSONObject("speed")
                    if (full) {
                        val offsets = speed.getJSONObject("normalization")
                        P24Statistics.write(rows, pairs, net.stats, offsets)
                        calibrateBlend(net, data, rows, offsets)
                    }
                    if (full && pairs.isEmpty()) disableDetector(net, speed)
                    if (!full && pairs.isNotEmpty()) {
                        val bias = detectorBias(speed)
                        if (net.weights[bias] <= -9f) {
                            P24Statistics.normalizeDetector(pairs, net.stats, speed.getJSONObject("normalization"))
                            net.weights[bias] = 0f
                        }
                    }
                }
                val grade = net.prefix == "grade"
                val axis = if (grade) localized("경사", "Grade") else localized("속도", "Speed")
                val model = File(stage, "${net.prefix}-gradient.onnx")
                assets.open("phone-training/${net.prefix}-gradient.onnx").use { input ->
                    model.outputStream().use { input.copyTo(it) }
                }
                try {
                    val optimizer = Adam(net.weights, if (full) .001f else .0003f)
                    val counts = rows.groupingBy { it.speed }.eachCount()
                    val speedWeight = rows.map { 1.0 / sqrt(counts.getValue(it.speed).toDouble()) }.average()
                    val dateWeight = rows.map { .5.pow(ChronoUnit.DAYS.between(it.day, latest) / 4.0) }.average()
                    OrtSession.SessionOptions().use { options ->
                        options.setIntraOpNumThreads(2)
                        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
                        options.setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_ERROR)
                        environment.createSession(model.path, options).use { session ->
                            for ((step, batch) in batches.withIndex()) {
                                coroutine.ensureActive()
                                val gradient = FloatArray(net.weights.size)
                                var loss = 0.0
                                for (row in batch) {
                                    coroutine.ensureActive()
                                    val input = data.read(row)
                                    val weight = if (grade) (.5.pow(ChronoUnit.DAYS.between(row.day, latest) / 4.0) / dateWeight).toFloat()
                                    else (1.0 / sqrt(counts.getValue(row.speed).toDouble()) / speedWeight).toFloat()
                                    loss += accumulate(session, net, input, row, gradient, weight, pairs[row])
                                }
                                optimizer.step(gradient, batch.size)
                                require(loss.isFinite()) { localized("$axis 학습 손실이 유효하지 않습니다.", "Invalid $axis training loss.") }
                                if (step == 0 || (step + 1) % 5 == 0 || step == batches.lastIndex) {
                                    val percent = 2 + index * 47 + (step + 1) * 47 / batches.size
                                    val value = "%.3f".format(java.util.Locale.US, loss / batch.size)
                                    progress(localized(
                                        "$axis 학습 중 · ${step + 1}/${batches.size} · 손실 $value",
                                        "Training $axis · ${step + 1}/${batches.size} · loss $value",
                                    ), percent)
                                }
                            }
                        }
                    }
                } finally {
                    model.delete()
                }
                if (!grade && full && pairs.isEmpty()) disableDetector(net, layout.getJSONObject("speed"))
                require(net.weights.all(Float::isFinite)) { localized("$axis 학습 가중치가 유효하지 않습니다.", "Invalid $axis training weights.") }
                net.parameters.write(net.template, net.weights)
                net.statistics.write(net.template, net.stats)
                File(stage, net.assetName).writeBytes(net.template)
            }

            progress(localized("새 모델의 추론 및 저장 검증 중", "Verifying prediction and storage for the new model"), 97)
            val fixtureRows = listOf(rows.minBy { it.speed }, rows.maxBy { it.speed })
            assets.open(MambaE23Model.TREND_ASSET).use { input ->
                File(stage, MambaE23Model.TREND_ASSET).outputStream().use { input.copyTo(it) }
            }
            writeFixtures(stage, data, fixtureRows)
            val hashes = JSONObject()
            for (name in listOf(MambaE23Model.TREND_ASSET, MambaE23Model.MAMBA_ASSET, MambaE23Model.E23_ASSET,
                MambaE23Model.MAMBA_CHECK_ASSET, MambaE23Model.E23_CHECK_ASSET)) {
                hashes.put(name, sha256(File(stage, name)))
            }
            check(WorkoutBlockExclusions.fingerprint(sessions.root) == exclusionFingerprint) {
                localized("학습 제외 설정이 변경되었습니다. 다시 학습하세요.", "Training exclusions changed. Train again.")
            }
            val manifest = JSONObject()
                .put("schema", 6).put("speed_model", "P66").put("grade_model", "E23-B4")
                .put("phone_training_revision", layout.getInt("revision"))
                .put("phone_training_layout", layout.getString("id"))
                .put("training_device", "android").put("training_mode", mode.key)
                .put("training_exclusion_fingerprint", exclusionFingerprint)
                .put("total_windows", rows.size).put("training_steps", batches.size)
                .put("training_sessions", JSONArray(rows.map { it.source }.distinct()))
                .put("training_source_ids", JSONArray(data.sourceIds(rows) +
                    if (full) emptySet() else active.trainingSourceIds()))
                .put("skipped_records", JSONObject(data.skippedRecords))
                .put("dates", JSONArray(rows.map { it.day.toString() }.distinct().sorted()))
                .put("asset_sha256", hashes)
            File(stage, MlModelRepository.MANIFEST).writeText(manifest.toString(2))
        }
    }

    private fun detectorBias(speed: JSONObject) = speed.getJSONObject("detector_parameters")
        .getJSONObject("detector.3.bias").getInt("offset")

    private fun disableDetector(net: Network, speed: JSONObject) {
        val map = speed.getJSONObject("detector_parameters")
        val weights = map.getJSONObject("detector.3.weight")
        val start = weights.getInt("offset")
        net.weights.fill(0f, start, start + weights.getInt("count"))
        net.weights[detectorBias(speed)] = -10f
    }

    private suspend fun calibrateBlend(
        net: Network,
        data: PhoneTrainingData,
        rows: List<PhoneTrainingData.Row>,
        offsets: JSONObject,
    ) {
        // Collect the actual three path differences before the first optimizer update.
        net.parameters.write(net.template, net.weights)
        net.statistics.write(net.template, net.stats)
        val samples = mutableListOf<FloatArray>()
        val coroutine = currentCoroutineContext()
        OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(1)
            environment.createSession(net.template, options).use { session ->
                for (row in rows) {
                    coroutine.ensureActive()
                    val features = row.p05
                    if (features.support[0] == 0f) continue
                    val tensors = linkedMapOf<String, OnnxTensor>()
                    fun tensor(name: String, values: FloatArray, vararg shape: Long) {
                        tensors[name] = OnnxTensor.createTensor(environment, FloatBuffer.wrap(values), shape)
                    }
                    try {
                        tensor("imu", data.read(row), 1, 8, 12, 416)
                        tensor("cycles", features.cycles, 1, 19, 13)
                        tensor("quality", features.quality, 1, 10)
                        tensor("context", features.context, 1, 24)
                        tensor("support", features.support, 1, 20)
                        session.run(tensors).use { result ->
                            samples.add((result[1].value as Array<*>).single() as FloatArray)
                        }
                    } finally {
                        tensors.values.forEach { it.close() }
                    }
                }
            }
        }
        P05Statistics.normalize("blend.norm", 13, samples.asSequence(), net.stats, offsets)
    }

    private fun accumulate(session: OrtSession, net: Network, input: FloatArray, row: PhoneTrainingData.Row,
        gradient: FloatArray, weight: Float, pair: FloatArray?): Float {
        val tensors = linkedMapOf<String, OnnxTensor>()
        fun tensor(name: String, data: FloatArray, vararg shape: Long) {
            tensors[name] = OnnxTensor.createTensor(environment, FloatBuffer.wrap(data), shape)
        }
        try {
            tensor("parameters", net.weights, net.weights.size.toLong())
            tensor("statistics", net.stats, net.stats.size.toLong())
            tensor("imu", input, 1, 8, 12, 416)
            if (net.prefix == "grade") {
                val physics = GradePhysics.compute(input)
                tensor("physics", physics.features, 1, 52)
                tensor("coverage", floatArrayOf(physics.coverage), 1)
            } else {
                tensor("cycles", row.p05.cycles, 1, 19, 13)
                tensor("quality", row.p05.quality, 1, 10)
                tensor("context", row.p05.context, 1, 24)
                tensor("support", row.p05.support, 1, 20)
                tensor("positive", pair ?: FloatArray(18), 1, 18)
                tensor("paired", floatArrayOf(if (pair == null) 0f else 1f), 1)
            }
            tensor("target", floatArrayOf(if (net.prefix == "grade") row.grade else row.speed), 1)
            session.run(tensors).use { result ->
                val values = (result[0] as OnnxTensor).floatBuffer
                require(values.remaining() == gradient.size)
                for (i in gradient.indices) {
                    val value = values.get()
                    require(value.isFinite()) { localized("역전파 결과가 유효하지 않습니다.", "Invalid backpropagation result.") }
                    gradient[i] += value * weight
                }
                return (result[1] as OnnxTensor).floatBuffer.get()
            }
        } finally {
            tensors.values.forEach { it.close() }
        }
    }

    private suspend fun writeFixtures(stage: File, data: PhoneTrainingData, rows: List<PhoneTrainingData.Row>) {
        val coroutine = currentCoroutineContext()
        val speed = ByteBuffer.allocate(rows.size * (1 + GradePhysics.INPUT_SIZE + P05Features.EXTRA_SIZE) * 4).order(ByteOrder.LITTLE_ENDIAN)
        val grade = ByteBuffer.allocate(rows.size * (2 + GradePhysics.INPUT_SIZE + GradePhysics.FEATURE_SIZE) * 4)
            .order(ByteOrder.LITTLE_ENDIAN)
        val candidate = MambaE23Model.open(
            File(stage, MambaE23Model.MAMBA_ASSET).path, File(stage, MambaE23Model.E23_ASSET).path, optimized = true)
        try {
            for (row in rows) {
                coroutine.ensureActive()
                val input = data.read(row)
                val physics = GradePhysics.compute(input)
                val feature = P05Features.compute(input, physics)
                val predictedSpeed = candidate.predictSpeed(input, feature, baseOnly = true)
                val predictedGrade = candidate.predictGrade(input, physics)
                require(predictedSpeed.isFinite() && predictedSpeed in 0.01f..36f &&
                    predictedGrade.isFinite() && predictedGrade in -30f..30f) { localized("새 모델 추론값이 유효 범위를 벗어났습니다.", "New model prediction is out of range.") }
                speed.putFloat(predictedSpeed)
                input.forEach(speed::putFloat)
                feature.cycles.forEach(speed::putFloat)
                feature.quality.forEach(speed::putFloat)
                feature.context.forEach(speed::putFloat)
                feature.support.forEach(speed::putFloat)
                grade.putFloat(predictedGrade)
                input.forEach(grade::putFloat)
                physics.features.forEach(grade::putFloat)
                grade.putFloat(physics.coverage)
            }
        } finally {
            candidate.close()
        }
        File(stage, MambaE23Model.MAMBA_CHECK_ASSET).writeBytes(speed.array())
        File(stage, MambaE23Model.E23_CHECK_ASSET).writeBytes(grade.array())
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val bytes = ByteArray(32 * 1024)
            while (true) {
                val count = input.read(bytes)
                if (count < 0) break
                digest.update(bytes, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private class Adam(private val weights: FloatArray, private val rate: Float) {
        private val first = FloatArray(weights.size)
        private val second = FloatArray(weights.size)
        private var beta1 = 1f
        private var beta2 = 1f

        fun step(gradient: FloatArray, count: Int) {
            beta1 *= .9f
            beta2 *= .999f
            val norm = sqrt(gradient.sumOf { (it.toDouble() / count).let { v -> v * v } })
            require(norm.isFinite())
            val scale = (if (norm > 1) 1 / norm else 1.0).toFloat() / count
            for (i in weights.indices) {
                val g = gradient[i] * scale
                first[i] = .9f * first[i] + .1f * g
                second[i] = .999f * second[i] + .001f * g * g
                weights[i] -= rate * (first[i] / (1 - beta1)) / (sqrt(second[i] / (1 - beta2)) + 1e-8f)
            }
        }
    }

    private companion object {
        const val BATCH = 4
    }
}
