package com.openrunpod.intervals.ui

import com.openrunpod.intervals.workoutDisplayName
import com.openrunpod.ui.localized
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openrunpod.intervals.LOCAL_TREADMILL_GRADE_RANGE
import com.openrunpod.intervals.workoutTargetSpeedMps
import com.openrunpod.ml.RAW_PREPARE_MS
import com.openrunpod.ml.RAW_TRAINING_SECONDS
import com.openrunpod.ml.REST_TRAINING_SECONDS
import com.openrunpod.pipeline.BASIC_STRIDE_SECONDS
import com.openrunpod.pipeline.GradeCaptureRole
import com.openrunpod.pipeline.PROGRAM_WARMUP_SECONDS
import com.openrunpod.pipeline.TreadmillCapture
import com.openrunpod.pipeline.TreadmillGait
import com.openrunpod.pipeline.TreadmillProgramProgress
import com.openrunpod.pipeline.treadmillProgramGait
import com.openrunpod.pipeline.treadmillWarmup
import com.openrunpod.platform.formatUs
import com.openrunpod.ui.ActivitySaveDialog
import com.openrunpod.ui.MainViewModel

private data class WorkoutTarget(val speed: Double?, val grade: Double?)

@Composable
internal fun LocalWorkoutActivityScreen(vm: MainViewModel, runId: String, onClose: () -> Unit) {
    val run by vm.intervalsRun.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()
    val progress = run.progress?.takeIf { it.runId == runId }
    val completion = run.completion?.takeIf { it.id == runId }
    LaunchedEffect(progress, completion?.awaitingSaveChoice) {
        if (progress == null && completion?.awaitingSaveChoice != true) onClose()
    }
    if (progress == null) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            ActivitySaveDialog(vm, runId)
        }
        return
    }
    val workout = progress.workout
    val blocks = remember(workout) { workout.workoutGraphBlocks() }
    val step = workout.steps.getOrNull(progress.stepIndex) ?: return
    val block = blocks.getOrNull(progress.stepIndex) ?: return
    val duration = step.durationMs ?: 0L
    val remaining = (duration - progress.stepElapsedMs).coerceAtLeast(0)
    val fraction = if (duration > 0) remaining.toFloat() / duration else 0f
    val grade = progress.treadmillSettingGradePct
    fun target(index: Int): WorkoutTarget? = workout.steps.getOrNull(index)?.let {
        WorkoutTarget(workoutTargetSpeedMps(it.target)?.times(3.6), grade)
    }
    var stop by rememberSaveable(runId) { mutableStateOf(false) }
    var editGrade by rememberSaveable(runId) { mutableStateOf(false) }
    BackHandler { stop = true }
    if (stop) {
        StopWorkoutDialog(onDismiss = { stop = false }, onStop = {
            stop = false
            vm.finishIntervalsRun()
        })
    }
    if (editGrade) {
        var value by rememberSaveable { mutableStateOf(grade?.let { formatUs("%.1f", it) }.orEmpty()) }
        val parsed = value.replace(',', '.').toDoubleOrNull()?.takeIf { it in LOCAL_TREADMILL_GRADE_RANGE }
        AlertDialog(
            onDismissRequest = { editGrade = false },
            title = { Text(localized("트레드밀 설정 경사", "Treadmill grade setting")) },
            text = { OutlinedTextField(value, { value = it }, label = { Text(localized("경사 (%)", "Grade (%)")) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)) },
            confirmButton = { TextButton(enabled = parsed != null, onClick = {
                parsed?.let { vm.setLocalIntervalGrade(runId, it) }
                editGrade = false
            }) { Text(localized("적용", "Apply")) } },
            dismissButton = { TextButton(onClick = { editGrade = false }) { Text(localized("취소", "Cancel")) } },
        )
    }
    TreadmillWorkoutLayout(
        title = workoutDisplayName(workout.name),
        blocks = blocks,
        cursor = block.startSecond + (progress.stepElapsedMs / 1000).toInt().coerceIn(0, block.durationSeconds),
        phase = workoutDisplayName(step.title),
        remainingSeconds = ((remaining + 999) / 1000).toInt(),
        remainingFraction = fraction,
        waiting = step.recovery || step.target.isBlank(),
        target = target(progress.stepIndex) ?: WorkoutTarget(null, null),
        measured = WorkoutTarget(progress.speedMps?.times(3.6), live.mlSettingGradePct),
        next = target(progress.stepIndex + 1),
        blockIndex = progress.stepIndex + 1,
        blockCount = workout.steps.size,
        onStop = { stop = true },
        actions = { TextButton(onClick = { editGrade = true }) { Text(localized("설정 경사 변경", "Change grade")) } },
    )
}

