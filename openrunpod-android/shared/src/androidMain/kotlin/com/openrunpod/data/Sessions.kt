package com.openrunpod.data

import com.openrunpod.algo.AccelCalibration
import com.openrunpod.algo.Stride
import com.openrunpod.ml.LabeledStride
import com.openrunpod.pipeline.TreadmillCapture
import com.openrunpod.pipeline.WORKOUT_TARGETS
import com.openrunpod.pipeline.WORKOUT_TRAINING_APPROVAL
import com.openrunpod.pipeline.WorkoutBlockExclusions
import com.openrunpod.pipeline.REFERENCE_FIT
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.Locale

internal const val STAIR_ACTIVITY_SOURCE = "stair_activity"
internal const val OUTDOOR_TRAINING_SOURCE = "outdoor_training"
internal const val TREADMILL_PROGRAM_ACTIVITY_SOURCE = "treadmill_program_activity"
internal const val IMU_SPEED_TRAINING_SOURCE = "imu_speed_training"

/** A copied or renamed stair session must never become a treadmill input. */
internal fun File.isStairActivity(): Boolean {
    if (File(this, "stair_labels.csv").exists() || File(this, "stair_activity.json").exists()) return true
    val meta = File(this, "meta.txt")
    if (!meta.isFile) return false
    return meta.useLines { lines ->
        lines.any { line ->
            val key = line.substringBefore('=')
            val value = line.substringAfter('=').trim().lowercase()
            key in setOf("source", "activity_type", "sport", "stair_mode", "motion", "gait") &&
                (value.contains("stair") || value.contains("stepmill") ||
                    value.contains("계단") || value.contains("스텝밀"))
        }
    }
}

/** strides.csv 한 줄 = 걸음 하나 (+ 라벨, 없으면 빈 칸) */
object StrideCsv {
    const val HEADER =
        "start_idx,end_idx,label_mps,time_s,length_m,horiz_m,vert_m," +
            "peak_gyro,peak_acc_g,sat_frac,resid_v,low_gyro_frac,zupt_mps,label_grade_pct,estimated_gct_ms"

    /** 새 필드는 뒤에 추가한다. 경사/GCT가 없는 기존 파일도 읽을 수 있다. */
    fun line(
        s: Stride,
        labelMps: Double?,
        labelGradePct: Double? = null,
    ): String =
        String.format(
            Locale.US,
            "%d,%d,%s,%.5f,%.5f,%.5f,%.5f,%.4f,%.4f,%.5f,%.5f,%.5f,%.5f,%s,%s",
            s.startIndex,
            s.endIndex,
            labelMps?.let { String.format(Locale.US, "%.5f", it) } ?: "",
            s.timeSec,
            s.lengthM,
            s.horizM,
            s.vertM,
            s.peakGyro,
            s.peakAccG,
            s.satFrac,
            s.residualV,
            s.lowGyroFrac,
            s.zuptSpeed,
            labelGradePct?.let { String.format(Locale.US, "%.2f", it) } ?: "",
            s.groundContactMs?.let { String.format(Locale.US, "%.2f", it) } ?: "",
        )

    fun parse(line: String): Pair<Stride, Double?>? {
        val c = line.split(',')
        if (c.size < 12) return null
        return try {
            Stride(
                startIndex = c[0].toLong(),
                endIndex = c[1].toLong(),
                timeSec = c[3].toDouble(),
                lengthM = c[4].toDouble(),
                horizM = c[5].toDouble(),
                vertM = c[6].toDouble(),
                peakGyro = c[7].toDouble(),
                peakAccG = c[8].toDouble(),
                satFrac = c[9].toDouble(),
                residualV = c[10].toDouble(),
                lowGyroFrac = c[11].toDouble(),
                groundContactMs = c.getOrNull(14)?.toDoubleOrNull(),
            ) to c[2].takeIf { it.isNotBlank() }?.toDouble()
        } catch (e: NumberFormatException) {
            null
        }
    }

