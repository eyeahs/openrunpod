package com.openrunpod.pipeline

import com.openrunpod.ui.localized

import com.openrunpod.data.isStairActivity
import com.openrunpod.data.RunningSample
import com.openrunpod.data.read
import com.openrunpod.data.SessionReplay
import com.openrunpod.data.SessionStore
import com.openrunpod.ml.RAW_WINDOWS_PER_CASE
import com.openrunpod.ml.RawSpeedCase
import com.openrunpod.ml.RawSpeedWindow
import com.openrunpod.ml.TreadmillIncline
import com.openrunpod.ml.hasRunningSignal
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import kotlin.math.roundToInt

/** Use speed and displayed grade only as labels. Preserve the source's real consecutive sample indices. */
internal class WorkoutTrainingImport(private val store: SessionStore) {
    private data class Sample(val index: Long, val axes: ShortArray, val dt: Double)
    private data class Segment(val case: RawSpeedCase, val block: Int, val windows: List<List<Sample>>)
    private data class Grade(val at: Double, val pct: Double)

    suspend fun extract(dir: File, confirmedGrade: Double?, confirmedAngle: Double?): List<File> {
        require(!dir.isStairActivity()) { localized("계단 활동은 러닝 학습에 사용할 수 없습니다.", "Stair activities cannot be used for running training.") }
        val context = currentCoroutineContext()
        val angle = SessionReplay.meta(dir, "initial_incline_degrees")?.toDoubleOrNull()?.takeIf { it in -30.0..30.0 }
            ?: confirmedAngle?.takeIf { it in -30.0..30.0 }
            ?: error(localized("기록의 기본 벨트 각도를 입력하세요.", "Enter the base belt angle for this recording."))
        val duration = SessionReplay.meta(dir, "recording_duration_ms")?.toLongOrNull()?.toDouble()
            ?: error(localized("종료한 워크아웃만 학습에 사용할 수 있습니다.", "Finish the workout before using it for training."))
        require(File(dir, "packet_timing.csv").isFile) { localized("워크아웃의 원시 샘플 시간 정보가 없습니다.", "Raw sample timestamps are missing.") }
        val timeline = File(dir, "workout_incline.csv").takeIf { it.isFile }?.useLines { lines ->
            lines.drop(1).map { line ->
                val at = line.substringBefore(',').toDouble()
                val grade = line.substringAfter(',').toDouble()
                require(at.isFinite() && grade in -30.0..30.0)
                Grade(at, grade)
            }.toList()
        }.orEmpty().ifEmpty {
            val grade = SessionReplay.meta(dir, "treadmill_grade_pct")?.toDoubleOrNull()
                ?: confirmedGrade
            require(grade != null && grade in -30.0..30.0) { localized("워크아웃 중 일정하게 유지한 설정 경사를 입력하세요.", "Enter the constant grade setting used during the workout.") }
            listOf(Grade(0.0, grade))
        }
        require(timeline.zipWithNext().all { (first, second) -> first.at <= second.at })
        val reference = WorkoutSpeedReference(dir)
        val interval = SessionReplay.meta(dir, "local_interval") == "true"
        val predictions = if (interval) RunningSample.read(dir).sortedBy { it.elapsedMs } else emptyList()
        require(!interval || predictions.isNotEmpty()) { localized("인터벌 정속 판정에 필요한 기존 모델 출력이 없습니다.", "Recorded model outputs are required to identify steady intervals.") }
        val candidates = linkedMapOf<Pair<Int, Int>, MutableList<Segment>>()
        val rawWindow = RawSpeedWindow()
        val axesValues = DoubleArray(6)
        val samples = mutableListOf<Sample>()
        val windows = mutableListOf<List<Sample>>()
        var current: Pair<Int, RawSpeedCase>? = null
        var start = 0.0
        var gradeIndex = 0
        var segmentStart = 0.0

        ActivityReplayReader.readSamples(dir, context::ensureActive) { index, axes, dt, seconds, gap ->
            val end = seconds * 1000
            if (end > duration) return@readSamples
            if (gap) {
                current = null
                rawWindow.reset()
                samples.clear()
                windows.clear()
            }
            if (samples.isEmpty()) start = end - dt * 1000
            while (timeline.getOrNull(gradeIndex + 1)?.let { it.at <= start } == true) gradeIndex++
            val grade = timeline[gradeIndex]
            val validGrade = start >= grade.at + if (gradeIndex == 0) 0 else 12_000
            val nextGrade = timeline.getOrNull(gradeIndex + 1)
            samples += Sample(index, axes.copyOf(), dt)
            for (axis in axes.indices) axesValues[axis] = axes[axis].toDouble()
            val features = rawWindow.push(axesValues, dt) ?: return@readSamples
            val target = reference.stableTarget(start, end, minimumSettlingMs = 20_000.0,
                endTrimMs = if (interval) 5_000.0 else 2_000.0)
            val case = target?.takeIf { validGrade && (nextGrade == null || end <= nextGrade.at - 2_000) &&
                features.all(Double::isFinite) && hasRunningSignal(features) &&
                end - start in 1_750.0..2_250.0
            }?.let { RawSpeedCase.exercise(grade.pct, (it.second * 36_000).roundToInt() / 10_000.0) }
            val key = if (case == null) null else target.first to case
            if (key != current || key == null) windows.clear()
            current = key
            if (key != null) {
                if (windows.isEmpty()) segmentStart = start
                windows += samples.toList()
                if (windows.size == 4) {
                    if (!interval || stableIntervalPrediction(predictions, segmentStart, end)) {
                        candidates.getOrPut(trainingBucket(key.second), ::mutableListOf)
                            .add(Segment(key.second, key.first, windows.toList()))
                    }
                    windows.clear()
                }
            }
            samples.clear()
        }
        // Round-robin across work blocks, choosing windows around the middle of each block.
        val selected = candidates.values.flatMap { segments ->
            val blocks = segments.groupBy { it.block }.values.map { block ->
                block.indices.sortedBy { kotlin.math.abs(it - block.lastIndex / 2.0) }.map(block::get)
            }
            (0 until blocks.maxOf { it.size }).asSequence().flatMap { offset -> blocks.mapNotNull { it.getOrNull(offset) } }
                .take(RAW_WINDOWS_PER_CASE / 4).toList()
        }.groupBy { it.case }

        require(selected.isNotEmpty()) { localized("속도와 경사가 안정된 연속 8초 러닝 구간을 찾지 못했습니다.", "No continuous eight-second running segments with stable speed and grade were found.") }
        val corrections = SpeedCorrections(null, SessionReplay.readMetaAccelCal(dir), SessionReplay.readMetaGyroCal(dir))
        val created = mutableListOf<File>()
        try {
            for ((case, segments) in selected) {
                context.ensureActive()
                val archive = ImuTrainingArchive(store, case, TreadmillIncline(angle, case.grade), case.speed / 3.6,
                    corrections, foot = null, gait = TreadmillGait.Running, workoutId = dir.name)
                try {
                    var previous = -1L
                    for (segment in segments.sortedBy { it.windows.first().first().index }) {
                        if (segment.windows.first().first().index <= previous) continue
                        for (window in segment.windows) {
                            window.forEach { archive.push(it.index, it.axes, 0, it.dt) }
                            archive.acceptWindow()
                            previous = window.last().index
                        }
                    }
                    created += File(store.root, checkNotNull(archive.close(publish = true)))
                } finally {
                    archive.close(publish = false)
                }
            }
            return created
        } catch (failure: Exception) {
            created.forEach(File::deleteRecursively)
            throw failure
        }
    }
}

