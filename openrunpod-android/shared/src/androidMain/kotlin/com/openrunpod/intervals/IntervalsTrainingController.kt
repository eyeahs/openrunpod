package com.openrunpod.intervals

import com.openrunpod.ui.localized
import android.os.SystemClock
import com.openrunpod.algo.HeartRateHistory
import com.openrunpod.algo.HeartRateReading
import com.openrunpod.algo.StairElevation
import com.openrunpod.algo.StairMeasurement
import com.openrunpod.data.IntervalsCalendarEntry
import com.openrunpod.data.IntervalsConnectionState
import com.openrunpod.data.IntervalsHeartRateSample
import com.openrunpod.data.IntervalsRunCompletion
import com.openrunpod.data.IntervalsRepository
import com.openrunpod.data.IntervalsRunState
import com.openrunpod.data.IntervalsWeek
import com.openrunpod.data.IntervalsWorkoutStep
import com.openrunpod.data.STAIR_STEPPER
import com.openrunpod.ml.MotionLabel
import com.openrunpod.pipeline.LiveState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters
import java.util.UUID

internal class IntervalsTrainingController(
    private val scope: CoroutineScope,
    private val repository: IntervalsRepository,
    private val store: IntervalsRunStore,
    private val live: () -> LiveState,
    private val heart: () -> HeartRateReading?,
    private val motion: () -> MotionLabel?,
    private val startStairElevation: (String, String, Long, Long, Double?) -> Unit,
    private val stairElevation: () -> StairElevation?,
    private val stairMeasurement: () -> StairMeasurement?,
    private val stopStairElevation: () -> StairElevation?,
    private val startWorkoutRaw: (String, String, Long, Long, Boolean, Double?) -> Unit,
    private val updateWorkoutGrade: (String, Long, Double) -> Unit,
    private val freezeWorkoutRaw: (String) -> Unit,
    private val updateWorkoutTarget: (String, Long, Double?) -> Unit,
    private val finishWorkoutRaw: (String, Long, Boolean) -> Deferred<Unit>,
    private val loadLocalSpeed: () -> Double?,
    private val saveLocalDefaults: (LocalIntervalPreset?, LocalIntervals) -> Unit,
    private val cue: (finished: Boolean) -> Unit,
) {
    private val mutableWeek = MutableStateFlow(IntervalsWeek())
    val week = mutableWeek.asStateFlow()
    private val mutableRun = MutableStateFlow(IntervalsRunState())
    val state = mutableRun.asStateFlow()
    private var monday = thisMonday()
    private var fetchedAthlete: String? = null
    private var fetch: Job? = null
    private var ticker: Job? = null
    private var active: IntervalsRun? = null
    private var localDefaults: Pair<LocalIntervalPreset?, LocalIntervals>? = null
    private data class EndedActivity(val endedAt: Long, val result: RecordedIntervalsRun)
    private var endedActivity: EndedActivity? = null
    private var pendingSave: RecordedIntervalsRun? = null
    private var pendingStairUpload: String? = null
    private var stepmill = false
    private var heartRateSamples = emptyList<IntervalsHeartRateSample>()
    private data class RawTargetState(val step: Int, val warmingUp: Boolean, val paused: Boolean, val speedMps: Double?)
    private var lastRawTarget: RawTargetState? = null
    private var localTreadmillGrade: Double? = null
    private var targetOverrides = emptyMap<Int, String>()
    private val connection get() = repository.connection.value as? IntervalsConnectionState.Connected

    init {
        scope.launch {
            repository.connection.collectLatest { current ->
                val account = current as? IntervalsConnectionState.Connected
                if (account?.canReadCalendar == true) refresh() else {
                    fetch?.cancel()
                    fetchedAthlete = null
                    mutableWeek.value = IntervalsWeek()
                }
                refreshResults()
            }
        }
    }

    fun showWeek(offset: Int?) {
        monday = if (offset == null) thisMonday() else monday.plusWeeks(offset.toLong())
        refresh()
    }

    private fun refresh() {
        fetch?.cancel()
        val account = connection?.takeIf { it.canReadCalendar } ?: return
        val from = monday.toString()
        val through = monday.plusDays(6).toString()
        val existing = mutableWeek.value
        val entries = existing.entries.takeIf { existing.from == from && fetchedAthlete == account.athleteId }.orEmpty()
        fetchedAthlete = account.athleteId
        mutableWeek.value = IntervalsWeek(from, through, entries, loading = true)
        fetch = scope.launch {
            try {
                val items = withContext(Dispatchers.IO) { repository.loadWeek(from, through) }
                if (connection != account) return@launch
                mutableWeek.value = IntervalsWeek(
                    from, through,
                    items.filter { it.date in from..through }
                        .sortedWith(compareBy({ it.date }, { it.time }, { !it.planned }, { it.name })),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (connection != account) return@launch
                mutableWeek.value = IntervalsWeek(from, through, entries, error = error.localizedMessage ?: localized("주간 운동을 불러오지 못했습니다.", "Unable to load this week's workouts."))
            }
        }
    }

    fun start(workout: IntervalsCalendarEntry): String? {
        if (active != null || endedActivity != null || pendingSave != null || mutableRun.value.busy ||
            workout !in mutableWeek.value.entries || !workout.planned || !workout.isRun || workout.steps.isEmpty()
        ) return null
        val account = connection?.takeIf { it.canReadCalendar && it.athleteId == fetchedAthlete } ?: return null
        return startActivity(workout, account.athleteId, warmingUp = true)
    }

    fun lastLocalSpeed(): Double? = loadLocalSpeed()

    fun startLocalIntervals(plan: LocalIntervals, preset: LocalIntervalPreset?): String? {
        if (!plan.valid || active != null || endedActivity != null || pendingSave != null || state.value.busy) return null
        val steps = plan.steps()
        val workout = IntervalsCalendarEntry(
            id = "", date = LocalDate.now().toString(), time = "", name = "인터벌 ${plan.repeats} × ${intervalClock(plan.workSeconds)}",
            sport = "Run", planned = false, isRun = true, durationMs = steps.sumOf { it.durationMs ?: 0 },
            distanceM = null, steps = steps, localInterval = true,
        )
        val id = startActivity(workout, "", warmingUp = false, treadmillGradePct = plan.treadmillGradePct)
        localDefaults = preset to plan
        return id
    }

    fun setLocalIntervalGrade(runId: String, gradePct: Double) {
        val run = active ?: return
        if (run.id != runId || !run.workout.localInterval || gradePct !in LOCAL_TREADMILL_GRADE_RANGE ||
            gradePct == localTreadmillGrade
        ) return
        localTreadmillGrade = gradePct
        updateWorkoutGrade(runId, SystemClock.elapsedRealtime(), gradePct)
        publish(run)
    }

    fun startStairStepper(stepmillHeightM: Double?): Boolean {
        if (stepmillHeightM != null && stepmillHeightM !in 0.01..1.0) return false
        val title = if (stepmillHeightM == null) "계단 활동" else "스텝밀"
        if (active != null || endedActivity != null || pendingSave != null || state.value.busy) return false
        val workout = IntervalsCalendarEntry(
            id = "", date = LocalDate.now().toString(), time = "", name = title,
            sport = STAIR_STEPPER, planned = false, isRun = false, durationMs = null, distanceM = null,
            steps = listOf(IntervalsWorkoutStep(title)),
        )
        startActivity(workout, connection?.athleteId.orEmpty(), warmingUp = false, stepmillHeightM = stepmillHeightM)
        return true
    }

    private fun startActivity(
        workout: IntervalsCalendarEntry,
        athleteId: String,
        warmingUp: Boolean,
        stepmillHeightM: Double? = null,
        treadmillGradePct: Double? = null,
    ): String {
        val start = System.currentTimeMillis()
        val now = SystemClock.elapsedRealtime()
        val run = IntervalsRun("$start-${UUID.randomUUID()}", athleteId, workout, start, now, warmingUp = warmingUp)
        stepmill = stepmillHeightM != null
        if (workout.sport == STAIR_STEPPER) startStairElevation(run.id, workout.name, start, now, stepmillHeightM)
        localTreadmillGrade = treadmillGradePct
        if (workout.isRun) startWorkoutRaw(run.id, workout.name, start, now, workout.localInterval, treadmillGradePct)
        active = run
        heartRateSamples = emptyList()
        targetOverrides = emptyMap()
        lastRawTarget = null
        mutableRun.value = state.value.copy(completion = null, message = null)
        run.advance(now, reading(now, run.workout.sport, run.workout.localInterval))
        publish(run)
        ticker = scope.launch {
            while (active === run) {
                delay(200)
                update(run)
                if (run.finished) {
                    if (run.durationMs >= 1000) finish() else discard()
                    break
                }
                publish(run)
            }
        }
        return run.id
    }

    fun next() {
        val run = active ?: return
        if (run.warmingUp) {
            val now = SystemClock.elapsedRealtime()
            run.beginBlocks(now, System.currentTimeMillis(), reading(now, run.workout.sport, run.workout.localInterval))
            cue(false)
            publish(run)
            return
        }
        val previous = run.currentStepIndex
        update(run, announce = false)
        if (previous == run.currentStepIndex) run.next()
        if (run.finished) {
            if (run.durationMs >= 1000) finish() else discard()
        } else {
            cue(false)
            publish(run)
        }
    }

    fun overrideTarget(runId: String, step: Int, target: String) {
        val run = active ?: return
        if (run.id != runId || run.warmingUp || run.currentStepIndex != step) return
        update(run, announce = false)
        if (run.finished) {
            finish()
            return
        }
        if (run.currentStepIndex != step) {
            publish(run)
            return
        }
        targetOverrides = targetOverrides + (step to target)
        publish(run)
    }

    fun previous() {
        val run = active ?: return
        val previous = run.currentStepIndex
        if (previous == 0) return
        update(run, announce = false)
        if (run.finished) {
            finish()
        } else {
            if (previous == run.currentStepIndex) run.previous()
            cue(false)
            publish(run)
        }
    }

    fun finish() {
        val run = active ?: return
        val now = SystemClock.elapsedRealtime()
        run.advance(now, reading(now, run.workout.sport, run.workout.localInterval))
        if (run.durationMs < 1_000) {
            if (run.finished) discard() else publish(run)
            return
        }
        active = null
        ticker?.cancel()
        if (run.workout.localInterval) {
            localDefaults?.let { (preset, plan) ->
                saveLocalDefaults(preset, plan.copy(treadmillGradePct = localTreadmillGrade ?: plan.treadmillGradePct))
            }
            localDefaults = null
        }
        val awaitingChoice = run.workout.localInterval || run.workout.sport == STAIR_STEPPER
        if (awaitingChoice) {
            freezeWorkoutRaw(run.id)
        } else if (run.workout.isRun) {
            finishWorkoutRaw(run.id, now, true)
        }
        val result = run.finish().copy(elevation = stopStairElevation())
        if (awaitingChoice) endedActivity = EndedActivity(now, result)
        cue(true)
        mutableRun.value = state.value.copy(
            progress = null,
            completion = IntervalsRunCompletion(
                run.id, run.workout, run.durationMs, awaitingSaveChoice = awaitingChoice, targetOverrides = targetOverrides,
            ),
        )
        if (!awaitingChoice) {
            pendingSave = result
            retrySave()
        }
    }

    fun resolveActivitySave(save: Boolean, uploadAthleteId: String?) {
        val ended = endedActivity ?: return
        val completion = state.value.completion ?: return
        val account = uploadAthleteId?.takeIf { save && it == connection?.athleteId }
        endedActivity = null
        mutableRun.value = state.value.copy(completion = completion.copy(awaitingSaveChoice = false))
        if (completion.workout.sport == STAIR_STEPPER) {
            if (!save) {
                runOperation(localized("계단 활동을 삭제했습니다.", "Stair workout deleted."), completion.id) {
                    finishWorkoutRaw(completion.id, ended.endedAt, false).await()
                }
            } else {
                val result = ended.result
                pendingStairUpload = account?.takeIf { result.athleteId.isEmpty() || it == result.athleteId }
                savePendingResult(result) { finishWorkoutRaw(completion.id, ended.endedAt, true).await() }
            }
            return
        }
        val message = when {
            !save -> localized("인터벌 기록을 삭제했습니다.", "Interval workout deleted.")
            account != null -> localized("인터벌을 저장하고 Intervals.icu에 업로드했습니다.", "Interval workout saved and uploaded to Intervals.icu.")
            else -> localized("인터벌을 저장했습니다. 기록 → 운동 결과에서 확인하세요.", "Interval workout saved. See History → Activities.")
        }
        runOperation(message, completion.id, marksUploaded = account != null) {
            finishWorkoutRaw(completion.id, ended.endedAt, save).await()
            if (account != null) {
                try {
                    withContext(Dispatchers.IO) { store.save(ended.result.copy(athleteId = account)) }
                    uploadSaved(completion.id, account)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    throw IllegalStateException(
                        localized("원시 IMU는 저장했습니다. Intervals.icu 업로드 실패", "Raw IMU saved. Intervals.icu upload failed") +
                            " · " + (error.localizedMessage ?: localized("연결을 확인하세요.", "Check your connection.")),
                        error,
                    )
                }
            }
        }
    }

    fun discard() {
        val run = active ?: return
        if (run.workout.isRun || run.workout.sport == STAIR_STEPPER) finishWorkoutRaw(run.id, SystemClock.elapsedRealtime(), false)
        stopStairElevation()
        localDefaults = null
        active = null
        ticker?.cancel()
        mutableRun.value = state.value.copy(progress = null, message = null)
    }

    fun retrySave() {
        val result = pendingSave ?: return
        savePendingResult(result)
    }

    private fun savePendingResult(result: RecordedIntervalsRun, finalizeRaw: suspend () -> Unit = {}) {
        val stairAccount = pendingStairUpload
        val upload = result.workout.sport != STAIR_STEPPER || stairAccount != null
        val success = if (upload) localized("Intervals.icu에 업로드했습니다.", "Uploaded to Intervals.icu.") else localized("계단 활동을 저장했습니다.", "Stair workout saved.")
        runOperation(success, result.id, marksUploaded = upload) {
            finalizeRaw()
            pendingSave = result
            withContext(Dispatchers.IO) { store.save(result) }
            pendingSave = null
            pendingStairUpload = null
            if (stairAccount != null) {
                check(connection?.athleteId == stairAccount) { localized("Intervals.icu 계정 연결을 확인하세요.", "Check your Intervals.icu connection.") }
                uploadSaved(result.id, stairAccount)
            } else if (upload) uploadSaved(result.id)
        }
    }

    fun upload(id: String) {
        if (active != null || endedActivity != null || pendingSave != null) return
        runOperation(localized("Intervals.icu에 업로드했습니다.", "Uploaded to Intervals.icu."), id) { uploadSaved(id) }
    }

    private suspend fun uploadSaved(id: String, athlete: String = connection?.athleteId
        ?: error(localized("Intervals.icu 업로드는 로그인 후 사용할 수 있습니다.", "Sign in to upload to Intervals.icu."))) {
        withContext(Dispatchers.IO) {
            store.upload(id, athlete) { dir, result -> repository.uploadWorkout(dir, result.name, athlete, result.workoutId, result.sport) }
        }
        refresh()
    }

    private fun runOperation(success: String, id: String, marksUploaded: Boolean = true, action: suspend () -> Unit) {
        if (state.value.busy) return
        mutableRun.value = state.value.copy(
            busy = true,
            message = null,
            completion = state.value.completion?.let { if (it.id == id) it.copy(error = null) else it },
        )
        scope.launch {
            try {
                action()
                mutableRun.value = state.value.copy(
                    message = success,
                    completion = state.value.completion?.let { if (it.id == id) it.copy(uploaded = marksUploaded) else it },
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val message = error.localizedMessage ?: localized("작업을 완료하지 못했습니다.", "Unable to complete the operation.")
                mutableRun.value = state.value.copy(
                    message = message,
                    completion = state.value.completion?.let { if (it.id == id) it.copy(error = message) else it },
                )
            } finally {
                if (pendingSave == null) pendingStairUpload = null
                mutableRun.value = state.value.copy(busy = false, retrySave = pendingSave != null)
            }
            refreshResults()
        }
    }

    private suspend fun refreshResults() {
        val athlete = connection?.athleteId
        val results = withContext(Dispatchers.IO) { store.list(athlete) }
        if (athlete == connection?.athleteId) mutableRun.value = state.value.copy(results = results)
    }

    private fun reading(now: Long, sport: String, localInterval: Boolean): RunReading {
        val live = live()
        val recentImu = live.imuReceivedAtMs?.let { now - it in 0..1_000 } == true
        val bpm = heart()?.takeIf { now - it.elapsedMs in 0..HeartRateHistory.STALE_MS }
            ?.bpm?.takeIf { it in 1..254 }
        if (sport == STAIR_STEPPER) {
            val acceptedDirection = stairMeasurement()?.takeIf { now - it.measuredAtMs in 0..1_000 }?.motion
            val direction = if (recentImu) when (acceptedDirection ?: motion()?.takeUnless { stepmill }) {
                MotionLabel.StairsUp -> 1
                MotionLabel.StairsDown -> 2
                else -> null
            } else null
            return RunReading(heartRate = bpm, stairDirection = direction)
        }
        fun Double?.valid(range: ClosedFloatingPointRange<Double>) = this?.takeIf { it in range }
        val hasEstimate = recentImu && live.mlTemporalSeconds == 8
        return RunReading(
            n27aMps = null,
            speedMps = live.mlMps.takeIf { hasEstimate }.valid(0.0..65.0),
            gradePct = live.mlGradePct.takeIf { hasEstimate }.valid(-327.0..327.0),
            cadenceRpm = live.mlCadenceRpm.takeIf { recentImu }.valid(0.0..254.0),
            heartRate = bpm,
        )
    }

    private fun update(run: IntervalsRun, announce: Boolean = true) {
        val now = SystemClock.elapsedRealtime()
        val previous = run.currentStepIndex
        run.advance(now, reading(now, run.workout.sport, run.workout.localInterval))
        if (announce && !run.finished && run.currentStepIndex != previous) cue(false)
    }

    private fun publish(run: IntervalsRun) {
        heart()?.let { reading ->
            val bpm = reading.bpm
            if (bpm != null && reading.timestampMs != heartRateSamples.lastOrNull()?.timestampMs) {
                val oldest = reading.timestampMs - 5 * 60_000L
                heartRateSamples = heartRateSamples.dropWhile { it.timestampMs < oldest } +
                    IntervalsHeartRateSample(reading.timestampMs, bpm)
            }
        }
        val progress = run.progress()
        if (run.workout.isRun) {
            val step = run.workout.steps.getOrNull(run.currentStepIndex)
            val target = if (!run.warmingUp && !progress.paused && step != null) {
                workoutTargetSpeedMps(targetOverrides[run.currentStepIndex] ?: step.target)
            } else null
            val targetState = RawTargetState(run.currentStepIndex, run.warmingUp, progress.paused, target)
            if (targetState != lastRawTarget) {
                lastRawTarget = targetState
                updateWorkoutTarget(run.id, SystemClock.elapsedRealtime(), target)
            }
        }
        val elevation = stairElevation()
        val now = SystemClock.elapsedRealtime()
        val stairMotion = if (run.workout.sport == STAIR_STEPPER &&
            live().imuReceivedAtMs?.let { now - it in 0..1_000 } == true
        ) motion()?.takeIf { it == MotionLabel.StairsUp || it == MotionLabel.StairsDown } else null
        val measurement = stairMeasurement()?.takeIf {
            (stairMotion == null || stairMotion == it.motion || stepmill) && now - it.measuredAtMs in 0..3_500
        }
        mutableRun.value = state.value.copy(progress = progress.copy(
            heartRateSamples = heartRateSamples,
            targetOverrides = targetOverrides,
            latestStepHeightM = measurement?.stepHeightM,
            stairCadenceSpm = measurement?.cadenceSpm,
            stairMotionTitle = (measurement?.motion ?: stairMotion)?.title,
            treadmillSettingGradePct = localTreadmillGrade,
            ascentM = elevation?.ascentM,
            descentM = elevation?.descentM,
            climbedSteps = elevation?.climbedSteps,
            descendedSteps = elevation?.descendedSteps,
            stepmillHeightM = elevation?.stepmillHeightM,
        ))
    }

    private fun thisMonday() = LocalDate.now().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
}
