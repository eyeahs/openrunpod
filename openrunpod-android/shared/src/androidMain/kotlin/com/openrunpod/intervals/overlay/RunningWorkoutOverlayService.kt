package com.openrunpod.intervals.overlay

import com.openrunpod.intervals.workoutDisplayName
import com.openrunpod.ui.localized
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.openrunpod.OpenRunPodApp
import com.openrunpod.data.IntervalsCalendarEntry
import com.openrunpod.data.IntervalsRunProgress
import com.openrunpod.data.STAIR_STEPPER
import com.openrunpod.platform.formatUs
import com.openrunpod.intervals.ui.RoutineBlock
import com.openrunpod.intervals.ui.formatClock
import com.openrunpod.intervals.ui.formatKmh
import com.openrunpod.intervals.ui.graphTargetSpeedKmh
import com.openrunpod.intervals.ui.runningInclineText
import com.openrunpod.intervals.ui.runningRepeatProgressText
import com.openrunpod.intervals.ui.workoutGraphBlocks
import com.openrunpod.ui.RunningWorkoutActivity
import com.openrunpod.ui.distanceText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Interval timing and button actions use the same running session as the Activity. */
class RunningWorkoutOverlayService : Service(), DefaultLifecycleObserver {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val training get() = (application as OpenRunPodApp).graph.intervalsTraining
    private val lifecycle get() = ProcessLifecycleOwner.get().lifecycle
    private var runId: String? = null
    private var localInterval = false
    private var lastNotification: NotificationState? = null
    private var popup: RunningWorkoutOverlay? = null
    private var displayed: RunningOverlayContent? = null
    private var cachedWorkout: IntervalsCalendarEntry? = null
    private var cachedBlocks = emptyList<RoutineBlock>()