private fun TreadmillProgramProgress.graphBlocks(): List<RoutineBlock> {
    val warmupCount = if (walkingStart) 0 else 1
    val targets = buildList {
        if (!walkingStart) add(Triple(treadmillWarmup, PROGRAM_WARMUP_SECONDS, localized("웜업", "Warm-up")))
        steps.forEach { step ->
            add(Triple(step.target, step.durationSeconds ?: (RAW_PREPARE_MS / 1000).toInt() + RAW_TRAINING_SECONDS,
                step.role?.title ?: if (step.isStride) localized("스트라이드", "Stride") else localized("학습", "Training")))
        }
        finishSteps.forEach { step -> add(Triple(step.target, step.seconds, if (step.isStride) localized("스트라이드", "Stride") else localized("회복", "Recovery"))) }
    }
    var start = 0
    return targets.mapIndexed { index, (target, seconds, title) ->
        val recovery = finishSteps.getOrNull(index - steps.size - warmupCount)?.isStride == false
        RoutineBlock(index, title, if (recovery) "recovery" else "work",
            formatUs("%.1f km/h · %.1f%%", target.speed, target.grade), seconds, start, start + seconds,
            isRecovery = recovery).also { start = it.endSecond }
    }
}

@Composable
internal fun ProgramWorkoutActivityScreen(vm: MainViewModel, onClose: () -> Unit) {
    val progress by vm.programProgress.collectAsStateWithLifecycle()
    val stopPrompt by vm.programStopPrompt.collectAsStateWithLifecycle()
    val state by vm.imuTraining.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()
    val current = progress
    LaunchedEffect(current == null) { if (current == null) onClose() }
    if (current == null) return
    BackHandler {
        if (stopPrompt) vm.resolveTreadmillProgramStop(null) else vm.requestTreadmillProgramStop()
    }
    if (stopPrompt) {
        AlertDialog(
            onDismissRequest = { vm.resolveTreadmillProgramStop(null) },
            title = { Text(localized("프로그램 학습 중단", "Stop training program")) },
            text = { Text(localized("지금까지 수행한 학습과 운동 기록을 저장할까요?", "Save the training data and workout so far?")) },
            dismissButton = { TextButton(onClick = { vm.resolveTreadmillProgramStop(null) }) { Text(localized("계속", "Continue")) } },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { vm.resolveTreadmillProgramStop(false) }) {
                        Text(localized("삭제", "Delete"), color = MaterialTheme.colorScheme.error)
                    }
                    TextButton(onClick = { vm.resolveTreadmillProgramStop(true) }) {
                        Text(localized("저장", "Save"), fontWeight = FontWeight.Bold)
                    }
                }
            },
        )
    }
    val blocks = remember(current.steps, current.finishSteps, current.walkingStart) { current.graphBlocks() }
    val index = if (current.restPreparing || current.warmupSeconds != null) 0 else
        current.completed - current.previouslyCompleted + if (current.walkingStart) 0 else 1
    val block = blocks.getOrNull(index) ?: return
    val finishStep = current.finishStep
    val finishSeconds = current.finishSeconds
    val warmupSeconds = current.warmupSeconds
    val prepareSeconds = (RAW_PREPARE_MS / 1000).toInt()
    val stridePreparing = finishStep?.isStride == true && (finishSeconds ?: 0) > BASIC_STRIDE_SECONDS
    val waiting = current.restPreparing || warmupSeconds != null || (finishStep != null && (!finishStep.isStride || stridePreparing)) ||
        (finishStep == null && state.preparing)
    val isStride = current.steps.getOrNull(current.completed - current.previouslyCompleted)?.isStride == true
    val phase = when {
        current.restPreparing -> localized("정지 학습", "Standing still")
        warmupSeconds != null -> localized("웜업", "Warm-up")
        stridePreparing -> localized("스트라이드 준비", "Prepare for stride")
        finishStep?.isStride == true -> localized("스트라이드", "Stride")
        finishStep != null -> localized("회복", "Recovery")
        isStride -> if (state.preparing) localized("스트라이드 준비", "Prepare for stride") else localized("스트라이드 기록", "Recording stride")
        state.preparing -> localized("준비", "Prepare")
        else -> localized("기록", "Recording")
    }
    val remaining = when {
        current.restPreparing -> if (state.learningRest) state.seconds else REST_TRAINING_SECONDS
        warmupSeconds != null -> warmupSeconds
        stridePreparing -> (finishSeconds ?: 0) - BASIC_STRIDE_SECONDS
        finishSeconds != null -> finishSeconds
        else -> state.seconds
    }
    val phaseDuration = when {
        current.restPreparing -> REST_TRAINING_SECONDS
        warmupSeconds != null -> PROGRAM_WARMUP_SECONDS
        stridePreparing -> (finishStep?.seconds ?: BASIC_STRIDE_SECONDS) - BASIC_STRIDE_SECONDS
        finishStep?.isStride == true -> BASIC_STRIDE_SECONDS
        finishStep != null -> finishStep.seconds
        state.preparing -> prepareSeconds
        else -> block.durationSeconds - prepareSeconds
    }.coerceAtLeast(1)
    val blockRemaining = when {
        current.restPreparing -> block.durationSeconds
        warmupSeconds != null -> warmupSeconds
        finishSeconds != null -> finishSeconds
        state.preparing -> state.seconds + (block.durationSeconds - prepareSeconds).coerceAtLeast(0)
        else -> state.seconds
    }
    fun target(block: RoutineBlock?) = block?.let {
        WorkoutTarget(it.graphTargetSpeedKmh()?.toDouble(), it.runningInclinePercent()?.toDouble())
    }
    val active = state.activeCase?.takeIf { finishStep == null && warmupSeconds == null && !current.restPreparing }
    var gait by rememberSaveable(current.completed, active?.key) { mutableStateOf<TreadmillGait?>(null) }
    val defaultGait = active?.let {
        if (current.gradeRole == GradeCaptureRole.Walk) TreadmillGait.Walking
        else if (isStride) TreadmillGait.Running
        else treadmillProgramGait(it, if (current.walkingStart) TreadmillCapture.Training else TreadmillCapture.Validation)
    }
    val displayedGait = gait ?: defaultGait
    val changeGait: (() -> Unit)? = if (displayedGait != null && state.preparing && current.gradeRole == null) {
        {
            val next = if (displayedGait == TreadmillGait.Walking) TreadmillGait.Running else TreadmillGait.Walking
            gait = next
            vm.setTreadmillProgramGait(next)
        }
    } else null
    val adjusting = active != null && state.preparing
    val previous = if (adjusting) target(blocks.getOrNull(index - 1)) else null
    TreadmillWorkoutLayout(
        title = if (current.steps.firstOrNull()?.walkingOnly == true) localized("트레드밀 걷기 학습", "Treadmill walking") else localized("트레드밀 런닝 학습", "Treadmill running"),
        highlightSpeed = adjusting && target(block)?.speed != previous?.speed,
        highlightGrade = adjusting && target(block)?.grade != previous?.grade,
        blocks = blocks,
        cursor = block.endSecond - blockRemaining.coerceIn(0, block.durationSeconds),
        phase = phase,
        remainingSeconds = remaining,
        remainingFraction = remaining.toFloat() / phaseDuration,
        waiting = waiting,
        target = if (current.restPreparing) WorkoutTarget(0.0, null) else target(block) ?: WorkoutTarget(null, null),
        measured = WorkoutTarget(live.mlMps?.takeIf { live.mlTemporalSeconds == 8 }?.times(3.6), live.mlSettingGradePct),
        next = target(blocks.getOrNull(if (current.restPreparing) index else index + 1)),
        blockIndex = if (current.restPreparing) 0 else index + 1,
        blockCount = blocks.size,
        onStop = { vm.requestTreadmillProgramStop() },
        targetGait = displayedGait,
        onGaitClick = changeGait,
        actions = {
            if (current.restPreparing) Text(localized("벨트를 멈추고 10초간 가만히 서 있으세요.", "Stop the belt and stand still for 10 seconds."))
            current.gradeRole?.let { Text(it.title, style = MaterialTheme.typography.bodySmall) }
        },
    )
}