    /** 경사 라벨 (열 14, 없으면 null) */
    fun parseGrade(line: String): Double? =
        line
            .split(',')
            .getOrNull(13)
            ?.takeIf { it.isNotBlank() }
            ?.toDoubleOrNull()

    /** 걸음 + 속도 라벨 + 경사 라벨. labels.txt의 무효 구간에 든 걸음은 라벨 없음으로 읽는다 */
    fun read(dir: File): List<Triple<Stride, Double?, Double?>> {
        val f = File(dir, "strides.csv")
        if (!f.exists()) return emptyList()
        val labels = LabelLog.read(dir)
        return f.useLines { lines ->
            lines
                .drop(1)
                .mapNotNull { l ->
                    val (s, label) = parse(l) ?: return@mapNotNull null
                    if (label == null || labels.isVoid(s.endIndex)) Triple(s, null, null) else Triple(s, label, parseGrade(l))
                }.toList()
        }
    }

    /** 무효 구간의 라벨을 파일에서도 지운다 (PC에서 strides.csv만 읽는 분석도 맞도록). 기록 종료 시 호출 */
    fun blankVoidLabels(dir: File) {
        val labels = LabelLog.read(dir)
        val f = File(dir, "strides.csv")
        if (labels.voids.isEmpty() || !f.exists()) return
        val out =
            f.readLines().map { l ->
                val c = l.split(',').toMutableList()
                val end = c.getOrNull(1)?.toLongOrNull()
                if (end != null && labels.isVoid(end) && c.size > 2) {
                    c[2] = ""
                    if (c.size > 13) c[13] = ""
                    c.joinToString(",")
                } else {
                    l
                }
            }
        f.writeText(out.joinToString("\n") + "\n")
    }
}

/**
 * 세션 폴더 구성
 *   raw.csv     원시 IMU (나중에 알고리즘을 고쳐도 재처리 가능하도록 전부 저장)
 *   sync.csv    ODR 추정용 동기 정보
 *   strides.csv 걸음별 특징 + 라벨
 *   meta.txt    ODR 등
 */
