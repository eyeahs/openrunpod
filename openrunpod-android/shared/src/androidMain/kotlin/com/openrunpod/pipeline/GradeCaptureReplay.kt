package com.openrunpod.pipeline

import com.openrunpod.ui.localized

import com.openrunpod.data.SessionReplay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

internal object GradeCaptureReplay {
    suspend fun evaluate(root: File, ids: List<String>, model: SplitTreadmillModel): GradeCaptureEvaluation {
        val context = currentCoroutineContext()
        val recordings = ids.map { id ->
            val dir = File(root, id).canonicalFile
            require(dir.parentFile == root.canonicalFile && dir.isDirectory) { localized("기록을 찾을 수 없습니다.", "Recording not found.") }
            dir
        }
        require(recordings.map { SessionReplay.meta(it, "grade_capture_id") }.distinct().singleOrNull() != null &&
            recordings.map { SessionReplay.meta(it, "foot") }.distinct().singleOrNull() != null &&
            recordings.map { SessionReplay.meta(it, "initial_incline_degrees") }.distinct().singleOrNull() != null) {
            localized("같은 프로그램과 장착 상태의 기록을 선택하세요.", "Select recordings from the same program and mounting position.")
        }
        val stages = recordings.mapNotNull { dir ->
            val role = GradeCaptureRole.entries.firstOrNull { it.key == SessionReplay.meta(dir, "grade_capture_role") }
            if (role == null || role == GradeCaptureRole.Walk || role == GradeCaptureRole.Comparison) return@mapNotNull null
            val target = ImuTrainingRecording.speedCase(dir.name)
            val reference = SessionReplay.meta(dir, "grade_reference_speed_kmh")?.toDoubleOrNull()
            require(target != null && target.speed == reference &&
                SessionReplay.meta(dir, "gait") == TreadmillGait.Running.title) { localized("같은 기준 속도의 달리기 기록이 필요합니다.", "Use running recordings at the same reference speed.") }
            val recording = ImuTrainingRecording(dir)
            val incline = requireNotNull(recording.treadmillIncline) { localized("트레드밀 경사 기록이 필요합니다.", "A recording with treadmill grade is required.") }
            val window = TemporalImuWindow()
            val estimates = mutableListOf<Double>()
            var firstSample = true
            var interruptedBlock = false
            recording.forEachSample(onWindowEnd = {
                if (!interruptedBlock) {
                    window.acceptBlock()?.let { wave ->
                        model.predict(wave, incline.initialAngleDegrees)?.settingGradePct?.let(estimates::add)
                    }
                }
                firstSample = true
                interruptedBlock = false
            }) { _, axes, _, gap ->
                context.ensureActive()
                if (gap) {
                    window.reset()
                    interruptedBlock = interruptedBlock || !firstSample
                }
                if (!interruptedBlock) window.append(axes, 0)
                firstSample = false
            }
            GradeReplayStage(dir.name, role, incline.settingPct, estimates)
        }
        return compareGradeReplay(stages)
    }
}
