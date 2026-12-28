package com.openrunpod.pipeline

import com.openrunpod.data.SessionStore
import com.openrunpod.ml.MIN_HISTORY_WINDOWS_PER_CASE
import com.openrunpod.ml.MIN_RAW_WINDOWS_PER_CASE
import com.openrunpod.ml.RAW_TRAINING_SECONDS
import com.openrunpod.ml.RawSpeedCase
import com.openrunpod.ml.RawSpeedExample
import com.openrunpod.ml.SpeedInput
import com.openrunpod.ml.hasRunningSignal
import java.io.File

/** Recover history features from completed raw training sessions using their recorded calibration. */
internal object HistorySpeedArchive {
    fun load(store: SessionStore, cases: List<RawSpeedCase>): Map<RawSpeedCase, List<RawSpeedExample>> {
        val pending = cases.toMutableSet()
        val imported = mutableMapOf<RawSpeedCase, List<RawSpeedExample>>()
        for (dir in store.root.listFiles().orEmpty().sortedByDescending { it.name }) {
            if (pending.isEmpty()) break
            if (!dir.isDirectory) continue
            val case = ImuTrainingRecording.speedCase(dir.name)?.takeIf { it in pending } ?: continue
            val rows = runCatching { readExamples(dir, case) }.getOrNull() ?: continue
            imported[case] = rows
            pending.remove(case)
        }
        return imported
    }

    private fun readExamples(dir: File, case: RawSpeedCase): List<RawSpeedExample>? {
        val recording = ImuTrainingRecording(dir)
        val corrections = recording.corrections
        if (!corrections.available(SpeedInput.HISTORY)) return null
        if (recording.windowCount < MIN_RAW_WINDOWS_PER_CASE) return null
        val labels = recording.labels
        val speedKmh = labels.events.firstOrNull()?.labelKmh?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        val grade = labels.events.first().gradePct?.takeIf { it.isFinite() } ?: return null
        if (labels.voids.isNotEmpty() || labels.events.any {
                it.labelKmh != speedKmh || it.gradePct != grade || (it.displayGradePct ?: it.gradePct) != case.grade
            }
        ) {
            return null
        }
        val features = HistorySpeedFeatures()
        val examples = mutableListOf<RawSpeedExample>()
        recording.forEachSample(requireContiguousWindows = true) { _, axes, dt, gap ->
            if (gap) features.reset()
            features.push(corrections, axes.accelLsb(0), axes.gyroLsb(0), dt)?.takeIf(::hasRunningSignal)?.let {
                require(it.all(Double::isFinite))
                examples += RawSpeedExample(it, speedKmh / 3.6)
            }
        }
        return examples.takeIf { it.size in MIN_HISTORY_WINDOWS_PER_CASE..RAW_TRAINING_SECONDS }
    }
}
