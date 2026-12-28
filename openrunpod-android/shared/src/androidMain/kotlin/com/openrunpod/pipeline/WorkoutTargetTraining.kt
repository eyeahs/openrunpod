package com.openrunpod.pipeline

import com.openrunpod.ui.localized

import com.openrunpod.data.isStairActivity
import com.openrunpod.data.OUTDOOR_TRAINING_SOURCE
import com.openrunpod.data.SessionReplay
import com.openrunpod.data.SessionStore
import com.openrunpod.ml.NeuralSpeedModel
import com.openrunpod.ml.RAW_WINDOWS_PER_CASE
import com.openrunpod.ml.RawSpeedCase
import com.openrunpod.ml.RawSpeedExample
import com.openrunpod.ml.RawSpeedWindow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.openrunpod.protocol.PodProtocol
import java.io.File
import kotlin.math.abs

internal const val REFERENCE_FIT = "reference.fit"

internal class WorkoutTargetTraining(
    private val store: SessionStore,
    private val onWorkoutSelected: (String) -> Unit = {},
) {
    private fun directories() = store.root.listFiles().orEmpty().filter {
        it.isDirectory && !it.isStairActivity() && SessionReplay.meta(it, "source") == OUTDOOR_TRAINING_SOURCE
    }.sortedByDescending { it.name }

    fun hasApprovedWorkout() = directories().any {
        SessionReplay.meta(it, "workout_id") != null && File(it, WORKOUT_TRAINING_APPROVAL).isFile
    }

    suspend fun useWorkoutTargets(id: String, grade: Double?, angle: Double?): Int {
        val dir = directories().firstOrNull { it.name == id } ?: error(localized("워크아웃 기록을 찾을 수 없습니다.", "Workout recording not found."))
        store.checkWorkoutTrainingAvailable(dir)
        require(File(dir, WORKOUT_TARGETS).isFile) { localized("저장된 블록 속도가 없습니다.", "No saved block speeds.") }
        val existing = workoutArchives()[id].orEmpty()
        val archived = existing.ifEmpty { WorkoutTrainingImport(store).extract(dir, grade, angle) }
        try {
            File(dir, WORKOUT_TRAINING_APPROVAL).createNewFile()
        } catch (failure: Exception) {
            if (existing.isEmpty()) archived.forEach(File::deleteRecursively)
            throw failure
        }
        onWorkoutSelected(id)
        return archived.size
    }

    private fun workoutArchives() = store.root.listFiles().orEmpty().filter {
        it.isDirectory && ImuTrainingRecording.speedCase(it.name) != null
    }.mapNotNull { archive ->
        SessionReplay.meta(archive, "source_workout_id")?.let { it to archive }
    }.groupBy({ it.first }, { it.second })

    suspend fun loadWorkoutTargets(): List<RawSpeedExample> {
        val archives = workoutArchives()
        val grouped = linkedMapOf<Pair<Int, Int>, MutableList<RawSpeedExample>>()
        for (dir in directories().filter { File(it, WORKOUT_TRAINING_APPROVAL).isFile }) {
            val extracted = archives[dir.name]
            if (extracted != null) {
                for (archive in extracted) {
                    val case = ImuTrainingRecording.speedCase(archive.name) ?: continue
                    val rows = try {
                        ArchivedImuTraining.read(archive, case, minimumWindows = 1).first
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (_: Exception) {
                        continue
                    }
                    grouped.getOrPut(trainingBucket(case), ::mutableListOf).addAll(rows)
                }
            } else {
                // Preserve approvals made by earlier versions, with the same per-speed cap.
                val grade = SessionReplay.meta(dir, "treadmill_grade_pct")?.toDoubleOrNull() ?: 0.0
                val rows = try {
                    workoutExamples(dir)
                } catch (failure: CancellationException) {
                    throw failure
                } catch (_: Exception) {
                    continue
                }
                for (row in rows) {
                    val case = RawSpeedCase.exercise(grade, row.speedMps * 3.6) ?: continue
                    grouped.getOrPut(trainingBucket(case), ::mutableListOf).add(row)
                }
            }
        }
        return grouped.values.flatMap { spreadWindows(it, RAW_WINDOWS_PER_CASE) }
    }

    private suspend fun workoutExamples(dir: File): List<RawSpeedExample> {
        val reference = WorkoutSpeedReference(dir)
        return examples(dir, reference::speed)
    }

    private suspend fun examples(dir: File, speed: (Double, Double) -> Double?): List<RawSpeedExample> {
        val context = currentCoroutineContext()
        val duration = duration(dir) ?: error(localized("기록을 종료한 뒤 학습에 사용하세요.", "Finish recording before using this workout for training."))
        val window = RawSpeedWindow()
        val axes = DoubleArray(6)
        val examples = mutableListOf<RawSpeedExample>()
        var windowStart = Double.NaN
        var previousEnd = Double.NaN
        var nextIndex = -1L
        File(dir, "raw.csv").bufferedReader().use { raw ->
            require(raw.readLine() == "idx,gx,gy,gz,ax,ay,az")
            File(dir, "packet_timing.csv").useLines { lines ->
                for (line in lines.drop(1)) {
                    context.ensureActive()
                    val (firstField, countField, endField, dtField, gapField) = line.split(',')
                    val first = firstField.toLong()
                    val count = countField.toInt()
                    val end = endField.toDouble()
                    val dt = dtField.toDouble()
                    require(count in 1..1024 && end.isFinite() && PodProtocol.supportsSourceInterval(dt / 1000.0))
                    val start = end - count * dt
                    if (gapField.toBooleanStrict() || first != nextIndex || abs(start - previousEnd) > 250) {
                        window.reset()
                        windowStart = Double.NaN
                    }
                    repeat(count) { offset ->
                        val fields = requireNotNull(raw.readLine()).split(',')
                        require(fields.size == 7 && fields[0].toLong() == first + offset)
                        val sampleEnd = start + (offset + 1) * dt
                        if (sampleEnd in 0.0..duration.toDouble()) {
                            for (axis in axes.indices) axes[axis] = fields[axis + 1].toShort().toDouble()
                            if (windowStart.isNaN()) windowStart = sampleEnd - dt
                            window.push(axes, dt / 1000.0)?.let { features ->
                                if (sampleEnd - windowStart in 1700.0..2300.0 && features.all(Double::isFinite)) {
                                    speed(windowStart, sampleEnd)?.let {
                                        examples += RawSpeedExample(features, it)
                                    }
                                }
                                windowStart = Double.NaN
                            }
                        }
                    }
                    nextIndex = first + count
                    previousEnd = end
                }
            }
            require(raw.readLine() == null) { localized("IMU 샘플과 시간 정보가 일치하지 않습니다.", "IMU samples and timestamps do not match.") }
        }
        return examples
    }

    private fun duration(dir: File) = SessionReplay.meta(dir, "recording_duration_ms")?.toLongOrNull()

    companion object {
        fun fit(examples: List<RawSpeedExample>, checkCancellation: () -> Unit): NeuralSpeedModel? {
            if (examples.size < 12 || examples.maxOf { it.speedMps } - examples.minOf { it.speedMps } < 0.5) return null
            return NeuralSpeedModel.fit(examples, checkCancellation)
        }
    }
}