class SessionRecorder(
    val dir: File,
    meta: Map<String, String>,
) : Closeable {
    val id: String get() = dir.name
    private val raw: BufferedWriter
    private val sync: BufferedWriter
    private val strides: BufferedWriter
    private val heartRate: BufferedWriter
    private val runningMetrics: BufferedWriter
    private val packetTiming: BufferedWriter?
    private val stairLabels: BufferedWriter?
    internal val isOutdoorTraining = meta["source"] == OUTDOOR_TRAINING_SOURCE
    private var lastFlush = System.currentTimeMillis()

    init {
        dir.mkdirs()
        val stairs = meta["source"] == STAIR_ACTIVITY_SOURCE
        stairLabels = if (stairs) File(dir, "stair_labels.csv").bufferedWriter().apply {
            write("start_idx,end_idx,elapsed_ms,detected_motion,climbed_steps,descended_steps\n")
        } else null
        packetTiming = if (isOutdoorTraining || stairs || meta["source"] == TREADMILL_PROGRAM_ACTIVITY_SOURCE) {
            File(dir, "packet_timing.csv").bufferedWriter().apply {
                write("first_idx,count,last_elapsed_ms,dt_ms,discontinuity\n")
            }
        } else null
        File(dir, "meta.txt").writeText(meta.entries.joinToString("\n") { "${it.key}=${it.value}" } + "\n")
        raw = File(dir, "raw.csv").bufferedWriter().apply { write("idx,gx,gy,gz,ax,ay,az\n") }
        sync = File(dir, "sync.csv").bufferedWriter().apply { write("seq,flags,sync_idx,sync_t_us\n") }
        strides = File(dir, "strides.csv").bufferedWriter().apply { write(StrideCsv.HEADER + "\n") }
        heartRate = File(dir, "heart_rate.csv").bufferedWriter().apply { write("timestamp_ms,elapsed_ms,bpm,sensor_contact\n") }
        runningMetrics = File(dir, RunningSample.FILE).bufferedWriter().apply { write(RunningSample.HEADER + "\n") }
    }

    fun writeRaw(
        index: Long,
        raw6: ShortArray,
        offset: Int,
    ) {
        val sb = StringBuilder(48).append(index)
        for (k in 0 until 6) sb.append(',').append(raw6[offset + k].toInt())
        raw.write(sb.append('\n').toString())
    }

    fun writeSync(
        seq: Int,
        flags: Int,
        syncIndex: Long,
        syncTimeUs: Long,
    ) {
        sync.write("$seq,$flags,$syncIndex,$syncTimeUs\n")
    }

    internal fun writePacketTiming(first: Long, count: Int, lastElapsedMs: Long, dtMs: Double, discontinuity: Boolean) {
        packetTiming?.write("$first,$count,$lastElapsedMs,$dtMs,$discontinuity\n")
        if (isOutdoorTraining || stairLabels != null) flushIfNeeded()
    }

    internal fun writeStairLabel(stride: Stride, elapsedMs: Long, detected: String?, climbed: Int, descended: Int) {
        stairLabels?.write("${stride.startIndex},${stride.endIndex},$elapsedMs,${detected.orEmpty()},$climbed,$descended\n")
    }

    fun writeStride(
        s: Stride,
        labelMps: Double?,
        labelGradePct: Double?,
    ) {
        strides.write(StrideCsv.line(s, labelMps, labelGradePct) + "\n")
        flushIfNeeded()
    }

    fun writeHeartRate(
        timestampMs: Long,
        elapsedMs: Long,
        bpm: Int?,
        sensorContact: Boolean?,
    ) {
        heartRate.write("$timestampMs,$elapsedMs,${bpm ?: ""},${sensorContact ?: ""}\n")
        flushIfNeeded()
    }

    fun writeRunningSample(sample: RunningSample) {
        runningMetrics.write(sample.toCsv() + "\n")
        flushIfNeeded()
    }

    fun finishTiming(elapsedMs: Long) {
        File(dir, "meta.txt").appendText("recording_duration_ms=$elapsedMs\n")
    }

    private fun flushIfNeeded() {
        val now = System.currentTimeMillis()
        if (now - lastFlush > 5000) { // 앱이 죽어도 최근 몇 초만 잃도록
            flush()
            lastFlush = now
        }
    }

    fun flush() {
        raw.flush()
        sync.flush()
        strides.flush()
        heartRate.flush()
        runningMetrics.flush()
        packetTiming?.flush()
        stairLabels?.flush()
    }

    override fun close() {
        raw.close()
        sync.close()
        strides.close()
        heartRate.close()
        runningMetrics.close()
        packetTiming?.close()
        stairLabels?.close()
    }
}

data class WorkoutTrainingSelection(val ids: Set<String> = emptySet(), val includePreviouslyApproved: Boolean = true) {
    internal fun isLocked(dir: File, approved: Boolean) =
        dir.name in ids || (includePreviouslyApproved && approved)
}