@Composable
private fun TreadmillWorkoutLayout(
    title: String,
    blocks: List<RoutineBlock>,
    cursor: Int,
    phase: String,
    remainingSeconds: Int,
    remainingFraction: Float,
    waiting: Boolean,
    target: WorkoutTarget,
    measured: WorkoutTarget,
    next: WorkoutTarget?,
    blockIndex: Int,
    blockCount: Int,
    onStop: () -> Unit,
    highlightSpeed: Boolean = false,
    highlightGrade: Boolean = false,
    targetGait: TreadmillGait? = null,
    onGaitClick: (() -> Unit)? = null,
    actions: @Composable () -> Unit,
) {
    val alertBorder = if (highlightSpeed || highlightGrade) {
        val transition = rememberInfiniteTransition(label = "Adjustment border")
        val alpha by transition.animateFloat(
            initialValue = 1f,
            targetValue = 0.1f,
            animationSpec = infiniteRepeatable(tween(500), RepeatMode.Reverse),
            label = "Border opacity",
        )
        Modifier.border(8.dp, Color.Red.copy(alpha = alpha))
    } else Modifier
    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
            .safeDrawingPadding().then(alertBorder).padding(horizontal = 16.dp),
    ) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val graphHeight = maxHeight / 3
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onBackground)
                    TextButton(onClick = onStop) { Text(localized("중단", "Stop"), color = MaterialTheme.colorScheme.error) }
                }
                RoutineWorkoutGraphCanvas(blocks, blocks.lastOrNull()?.endSecond ?: 0,
                    height = graphHeight, sportType = TrainingSportType.RUNNING, progressSeconds = cursor)
                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(localized("$phase · 남은 시간", "$phase · Remaining"), Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.titleMedium)
                        Text("$blockIndex/$blockCount", color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    }
                    RemainingTimeBar(remainingSeconds, remainingFraction, waiting)
                    MetricPair(
                        localized("목표 속도", "Target speed"), localized("목표 경사", "Target grade"), target, large = true, speedGait = targetGait,
                        onGaitClick = onGaitClick, highlightSpeed = highlightSpeed, highlightGrade = highlightGrade,
                    )
                    MetricPair(localized("측정 속도", "Live speed"), localized("측정 경사", "Live grade"), measured)
                    MetricPair(localized("다음 속도", "Next speed"), localized("다음 경사", "Next grade"), next ?: WorkoutTarget(null, null))
                    actions()
                }
            }
        }
    }
}

