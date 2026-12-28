package com.openrunpod

import com.openrunpod.data.LabelLog
import com.openrunpod.ml.RawSpeedWindow
import com.openrunpod.ml.Ridge
import java.io.File
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.random.Random

/** Offline only. Fit the regression heads on training runs and score both on identical holdout windows. */
internal object OfflineSpeedComparison {
    data class Example(val speedKmh: Double, val summary: DoubleArray, val temporal: DoubleArray)
    data class Run(val name: String, val fingerprint: String, val windows: List<Example>)
    data class Metrics(val windows: Int, val bias: Double, val mae: Double, val p95: Double)
    data class Comparison(val run: String, val summary: Metrics, val temporal: Metrics)

    fun evaluate(train: List<Run>, validation: List<Run>): List<Comparison> {
        require(train.isNotEmpty() && validation.isNotEmpty()) { "train과 validation에 각각 기록을 넣으세요." }
        require((train + validation).map { it.fingerprint }.distinct().size == train.size + validation.size) {
            "동일한 raw.csv가 비교 기록에 중복되어 있습니다."
        }
        val training = train.flatMap(Run::windows)
        require(training.map { it.speedKmh }.distinct().size >= 2) { "학습 속도가 두 가지 이상 필요합니다." }
        val labels = training.map(Example::speedKmh).toDoubleArray()
        val baseline = Ridge.fit(training.map(Example::summary), labels, 0.1)
        val sequence = Ridge.fit(training.map { it.summary + it.temporal }, labels, 0.1)

        fun compare(name: String, windows: List<Example>): Comparison {
            val summaryErrors = windows.map { baseline.predict(it.summary, clampFrom = 0) - it.speedKmh }
            val sequenceErrors = windows.map { sequence.predict(it.summary + it.temporal, clampFrom = 0) - it.speedKmh }
            return Comparison(name, metrics(summaryErrors), metrics(sequenceErrors))
        }
        return listOf(compare("전체", validation.flatMap(Run::windows))) +
            validation.map { compare(it.name, it.windows) }
    }

    fun load(dir: File): Run {
        val windowsFile = File(dir, "training_windows.csv")
        val rawFile = File(dir, "raw.csv")
        require(windowsFile.isFile && rawFile.isFile) { "${dir.name}: 6축 학습 기록이 필요합니다." }
        val ranges = windowsFile.readLines().drop(1).filter { it.isNotBlank() }.map { line ->
            val columns = line.split(',')
            require(columns.size == 3) { "${dir.name}: 잘못된 학습 구간 $line" }
            val first = columns[0].toLong()
            val last = columns[1].toLong()
            val seconds = columns[2].toDouble()
            require(first >= 0 && last >= first && last - first < 3_000 && seconds in 1.99..2.05) { "${dir.name}: 유효하지 않은 2초 구간 $line" }
            (first..last) to seconds
        }
        require(ranges.isNotEmpty() && ranges.zipWithNext().all { (a, b) -> a.first.last < b.first.first }) {
            "${dir.name}: 겹치거나 비어 있는 학습 구간"
        }
        val labels = LabelLog.read(dir)
        val examples = rawFile.useLines { lines ->
            val rows = lines.drop(1).filter { it.isNotBlank() }.map(::readSample).iterator()
            ranges.map { (range, seconds) ->
                val sampleCount = (range.last - range.first + 1).toInt()
                require(sampleCount >= FRAME_COUNT) { "${dir.name}: 샘플 수가 유효하지 않습니다." }
                val samples = Array(sampleCount) { i ->
                    require(rows.hasNext()) { "${dir.name}: 학습 구간의 원시 샘플이 부족합니다." }
                    val sample = rows.next()
                    require(sample.index == range.first + i) { "${dir.name}: 학습 구간에 샘플 단절이 있습니다." }
                    sample.axes
                }
                val label = labels.events.lastOrNull { it.index <= range.first }
                require(label != null && labels.events.none { it.index in (range.first + 1)..range.last } &&
                    labels.voids.none { it.first <= range.last && it.last >= range.first }
                ) { "${dir.name}: 속도 라벨이 일정하고 유효한 구간이 필요합니다." }
                val dt = seconds / sampleCount
                val speed = checkNotNull(label.labelKmh).also {
                    val settleSamples = (label.settleMs ?: 0L) / (1_000.0 * dt)
                    require(it.isFinite() && it > 0 && range.first - label.index >= settleSamples) {
                        "${dir.name}: 유효한 정속 속도 라벨이 필요합니다."
                    }
                }
                extract(samples, dt, speed)
            }.also { require(!rows.hasNext()) { "${dir.name}: 학습 구간에 속하지 않는 원시 샘플이 있습니다." } }
        }
        return Run(dir.name, fingerprint(rawFile), examples)
    }

