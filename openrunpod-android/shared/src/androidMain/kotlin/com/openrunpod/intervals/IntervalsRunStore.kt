package com.openrunpod.intervals

import com.openrunpod.ui.localized
import com.openrunpod.data.IntervalsLapResult
import com.openrunpod.data.IntervalsRunResult
import com.openrunpod.data.IntervalsUploadReceipt
import com.openrunpod.data.STAIR_STEPPER
import com.openrunpod.data.WorkoutBlockLap
import com.openrunpod.data.read
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.time.Instant
import java.time.ZoneId

internal class IntervalsRunStore(private val root: File) {
    fun save(run: RecordedIntervalsRun) {
        root.mkdirs()
        val staging = Files.createTempDirectory(root.toPath(), ".saving-").toFile()
        try {
            run.writeFit(File(staging, "activity.fit"))
            val metadata = JSONObject()
                .put("athlete", run.athleteId)
                .put("workout", run.workout.id)
                .put("sport", run.workout.sport)
                .put("name", run.workout.name)
                .put("startedAt", run.startedAtMs)
                .put("elapsedMs", run.elapsedMs)
                .put("distanceM", run.distanceM)
                .put("ascentM", run.elevation?.ascentM)
                .put("descentM", run.elevation?.descentM)
                .put("climbedSteps", run.elevation?.climbedSteps)
                .put("descendedSteps", run.elevation?.descendedSteps)
                .put("stepmillHeightM", run.elevation?.stepmillHeightM)
                .put("rawWorkoutId", run.id.takeIf { run.elevation != null })
                .putMetrics(run.points)
            val laps = JSONArray()
            var pointIndex = 0
            for (lap in run.laps) {
                val from = pointIndex
                while (pointIndex < run.points.size && run.points[pointIndex].elapsedMs <= lap.endMs) pointIndex++
                laps.put(
                    JSONObject().put("title", lap.title)
                        .put("elapsedMs", lap.endMs - lap.startMs)
                        .put("distanceM", lap.distanceM)
                        .putMetrics(run.points.subList(from, pointIndex)),
                )
            }
            metadata.put("laps", laps)
            if (run.workout.planned) {
                val blockLaps = JSONArray()
                fun second(elapsed: Long) = (run.startedAtMs + elapsed) / 1000 - run.startedAtMs / 1000
                for (lap in run.laps) {
                    blockLaps.put(JSONObject()
                        .put("label", lap.title)
                        .put("start", second(lap.startMs))
                        .put("end", second(lap.endMs))
                        .put("recovery", lap.recovery))
                }
                metadata.put("workoutBlockLaps", blockLaps)
            }
            File(staging, "run.json").writeText(metadata.toString())
            Files.move(staging.toPath(), File(root, run.id).toPath(), ATOMIC_MOVE)
        } finally {
            staging.deleteRecursively()
        }
    }

    fun list(athlete: String?): List<IntervalsRunResult> =
        root.listFiles().orEmpty()
            .filter { it.isDirectory && !it.name.startsWith(".") }
            .sortedByDescending(File::getName)
            .mapNotNull { dir -> runCatching { summary(dir, athlete) }.getOrNull() }

    fun upload(id: String, athlete: String, send: (File, IntervalsRunResult) -> Unit) {
        require(id.matches(Regex("[0-9]+-[a-f0-9-]+"))) { localized("운동 기록을 찾을 수 없습니다.", "Workout not found.") }
        val dir = File(root, id)
        val result = summary(dir, athlete)
        require(result.canUpload) { localized("운동을 시작한 계정으로 연결하세요.", "Connect the account used to start the workout.") }
        if (!result.uploaded) send(dir, result)
    }

    private fun summary(dir: File, athlete: String?): IntervalsRunResult {
        val data = JSONObject(File(dir, "run.json").readText())
        val date = Instant.ofEpochMilli(data.getLong("startedAt")).atZone(ZoneId.systemDefault()).toLocalDate().toString()
        val owner = data.getString("athlete")
        val sport = data.optString("sport", "Run")
        val receipt = IntervalsUploadReceipt.read(dir)
        val unassigned = sport == STAIR_STEPPER && owner.isEmpty()
        val laps = data.optJSONArray("laps") ?: JSONArray()
        return IntervalsRunResult(
            dir.name, data.getString("workout"), data.getString("name"), date,
            data.getLong("elapsedMs"), data.getDouble("distanceM"),
            uploaded = receipt != null && (unassigned || receipt.athleteId == owner),
            canUpload = athlete != null && (unassigned || athlete == owner),
            sport = sport,
            ascentM = data.metric("ascentM"),
            descentM = data.metric("descentM"),
            climbedSteps = data.optInt("climbedSteps", -1).takeIf { it >= 0 },
            descendedSteps = data.optInt("descendedSteps", -1).takeIf { it >= 0 },
            stepmillHeightM = data.metric("stepmillHeightM"),
            averageSpeedMps = data.metric("speedMps"),
            averageGradePct = data.metric("gradePct"),
            averageCadenceRpm = data.metric("cadenceRpm"),
            laps = (0 until laps.length()).map { index ->
                val lap = laps.getJSONObject(index)
                IntervalsLapResult(
                    lap.getString("title"), lap.getLong("elapsedMs"), lap.getDouble("distanceM"),
                    lap.metric("speedMps"), lap.metric("gradePct"), lap.metric("cadenceRpm"),
                )
            },
        )
    }

    private fun JSONObject.putMetrics(points: List<RunPoint>): JSONObject =
        put("speedMps", points.mapNotNull { it.reading.speedMps }.average().takeIf(Double::isFinite))
            .put("gradePct", points.mapNotNull { it.reading.gradePct }.average().takeIf(Double::isFinite))
            .put("cadenceRpm", points.mapNotNull { it.reading.cadenceRpm }.average().takeIf(Double::isFinite))

    private fun JSONObject.metric(field: String) = optDouble(field).takeIf(Double::isFinite)
}

internal fun readWorkoutBlockLaps(dir: File): List<WorkoutBlockLap> {
    val metadata = File(dir, "run.json")
    if (!metadata.isFile) return emptyList()
    val rows = JSONObject(metadata.readText()).optJSONArray("workoutBlockLaps") ?: return emptyList()
    return (0 until rows.length()).map { index ->
        val row = rows.getJSONObject(index)
        WorkoutBlockLap(row.getString("label"), row.getInt("start"), row.getInt("end"), row.getBoolean("recovery"))
    }
}