@Composable
private fun RemainingTimeBar(seconds: Int, fraction: Float, waiting: Boolean) {
    val remaining = fraction.coerceIn(0f, 1f)
    val shape = RoundedCornerShape(8.dp)
    Box(Modifier.fillMaxWidth().height(52.dp).clip(shape)
        .background(if (waiting) Color(0xFFB91C1C) else Color.Black)
        .border(1.dp, MaterialTheme.colorScheme.outline, shape)
        .semantics {
            contentDescription = localized("남은 시간 ${formatClock(seconds)}", "Time remaining ${formatClock(seconds)}")
            progressBarRangeInfo = ProgressBarRangeInfo(remaining, 0f..1f)
        }, contentAlignment = Alignment.Center) {
        Box(Modifier.align(Alignment.CenterStart).fillMaxHeight().fillMaxWidth(remaining).background(Color(0xFF1565C0)))
        Text(formatClock(seconds), fontSize = 30.sp, fontWeight = FontWeight.Bold, color = Color.White)
    }
}

@Composable
private fun MetricPair(speedLabel: String, gradeLabel: String, target: WorkoutTarget, large: Boolean = false,
    speedGait: TreadmillGait? = null, onGaitClick: (() -> Unit)? = null,
    highlightSpeed: Boolean = false, highlightGrade: Boolean = false,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Metric(speedLabel, target.speed, "km/h", large, Modifier.weight(1f), speedGait, onGaitClick, highlightSpeed)
        Metric(gradeLabel, target.grade, "%", large, Modifier.weight(1f), highlight = highlightGrade)
    }
}

@Composable
private fun Metric(label: String, value: Double?, unit: String, large: Boolean, modifier: Modifier,
    gait: TreadmillGait? = null, onGaitClick: (() -> Unit)? = null, highlight: Boolean = false) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("$label ($unit)", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value?.takeIf { it.isFinite() }?.let { formatUs("%.1f", it) } ?: "—",
            fontSize = if (large) 48.sp else 30.sp, lineHeight = if (large) 52.sp else 34.sp,
            fontWeight = if (large) FontWeight.Bold else FontWeight.Medium,
            color = if (highlight) Color.Red else MaterialTheme.colorScheme.onBackground, maxLines = 1)
        if (gait != null) {
            Text(if (gait == TreadmillGait.Walking) localized("(걷기)", "(Walking)") else localized("(러닝)", "(Running)"), fontSize = 24.sp, lineHeight = 28.sp,
                fontWeight = FontWeight.Bold, color = Color(0xFFFF5252),
                modifier = if (onGaitClick != null) Modifier.clickable(role = Role.Button, onClick = onGaitClick) else Modifier)
        }
    }
}

@Composable
private fun StopWorkoutDialog(onDismiss: () -> Unit, onStop: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(localized("운동을 중단할까요?", "Stop the workout?")) },
        confirmButton = { TextButton(onClick = onStop) { Text(localized("중단", "Stop")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(localized("계속", "Continue")) } })
}