    internal data class Sample(val index: Long, val axes: DoubleArray)

    internal fun readSample(line: String): Sample {
        val c = line.split(',')
        require(c.size == 7) { "원시 행은 idx,gx,gy,gz,ax,ay,az 형식이어야 합니다." }
        return Sample(c[0].toLong(), DoubleArray(6) { c[it + 1].toShort().toDouble() })
    }

    internal fun extract(samples: Array<DoubleArray>, dt: Double, speed: Double): Example {
        val window = RawSpeedWindow()
        var summary: DoubleArray? = null
        for (sample in samples) window.push(sample, dt)?.let { summary = it }
        return Example(speed, checkNotNull(summary) { "2초 기준 특징을 계산하지 못했습니다." }, temporal(samples))
    }

    private data class Kernel(val channels: IntArray, val weights: DoubleArray, val dilation: Int)
    private const val FRAME_COUNT = 80
    private val kernels = Random(42).let { random ->
        List(24) { i ->
            val weights = DoubleArray(5) { random.nextDouble(-1.0, 1.0) }
            val mean = weights.average()
            Kernel(IntArray(5) { (i + it) % 6 }, DoubleArray(5) { weights[it] - mean }, 1 shl (i % 3))
        }
    }

    /** 2초 시계열을 80프레임으로 평균한 뒤 1D 컨볼루션의 피크와 양의 응답 비율을 계산한다. */
    internal fun temporal(samples: Array<DoubleArray>): DoubleArray {
        val frames = Array(FRAME_COUNT) { frame ->
            val from = frame * samples.size / FRAME_COUNT
            val until = (frame + 1) * samples.size / FRAME_COUNT
            DoubleArray(6) { axis ->
                (from until until).sumOf { samples[it][axis] } / (until - from)
            }
        }
        // Remove constant offsets per channel. Scale keeps gyro and acceleration on comparable magnitudes.
        for (axis in 0..5) {
            val mean = frames.sumOf { it[axis] } / FRAME_COUNT
            val scale = if (axis < 3) 1_000.0 else 2_049.0
            frames.forEach { it[axis] = (it[axis] - mean) / scale }
        }
        val result = DoubleArray(kernels.size * 2)
        for ((i, kernel) in kernels.withIndex()) {
            val count = FRAME_COUNT - (kernel.weights.size - 1) * kernel.dilation
            var peak = Double.NEGATIVE_INFINITY
            var positive = 0
            for (start in 0 until count) {
                val response = kernel.weights.indices.sumOf { k ->
                    frames[start + k * kernel.dilation][kernel.channels[k]] * kernel.weights[k]
                }
                peak = maxOf(peak, response)
                if (response > 0.0) positive++
            }
            result[i * 2] = peak
            result[i * 2 + 1] = positive.toDouble() / count
        }
        return result
    }

    private fun metrics(errors: List<Double>): Metrics {
        val absolute = errors.map(::abs).sorted()
        val rank = (kotlin.math.ceil(absolute.size * 0.95).toInt() - 1).coerceAtLeast(0)
        return Metrics(errors.size, errors.average(), absolute.average(), absolute[rank])
    }

    private fun fingerprint(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val buffer = ByteArray(16_384)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