    override fun onCreate() {
        super<Service>.onCreate()
        lifecycle.addObserver(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val requestedId = intent?.getStringExtra(RunningWorkoutActivity.RUN_ID)
        if (requestedId != null && requestedId == runId) {
            render(training.state.value.progress)
            return START_NOT_STICKY
        }
        val progress = training.state.value.progress?.takeIf { it.runId == requestedId }
        if (requestedId == null || progress == null || runId != null) {
            if (runId == null) stopSelf(startId)
            return START_NOT_STICKY
        }

        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL, localized("러닝 운동 진행", "Running workout"), NotificationManager.IMPORTANCE_LOW)
        channel.setShowBadge(false)
        manager.createNotificationChannel(channel)
        runId = requestedId
        localInterval = progress.workout.localInterval
        val initial = status(progress, content(progress))
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIFICATION, notification(requestedId, initial), type)
        lastNotification = initial
        scope.launch { training.state.collect { render(it.progress) } }
        return START_NOT_STICKY
    }

    override fun onStart(owner: LifecycleOwner) {
        popup?.hide()
    }

    override fun onStop(owner: LifecycleOwner) {
        render(training.state.value.progress)
    }

    override fun onDestroy() {
        lifecycle.removeObserver(this)
        scope.cancel()
        popup?.hide()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super<Service>.onDestroy()
    }

    private fun render(progress: IntervalsRunProgress?) {
        val id = runId ?: return
        if (progress == null || progress.runId != id) {
            displayed = null
            popup?.hide()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val content = content(progress)
        val currentNotification = status(progress, content)
        if (lastNotification != currentNotification) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(id, currentNotification))
            lastNotification = currentNotification
        }
        if (localInterval || lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) || !Settings.canDrawOverlays(this)) {
            displayed = null
            popup?.hide()
            return
        }
        displayed = content
        val floating = popup ?: RunningWorkoutOverlay(
            this,
            onOpen = { openWorkout(id) },
            onAction = ::handlePrimaryAction,
        ).also { popup = it }
        floating.show(content)
    }

    private fun handlePrimaryAction() {
        val overlay = displayed ?: return
        val progress = training.state.value.progress ?: return
        if (overlay.runId != progress.runId || overlay.stepIndex != progress.stepIndex ||
            overlay.warmup != (progress.warmupElapsedMs != null)
        ) return
        if (progress.workout.sport == STAIR_STEPPER) {
            openWorkout(overlay.runId)
            return
        }
        if (overlay.lastBlock) openWorkout(overlay.runId)
        training.next()
    }

    private fun openWorkout(id: String) {
        runCatching { startActivity(workoutIntent(id)) }
            .onFailure { Log.w(TAG, "Unable to open running workout", it) }
    }

    private fun workoutIntent(id: String) = RunningWorkoutActivity.openIntent(this, id)

    private fun content(progress: IntervalsRunProgress): RunningOverlayContent {
        if (cachedWorkout != progress.workout) {
            cachedWorkout = progress.workout
            cachedBlocks = progress.workout.workoutGraphBlocks()
        }
        val base = cachedBlocks.getOrNull(progress.stepIndex)
        val override = progress.targetOverrides[progress.stepIndex]
        val block = if (override == null) base else base?.copy(targetText = override)
        return runningOverlayContent(progress, block)
    }

    private fun status(progress: IntervalsRunProgress, content: RunningOverlayContent): NotificationState {
        val phase = if (progress.workout.sport == STAIR_STEPPER) "" else if (content.warmup) localized("웜업", "Warm-up") else localized("구간", "Block") + " ${content.stepIndex + 1}/${progress.workout.steps.size}"
        return NotificationState(
            workoutDisplayName(progress.workout.name),
            listOf(phase, content.timeText, content.details.replace("\n", " · ")).filter(String::isNotBlank).joinToString(" · "),
        )
    }

    private fun notification(id: String, state: NotificationState): Notification {
        val open = PendingIntent.getActivity(
            this, NOTIFICATION, workoutIntent(id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(state.title)
            .setContentText(state.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(state.text))
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()
    }

    private data class NotificationState(val title: String, val text: String)

    internal companion object {
        private const val TAG = "RunningWorkoutOverlay"
        private const val CHANNEL = "running_workout_status"
        private const val NOTIFICATION = 44

        fun start(context: Context, runId: String) {
            val intent = Intent(context, RunningWorkoutOverlayService::class.java).putExtra(RunningWorkoutActivity.RUN_ID, runId)
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { Log.w(TAG, "Unable to start running workout overlay", it) }
        }
    }
}

internal data class RunningOverlayContent(
    val runId: String,
    val stepIndex: Int,
    val warmup: Boolean,
    val lastBlock: Boolean,
    val timeText: String,
    val details: String,
    val action: String,
    val urgent: Boolean,
)

internal fun runningOverlayContent(progress: IntervalsRunProgress, block: RoutineBlock?): RunningOverlayContent {
    if (progress.workout.sport == STAIR_STEPPER) {
        return RunningOverlayContent(
            progress.runId, progress.stepIndex, false, false,
            formatClock((progress.elapsedMs / 1000).toInt()),
            listOfNotNull(
                localized("오른 계단 약 ${progress.climbedSteps ?: 0}칸", "About ${progress.climbedSteps ?: 0} steps climbed"),
                progress.ascentM?.let { formatUs(localized("상승 %.1f m", "Ascent %.1f m"), it) },
                progress.heartRate?.let { localized("심박 $it bpm", "HR $it bpm") },
            ).joinToString("\n"),
            action = localized("열기", "Open"), urgent = false,
        )
    }
    val warmup = progress.warmupElapsedMs != null
    val step = progress.workout.steps.getOrNull(progress.stepIndex)
    val last = !warmup && progress.stepIndex == progress.workout.steps.lastIndex
    val remainingSeconds = step?.durationMs?.let { ((it - progress.stepElapsedMs + 999) / 1_000).coerceAtLeast(0).toInt() }
    val time = when {
        warmup -> formatClock(((progress.warmupElapsedMs ?: 0) / 1_000).toInt())
        step?.distanceM != null -> distanceText((step.distanceM - progress.stepDistanceM).coerceAtLeast(0.0))
        remainingSeconds != null -> formatClock(remainingSeconds)
        else -> ""
    }
    val liveSpeed = progress.speedMps?.takeIf { it.isFinite() && it >= 0 }
        ?.let { localized("풋팟 속도 ${formatKmh((it * 3.6).toFloat())}", "Pod speed ${formatKmh((it * 3.6).toFloat())}") }
    val n27aSpeed = progress.n27aMps?.let { "N27A ${formatKmh((it * 3.6).toFloat())}" }
    val details = if (warmup) listOfNotNull(localized("웜업", "Warm-up"), liveSpeed, n27aSpeed).joinToString("\n") else listOfNotNull(
        if (progress.workout.localInterval) step?.title?.let(::workoutDisplayName) else block?.runningRepeatProgressText(),
        block?.graphTargetSpeedKmh()?.let { localized("목표 속도 ${formatKmh(it)}", "Target speed ${formatKmh(it)}") },
        liveSpeed,
        n27aSpeed,
        block?.runningInclineText()?.takeIf(String::isNotBlank)?.let { localized("경사도 $it", "Grade $it") },
        progress.heartRate?.takeIf { it > 0 }?.let { localized("심박 $it bpm", "HR $it bpm") },
    ).joinToString("\n")
    return RunningOverlayContent(
        progress.runId, progress.stepIndex, warmup, last, time, details,
        action = when {
            warmup -> localized("웜업 건너뛰기", "Skip warm-up")
            last -> if (progress.workout.localInterval) localized("종료", "Finish") else localized("저장", "Save")
            else -> localized("구간 건너뛰기", "Skip block")
        },
        urgent = !warmup && step?.distanceM == null && remainingSeconds != null && remainingSeconds in 1..5,
    )
}