internal fun trainingBucket(case: RawSpeedCase) = case.speed.roundToInt() to case.grade.roundToInt()

internal fun <T> spreadWindows(rows: List<T>, limit: Int): List<T> = when {
    rows.size <= limit -> rows
    limit <= 0 -> emptyList()
    limit == 1 -> listOf(rows[rows.size / 2])
    else -> List(limit) { index -> rows[index * rows.lastIndex / (limit - 1)] }
}

/** Offline stability gate: compare predictions with one another, independently of the label. */
internal fun stableIntervalPrediction(predictions: List<RunningSample>, start: Double, end: Double): Boolean {
    val index = predictions.binarySearchBy(start) { it.elapsedMs.toDouble() }
    val first = if (index >= 0) index else -index - 1
    val rows = predictions.subList(first, predictions.size).asSequence()
        .takeWhile { it.elapsedMs <= end }.toList()
    if (rows.size < 3 || rows.first().elapsedMs - start > 2_000 || end - rows.last().elapsedMs > 2_000 ||
        rows.zipWithNext().any { (a, b) -> b.elapsedMs - a.elapsedMs > 2_000 }) return false
    val speeds = rows.map { it.speedMps * 3.6 }
    val grades = rows.mapNotNull { it.gradePct }
    return speeds.all { it.isFinite() && it > 0 } && grades.size == rows.size && grades.all(Double::isFinite) &&
        speeds.max() - speeds.min() <= 1.0 && grades.max() - grades.min() <= 1.0
}
