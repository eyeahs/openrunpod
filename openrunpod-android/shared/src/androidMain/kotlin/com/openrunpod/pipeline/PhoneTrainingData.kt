package com.openrunpod.pipeline

import com.openrunpod.data.isStairActivity
import com.openrunpod.algo.AccelCalibration
import com.openrunpod.algo.StrideEstimator
import com.openrunpod.data.IMU_SPEED_TRAINING_SOURCE
import com.openrunpod.data.RunningSample
import com.openrunpod.data.SessionReplay
import com.openrunpod.data.SessionStore
import com.openrunpod.data.read
import com.openrunpod.ui.localized
import com.openrunpod.protocol.ImuConverter
import com.openrunpod.protocol.PodProtocol
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.sqrt

/** Disk-backed windows keep heap usage independent of the number of recordings. */
internal class PhoneTrainingData(
    private val file: File? = null,
    private val comparison: ComparisonBasis? = null,
) : AutoCloseable {
    data class Row(
        val offset: Long, val speed: Float, val grade: Float, val day: LocalDate, val source: String,
        val blockStartMs: Long? = null,
        val p05: P05Features,
        val gradeCovered: Boolean = false,
    )
    private val store = file?.let { RandomAccessFile(it, "rw") }
    private val bytes = ByteBuffer.allocate(GradePhysics.INPUT_SIZE * 4).order(ByteOrder.LITTLE_ENDIAN)
    private val entries = mutableListOf<Row>()
    val rows: List<Row> get() = entries
    private val skipped = linkedMapOf<String, String>()
    val skippedRecords: Map<String, String> get() = skipped

    private val provenance = mutableMapOf<String, Set<String>>()
    fun sourceIds(rows: List<Row>) = rows.flatMapTo(mutableSetOf()) { provenance.getValue(it.source) }

    private val eligibleSources = mutableSetOf<String>()
    val comparisonRows get() = rows.filter { it.source in eligibleSources }
    private val history = P05Context(strideSeconds = 8)

    private fun add(input: FloatArray, speed: Double, grade: Double, day: LocalDate, source: String,
                    endMs: Double, blockStartMs: Long? = null) {
        val physics = GradePhysics.compute(input)
        val features = history.observe(P05Features.compute(input, physics), endMs.toLong())
        require(speed.isFinite() && speed > 0 && grade.isFinite() && grade in -30.0..30.0)
        val keepRaw = store != null && (comparison == null || source in eligibleSources)
        val offset = if (keepRaw) checkNotNull(store).length() else -1L
        if (keepRaw && store != null) {
            bytes.clear()
            bytes.asFloatBuffer().put(input)
            store.seek(offset)
            store.write(bytes.array())
        }
        entries += Row(offset, speed.toFloat(), grade.toFloat(), day, source, blockStartMs, features, physics.coverage > 0)
    }

    fun read(row: Row): FloatArray {
        val input = checkNotNull(store)
        input.seek(row.offset)
        input.readFully(bytes.array())
        bytes.clear()
        return FloatArray(GradePhysics.INPUT_SIZE).also { bytes.asFloatBuffer().get(it) }
    }

    /** A scan without a backing file collects the same eligible rows without writing the IMU tensors. */
    suspend fun collect(sessions: SessionStore, progress: suspend (String) -> Unit = {}) {
        val context = currentCoroutineContext()
        val dirs = sessions.root.listFiles().orEmpty().filter { it.isDirectory && !it.name.startsWith(".") && !it.isStairActivity() }
            .sortedBy { it.name }
        val intervals = dirs.filter {
            SessionReplay.meta(it, "capture_purpose") != TreadmillCapture.Validation.name &&
            SessionReplay.meta(it, "local_interval") == "true" &&
                File(it, WORKOUT_TARGETS).isFile && File(it, "packet_timing.csv").isFile &&
                (SessionReplay.meta(it, "recording_duration_ms")?.toLongOrNull() ?: 0) > 0
        }
        val successfulIntervals = mutableSetOf<String>()
        val ordered = intervals + dirs.filterNot { it in intervals }
        for ((index, dir) in ordered.withIndex()) {
            context.ensureActive()
            val training = SessionReplay.meta(dir, "source") == IMU_SPEED_TRAINING_SOURCE
            val interval = dir in intervals
            if ((!training && !interval) || !File(dir, "raw.csv").isFile) continue
            if (training && !File(dir, "training_windows.csv").isFile) continue
            val day = captureDay(dir) ?: continue
            // Extracted interval archives and the original stream contain the same samples.
            if (training && SessionReplay.meta(dir, "source_workout_id")?.let { it in successfulIntervals } == true) continue
            val purpose = ImuTrainingRecording.purpose(dir)
            if (training && (purpose != TreadmillCapture.Training ||
                    (SessionReplay.meta(dir, "recording_duration_ms")?.toLongOrNull() ?: 0) <= 0)) continue
            val original = SessionReplay.meta(dir, "source_workout_id")
            val ids = setOfNotNull(dir.name, original, SessionReplay.meta(dir, "treadmill_program_id"))
            provenance[dir.name] = ids
            if (comparison != null && original == null &&
                comparison.accepts(ids, SessionReplay.meta(dir, "recording_started_at_ms")?.toLongOrNull())) {
                eligibleSources += dir.name
            }
            progress(localized("학습 기록 준비 중 · ${index + 1}/${dirs.size}", "Preparing records · ${index + 1}/${dirs.size}"))
            history.reset()
            val startCount = entries.size
            val startBytes = store?.length() ?: 0L
            try {
                if (training) collectTraining(dir, day, context::ensureActive)
                else {
                    collectInterval(dir, day, context::ensureActive)
                    if (entries.size > startCount) successfulIntervals += dir.name
                }
            } catch (failure: IllegalArgumentException) {
                // A malformed or unsupported recording must not contribute a partial prefix.
                entries.subList(startCount, entries.size).clear()
                store?.setLength(startBytes)
                skipped[dir.name] = failure.message ?: localized("원시 기록 형식 오류", "Invalid raw recording")
            }
        }
        if (skipped.isNotEmpty()) progress(localized(
            "학습 기록 준비 완료 · 형식 오류 ${skipped.size}개 제외",
            "Records ready · ${skipped.size} invalid records excluded",
        ))
    }

    fun trainingIssue(): String? {
        val speeds = rows.map { it.speed }.distinct().size
        val grades = rows.map { it.grade }.distinct().size
        if (rows.size >= 12 && speeds >= 2 && grades >= 2) return null
        return localized(
            "연속 8초 학습창 12개 및 속도·경사 각각 2개 이상의 조건이 필요합니다. 현재 학습창 ${rows.size}개, 속도 ${speeds}개, 경사 ${grades}개.",
            "Training requires 12 continuous 8-second windows and at least 2 speeds and 2 grades. Found ${rows.size} windows, ${speeds} speeds and ${grades} grades.",
        )
    }

    private fun captureDay(dir: File): LocalDate? {
        val original = SessionReplay.meta(dir, "source_workout_id")
        val dateSource = original ?: dir.name
        return runCatching {
            LocalDate.parse(dateSource.take(8), DateTimeFormatter.BASIC_ISO_DATE)
        }.getOrNull() ?: (dateSource.substringAfter('_').substringBefore('-').toLongOrNull()
            ?: SessionReplay.meta(dir, "recording_started_at_ms")?.toLongOrNull())?.let {
            Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate()
        }
    }

    private fun collectTraining(dir: File, day: LocalDate, check: () -> Unit) {
        val recording = ImuTrainingRecording(dir, acceptHistoricalWindowCounts = true, respectTrainingExclusions = true)
        val speed = ImuTrainingRecording.speedCase(dir.name)?.speed ?: return
        if (recording.labels.events.map { it.labelKmh }.distinct().singleOrNull() == null) return
        val grade = recording.treadmillIncline?.settingPct ?: return
        if (recording.labels.voids.isNotEmpty() || speed <= 0) return
        val gait = SessionReplay.meta(dir, "gait")
        if (gait == TreadmillGait.Walking.title && speed !in 3.0..5.9) return
        if (gait != TreadmillGait.Walking.title && gait != TreadmillGait.Running.title && speed <= 6.5) return
        val window = MambaE23Model.WindowBuffer(strideSeconds = 8)
        val strides = StrideGate(dir)
        var elapsed = 0.0
        fun consume(index: Long, axes: ShortArray, dt: Double, gap: Boolean) {
            if (gap) {
                window.reset()
                history.reset()
                strides.reset()
            }
            elapsed += dt
            if (gait != TreadmillGait.Walking.title) strides.push(index, axes, dt, elapsed)
            window.push(axes, 0, dt)?.let {
                if (gait == TreadmillGait.Walking.title || strides.valid(elapsed)) add(it, speed, grade, day, dir.name, elapsed * 1000)
            }
        }
        val timing = File(dir, "raw_all.csv")
        if (timing.isFile) {
            timing.bufferedReader().use { reader ->
                require(reader.readLine() == "idx,gx,gy,gz,ax,ay,az,dt_sec,foot")
                var raw = reader.readLine()?.split(',')
                recording.forEachSample { index, axes, _, gap ->
                    check()
                    while (raw != null && raw!![0].toLong() < index) raw = reader.readLine()?.split(',')
                    val row = requireNotNull(raw)
                    require(row.size >= 8 && row[0].toLong() == index && axes.indices.all { row[it + 1].toShort() == axes[it] })
                    val dt = row[7].toDouble()
                    require(PodProtocol.supportsSourceInterval(dt))
                    consume(index, axes, dt, gap)
                    raw = reader.readLine()?.split(',')
                }
            }
        } else {
            // Older captures retain their accepted window duration and sample count.
            recording.forEachSample { index, axes, dt, gap ->
                check()
                consume(index, axes, dt, gap)
            }
        }
    }

    private fun collectInterval(dir: File, day: LocalDate, check: () -> Unit) {
        val duration = requireNotNull(SessionReplay.meta(dir, "recording_duration_ms")?.toDoubleOrNull())
        val reference = WorkoutSpeedReference(dir)
        val predictions = RunningSample.read(dir).sortedBy { it.elapsedMs }
        if (predictions.isEmpty()) return
        val grades = File(dir, "workout_incline.csv").takeIf { it.isFile }?.useLines { lines ->
            lines.drop(1).map { it.substringBefore(',').toDouble() to it.substringAfter(',').toDouble() }.toList()
        }.orEmpty().ifEmpty {
            val grade = SessionReplay.meta(dir, "treadmill_grade_pct")?.toDoubleOrNull() ?: return
            listOf(0.0 to grade)
        }
        require(grades.all { it.first.isFinite() && it.second in -30.0..30.0 } &&
            grades.zipWithNext().all { (a, b) -> a.first <= b.first })
        val window = MambaE23Model.WindowBuffer()
        val strides = StrideGate(dir)
        val clock = IntervalWindowClock()
        var lastAcceptedEnd = Double.NEGATIVE_INFINITY
        var gradeIndex = 0
        ActivityReplayReader.readSamples(dir, check) { index, axes, dt, seconds, gap ->
            if (gap) {
                window.reset()
                history.reset()
                strides.reset()
                clock.reset()
            }
            clock.push(seconds, dt)
            strides.push(index, axes, dt, seconds)
            val input = window.push(axes, 0, dt) ?: return@readSamples
            val end = seconds * 1000
            val start = clock.startMs ?: return@readSamples
            if (start < 0 || end > duration - 5000 || start < lastAcceptedEnd - 1 || !strides.valid(seconds)) return@readSamples
            val target = reference.stableTarget(start, end, minimumSettlingMs = 20_000.0,
                endTrimMs = 5_000.0, minimumSpeedMps = 0.0) ?: return@readSamples
            while (grades.getOrNull(gradeIndex + 1)?.let { it.first <= start } == true) gradeIndex++
            val (at, grade) = grades[gradeIndex]
            if (start < at + (if (gradeIndex == 0) 0 else 20_000)) return@readSamples
            if (grades.getOrNull(gradeIndex + 1)?.let { end > it.first - 5000 } == true) return@readSamples
            if (!stableIntervalPrediction(predictions, start, end)) return@readSamples
            add(input, target.second * 3.6, grade, day, dir.name, end, reference.blockStartMs(target.first))
            lastAcceptedEnd = end
        }
    }

    /** Bound the full source interval, including the cell crossing either sample boundary. */
    private class IntervalWindowClock {
        private data class Span(val end: Double, val dt: Double)
        private val samples = ArrayDeque<Span>()
        private var seconds = 0.0
        val startMs: Double? get() = samples.firstOrNull()?.let { (it.end - it.dt) * 1000 }

        fun reset() {
            samples.clear()
            seconds = 0.0
        }

        fun push(end: Double, dt: Double) {
            samples.addLast(Span(end, dt))
            seconds += dt
            while (samples.firstOrNull()?.let { seconds - it.dt >= 8.0 + 1.0 / GradePhysics.BLOCK } == true) {
                seconds -= samples.removeFirst().dt
            }
        }
    }

    /** A running window needs observed strides; cadence and speed estimates are never labels. */
    private class StrideGate(dir: File) {
        private val converter = ImuConverter(
            SessionReplay.readMetaAccelCal(dir) ?: AccelCalibration.IDENTITY,
            SessionReplay.readMetaGyroCal(dir),
        )
        private val estimator = StrideEstimator()
        private val ends = ArrayDeque<Double>()

        fun reset() {
            estimator.reset()
            ends.clear()
        }

        fun push(index: Long, axes: ShortArray, dt: Double, elapsed: Double) {
            estimator.push(converter.sample(index, axes, 0), dt)?.let {
                ends.addLast(elapsed - (index - it.endIndex) * dt)
            }
            while (ends.firstOrNull()?.let { it < elapsed - 8 } == true) ends.removeFirst()
        }

        fun valid(elapsed: Double): Boolean = ends.size >= 8 && elapsed - ends.last() <= 1
    }

    suspend fun gradeStatistics(): FloatArray {
        val context = currentCoroutineContext()
        val sum = DoubleArray(GradePhysics.FEATURE_SIZE)
        val squares = DoubleArray(sum.size)
        var count = 0
        for (row in rows) {
            context.ensureActive()
            val physics = GradePhysics.compute(read(row))
            if (physics.coverage <= 0) continue
            count++
            for (i in sum.indices) {
                val value = physics.features[i].toDouble()
                sum[i] += value
                squares[i] += value * value
            }
        }
        require(count > 0) { localized("경사 학습에 필요한 유효 물리 특징이 없습니다.", "No valid physical features for grade training.") }
        return FloatArray(sum.size * 2) { i ->
            if (i < sum.size) (sum[i] / count).toFloat()
            else {
                val j = i - sum.size
                sqrt((squares[j] / count - (sum[j] / count).let { it * it }).coerceAtLeast(1e-10)).toFloat()
            }
        }
    }

    override fun close() {
        store?.close()
        file?.delete()
    }
}