class SessionStore(
    val root: File,
    private val workoutTrainingSelection: () -> WorkoutTrainingSelection = { WorkoutTrainingSelection() },
) {
    init {
        root.mkdirs()
    }

    fun newSessionDir(id: String): File {
        var dir = File(root, id)
        var suffix = 1
        while (!dir.mkdir()) {
            if (!dir.exists()) throw IOException("세션 폴더를 만들 수 없습니다: ${dir.name}")
            dir = File(root, "${id}_${suffix++}")
        }
        return dir
    }

    internal fun checkWorkoutTrainingAvailable(dir: File) {
        val approved = File(dir, WORKOUT_TRAINING_APPROVAL).isFile
        check(!workoutTrainingSelection().isLocked(dir, approved)) { "이미 학습에 추가된 활동입니다. ML 재학습 후 다시 선택할 수 있습니다." }
    }

    private fun legacySessionStart(id: String): Long? = runCatching {
        val date = java.time.LocalDateTime.parse(id.take(15),
            java.time.format.DateTimeFormatter.ofPattern("uuuuMMdd_HHmmss")
                .withResolverStyle(java.time.format.ResolverStyle.STRICT))
        date.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
    }.getOrNull()

    fun list(): List<SessionSummary> {
        val selection = workoutTrainingSelection()
        return sessionDirs().filterNot { dir ->
            (SessionReplay.meta(dir, "local_interval") == "true" ||
                SessionReplay.meta(dir, "source") == TREADMILL_PROGRAM_ACTIVITY_SOURCE) &&
                SessionReplay.meta(dir, "recording_duration_ms") == null
        }.filterNot { it.isStairActivity() }.map { dir ->
            val rows = readStrides(dir)
            val source = SessionReplay.meta(dir, "source")
            val isMlTraining = source == IMU_SPEED_TRAINING_SOURCE
            val trainingLabels = if (isMlTraining) LabelLog.read(dir) else Labels.EMPTY
            val trainingFoot = if (isMlTraining) {
                val value = SessionReplay.meta(dir, "foot") ?: TrainingFoot.Left.value
                TrainingFoot.entries.firstOrNull { it.value == value }
            } else null
            val workoutRaw = SessionReplay.meta(dir, "workout_id") != null
            val targetApproved = workoutRaw && File(dir, WORKOUT_TRAINING_APPROVAL).isFile
            val fitAttached = workoutRaw && File(dir, REFERENCE_FIT).isFile
            SessionSummary(
                id = dir.name,
                startedAtMs = SessionReplay.meta(dir, "recording_started_at_ms")?.toLongOrNull()?.takeIf { it > 0 }
                    ?: legacySessionStart(dir.name),
                durationMs = SessionReplay.meta(dir, "recording_duration_ms")?.toLongOrNull()?.takeIf { it >= 0 },
                workoutRaw = workoutRaw,
                workoutTargets = workoutRaw && File(dir, WORKOUT_TARGETS).isFile,
                workoutSettingGrade = if (workoutRaw) SessionReplay.meta(dir, "treadmill_grade_pct")?.toDoubleOrNull() else null,
                workoutDeckAngle = if (workoutRaw) SessionReplay.meta(dir, "initial_incline_degrees")?.toDoubleOrNull() else null,
                workoutTargetsApproved = targetApproved,
                hasReferenceFit = fitAttached,
                workoutTrainingLocked = workoutRaw && selection.isLocked(dir, targetApproved),
                workoutRawFinished = workoutRaw && SessionReplay.meta(dir, "recording_duration_ms") != null,
                intervalsUpload = IntervalsUploadReceipt.read(dir),
                strides = rows.size,
                labeled = rows.count { it.second != null },
                labelsKmh =
                    rows
                        .mapNotNull { it.second }
                        .map { Math.round(it * 36) / 10.0 }
                        .ifEmpty { trainingLabels.events.mapNotNull { it.labelKmh }.map { Math.round(it * 10) / 10.0 } }
                        .distinct()
                        .sorted(),
                gradesPct =
                    rows
                        .filter { it.second != null }
                        .mapNotNull { it.third }
                        .map { Math.round(it * 10) / 10.0 }
                        .ifEmpty { trainingLabels.events.mapNotNull { it.gradePct }.map { Math.round(it * 10) / 10.0 } }
                        .distinct()
                        .sorted(),
                hasRaw = File(dir, "raw.csv").let { it.isFile && (!workoutRaw || it.length() > "idx,gx,gy,gz,ax,ay,az\n".length) },
                replayed = File(dir, "strides_live.csv").exists(),
                name =
                    File(dir, "name.txt")
                        .takeIf { it.isFile }
                        ?.readText()
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() } ?: dir.name,
                isMlTraining = isMlTraining,
                trainingSettingGradePct = trainingLabels.events.firstOrNull()?.displayGradePct,
                validationOnly = isMlTraining && SessionReplay.meta(dir, "capture_purpose") == TreadmillCapture.Validation.name,
                trainingWindows = if (isMlTraining) {
                    File(dir, "training_windows.csv").takeIf { it.isFile }?.useLines { it.drop(1).count() } ?: 0
                } else 0,
                trainingGait = if (isMlTraining) SessionReplay.meta(dir, "gait")?.takeIf { it.isNotBlank() } else null,
                trainingFoot = trainingFoot,
                trainingReferenceGradePct = trainingLabels.referenceGradePct,
                gradeCaptureId = if (isMlTraining) SessionReplay.meta(dir, "grade_capture_id") else null,
                gradeCaptureRole = if (isMlTraining) SessionReplay.meta(dir, "grade_capture_role") else null,
                gradeCaptureStepIndex = if (isMlTraining) SessionReplay.meta(dir, "grade_capture_step_index")?.toIntOrNull() else null,
                gradeCapturePlanKey = if (isMlTraining) SessionReplay.meta(dir, "grade_capture_plan_key") else null,
                treadmillProgramId = if (isMlTraining) SessionReplay.meta(dir, "treadmill_program_id") else null,
                isTreadmillProgramActivity = source == TREADMILL_PROGRAM_ACTIVITY_SOURCE,
                isWorkoutTrainingImport = isMlTraining && SessionReplay.meta(dir, "source_workout_id") != null,
            )
        }
    }

    fun replay(
        id: String,
        accelCal: AccelCalibration? = null,
    ): SessionReplay.Result {
        val dir = File(root, id)
        val accel = accelCal ?: SessionReplay.readMetaAccelCal(dir) ?: AccelCalibration.IDENTITY
        return SessionReplay.run(dir, accel)
    }

    internal fun replayExercise(id: String) = replay(id)

    fun loadLabeled(excludeId: String? = null): List<LabeledStride> =
        sessionDirs().filter {
            it.name != excludeId && SessionReplay.meta(it, "capture_purpose") != TreadmillCapture.Validation.name
        }.flatMap { dir ->
            val allowed = try {
                if (SessionReplay.meta(dir, "source_workout_id") != null) WorkoutBlockExclusions.importedAllowedRanges(dir)
                else WorkoutBlockExclusions.allowedSampleRanges(dir)
            } catch (_: Exception) {
                return@flatMap emptyList()
            }
            readStrides(dir).mapNotNull { (s, label, _) ->
                if (allowed?.none { s.startIndex >= it.first && s.endIndex <= it.last } == true) null
                else label?.let { LabeledStride(dir.name, it, s) }
            }
        }

    fun delete(id: String) {
        File(root, id).deleteRecursively()
    }

    /** 표시 이름만 저장한다. 폴더 ID와 학습 라벨의 세션 식별자는 유지한다. */
    fun rename(
        id: String,
        name: String,
    ) {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty() && trimmed.length <= MAX_NAME_LENGTH) { "이름은 1~${MAX_NAME_LENGTH}자로 입력하세요." }
        require(trimmed.none { it.isISOControl() }) { "이름에는 줄바꿈이나 제어 문자를 넣을 수 없습니다." }
        val dir = File(root, id).canonicalFile
        require(dir.parentFile == root.canonicalFile && dir.isDirectory && File(dir, "strides.csv").isFile) {
            "기록을 찾을 수 없습니다."
        }
        File(dir, "name.txt").writeText(trimmed)
    }

    internal fun previewWorkoutRaw(id: String): List<String> {
        val dir = File(root, id).canonicalFile
        require(dir.parentFile == root.canonicalFile && SessionReplay.meta(dir, "workout_id") != null) {
            "워크아웃 기록을 찾을 수 없습니다."
        }
        return File(dir, "raw.csv").useLines { it.take(25).toList() }
    }

    fun exportFit(id: String): File {
        val dir = File(root, id).canonicalFile
        require(dir.parentFile == root.canonicalFile && dir.isDirectory && File(dir, "strides.csv").isFile) {
            "기록을 찾을 수 없습니다."
        }
        return SessionFitExporter.export(dir)
    }

    companion object {
        const val MAX_NAME_LENGTH = MAX_SESSION_NAME_LENGTH
    }

    private fun sessionDirs(): List<File> =
        root.listFiles()?.filter { File(it, "strides.csv").exists() }?.sortedBy { it.name } ?: emptyList()

    private fun readStrides(dir: File) = StrideCsv.read(dir)
}
