package com.openrunpod.pipeline

import com.openrunpod.data.RunningSample
import com.openrunpod.data.SessionReplay
import com.openrunpod.data.read
import com.openrunpod.ml.ImuMetricPrediction
import java.io.File
import kotlin.math.roundToLong

/** The activity result uses the measurements recorded during the workout. */
internal object ActivityRecordReader {
    fun read(dir: File): ActivityRecordResult {
        val measurements = runCatching { RunningSample.read(dir) }.getOrDefault(emptyList()).asSequence()
            .filter { it.elapsedMs >= 0 }
            .sortedBy { it.elapsedMs }
            .map { row ->
                SpeedReplayPoint(
                    row.elapsedMs / 1000.0,
                    (row.speedMps * 3.6).takeIf { it.isFinite() && it >= 0 },
                    ImuMetricPrediction(row.gradePct?.takeIf(Double::isFinite), row.cadenceSpm.takeIf(Double::isFinite)),
                )
            }.toList()
        val reference = File(dir, WORKOUT_TARGETS).takeIf { it.isFile }?.let { WorkoutSpeedReference(dir) }
        val duration = maxOf(
            SessionReplay.meta(dir, "recording_duration_ms")?.toLongOrNull() ?: reference?.lastTargetMs ?: 0,
            ((measurements.lastOrNull()?.seconds ?: 0.0) * 1000).roundToLong(),
        )
        val blocks = reference?.blocks(duration).orEmpty()
        return ActivityRecordResult(duration, blocks, measurements)
    }
}
