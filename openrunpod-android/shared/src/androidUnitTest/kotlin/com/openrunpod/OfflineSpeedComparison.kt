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
        require(train.isNotEmpty() && validation.isNotEmpty()) { "Add recordings to both train and validation." }
        require((train + validation).map { it.fingerprint }.distinct().size == train.size + validation.size) {
            "Duplicate raw.csv files in the comparison set."
        }
        val training = train.flatMap(Run::windows)
        require(training.map { it.speedKmh }.distinct().size >= 2) { "Training requires at least two speeds." }
        val labels = training.map(Example::speedKmh).toDoubleArray()
        val baseline = Ridge.fit(training.map(Example::summary), labels, 0.1)
        val sequence = Ridge.fit(training.map { it.summary + it.temporal }, labels, 0.1)

        fun compare(name: String, windows: List<Example>): Comparison {
            val summaryErrors = windows.map { baseline.predict(it.summary, clampFrom = 0) - it.speedKmh }
            val sequenceErrors = windows.map { sequence.predict(it.summary + it.temporal, clampFrom = 0) - it.speedKmh }
            return Comparison(name, metrics(summaryErrors), metrics(sequenceErrors))
        }
        return listOf(compare("overall", validation.flatMap(Run::windows))) +
            validation.map { compare(it.name, it.windows) }
    }

    fun load(dir: File): Run {
        val windowsFile = File(dir, "training_windows.csv")
        val rawFile = File(dir, "raw.csv")
        require(windowsFile.isFile && rawFile.isFile) { "${dir.name}: A six-axis training recording is required." }
        val ranges = windowsFile.readLines().drop(1).filter { it.isNotBlank() }.map { line ->
            val columns = line.split(',')
            require(columns.size == 3) { "${dir.name}: Invalid training window $line" }
            val first = columns[0].toLong()
            val last = columns[1].toLong()
            val seconds = columns[2].toDouble()
            require(first >= 0 && last >= first && last - first < 3_000 && seconds in 1.99..2.05) { "${dir.name}: Invalid two-second window $line" }
            (first..last) to seconds
        }
        require(ranges.isNotEmpty() && ranges.zipWithNext().all { (a, b) -> a.first.last < b.first.first }) {
            "${dir.name}: Overlapping or empty training windows"
        }
        val labels = LabelLog.read(dir)
        val examples = rawFile.useLines { lines ->
            val rows = lines.drop(1).filter { it.isNotBlank() }.map(::readSample).iterator()
            ranges.map { (range, seconds) ->
                val sampleCount = (range.last - range.first + 1).toInt()
                require(sampleCount >= FRAME_COUNT) { "${dir.name}: Invalid sample count." }
                val samples = Array(sampleCount) { i ->
                    require(rows.hasNext()) { "${dir.name}: Insufficient raw samples in the training window." }
                    val sample = rows.next()
                    require(sample.index == range.first + i) { "${dir.name}: Missing samples in the training window." }
                    sample.axes
                }
                val label = labels.events.lastOrNull { it.index <= range.first }
                require(label != null && labels.events.none { it.index in (range.first + 1)..range.last } &&
                    labels.voids.none { it.first <= range.last && it.last >= range.first }
                ) { "${dir.name}: Each window needs a valid and constant speed label." }
                val dt = seconds / sampleCount
                val speed = checkNotNull(label.labelKmh).also {
                    val settleSamples = (label.settleMs ?: 0L) / (1_000.0 * dt)
                    require(it.isFinite() && it > 0 && range.first - label.index >= settleSamples) {
                        "${dir.name}: A valid constant speed label is required."
                    }
                }
                extract(samples, dt, speed)
            }.also { require(!rows.hasNext()) { "${dir.name}: Raw samples fall outside the training windows." } }
        }
        return Run(dir.name, fingerprint(rawFile), examples)
    }

    internal data class Sample(val index: Long, val axes: DoubleArray)

    internal fun readSample(line: String): Sample {
        val c = line.split(',')
        require(c.size == 7) { "Expected raw rows in idx,gx,gy,gz,ax,ay,az format." }
        return Sample(c[0].toLong(), DoubleArray(6) { c[it + 1].toShort().toDouble() })
    }

    internal fun extract(samples: Array<DoubleArray>, dt: Double, speed: Double): Example {
        val window = RawSpeedWindow()
        var summary: DoubleArray? = null
        for (sample in samples) window.push(sample, dt)?.let { summary = it }
        return Example(speed, checkNotNull(summary) { "Could not compute two-second baseline features." }, temporal(samples))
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

    /** Average two seconds into 80 frames and compute 1D convolution peaks and the fraction of positive responses. */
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
