package com.openrunpod.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModelProvider
import com.openrunpod.OpenRunPodApp
import com.openrunpod.intervals.overlay.RunningWorkoutOverlayService
import com.openrunpod.intervals.ui.IntervalsGymTheme
import com.openrunpod.intervals.ui.RunningWorkoutScreen
import com.openrunpod.intervals.ui.LocalWorkoutActivityScreen
import com.openrunpod.intervals.ui.ProgramWorkoutActivityScreen

class StairWorkoutActivity : RunningWorkoutActivity()

open class RunningWorkoutActivity : ComponentActivity() {
    private var permissionRequested = false
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        permissionRequested = savedInstanceState?.getBoolean(OVERLAY_PERMISSION_REQUESTED) ?: false
        val runId = intent.getStringExtra(RUN_ID) ?: run {
            finish()
            return
        }
        val graph = (application as OpenRunPodApp).graph
        val vm = ViewModelProvider(this, graph.mainViewModelFactory)[MainViewModel::class.java]
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val local = graph.intervalsTraining.state.value.let { state ->
            state.progress?.takeIf { it.runId == runId }?.workout?.localInterval == true ||
                state.completion?.takeIf { it.id == runId }?.workout?.localInterval == true
        }
        setContent {
            IntervalsGymTheme {
                when {
                    runId == PROGRAM_RUN_ID -> ProgramWorkoutActivityScreen(vm, onClose = ::finish)
                    this@RunningWorkoutActivity is StairWorkoutActivity -> StairWorkoutScreen(vm, runId, ::finish)
                    local -> LocalWorkoutActivityScreen(vm, runId, onClose = ::finish)
                    else -> RunningWorkoutScreen(vm, runId, onClose = ::finish)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val previousId = this.intent.getStringExtra(RUN_ID)
        setIntent(intent)
        if (intent.getStringExtra(RUN_ID) != previousId) recreate()
    }

    override fun onPostResume() {
        super.onPostResume()
        val id = intent.getStringExtra(RUN_ID) ?: return
        val training = (application as OpenRunPodApp).graph.intervalsTraining
        val progress = training.state.value.progress?.takeIf { it.runId == id } ?: return
        RunningWorkoutOverlayService.start(this, id)
        if (!progress.workout.localInterval && !permissionRequested && !Settings.canDrawOverlays(this)) {
            permissionRequested = true
            requestRunningOverlayPermission(this)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(OVERLAY_PERMISSION_REQUESTED, permissionRequested)
        super.onSaveInstanceState(outState)
    }

    internal companion object {
        const val RUN_ID = "com.openrunpod.extra.INTERVALS_RUN_ID"
        private const val PROGRAM_RUN_ID = "treadmill-program"
        private const val OVERLAY_PERMISSION_REQUESTED = "overlay_permission_requested"

        fun openProgramIntent(context: Context) = openIntent(context, PROGRAM_RUN_ID)

        fun openIntent(context: Context, runId: String): Intent {
            val state = (context.applicationContext as OpenRunPodApp).graph.intervalsTraining.state.value
            val workout = state.progress?.takeIf { it.runId == runId }?.workout
                ?: state.completion?.takeIf { it.id == runId }?.workout
            val activity = if (workout?.sport == com.openrunpod.data.STAIR_STEPPER) {
                StairWorkoutActivity::class.java
            } else RunningWorkoutActivity::class.java
            return Intent(context, activity).putExtra(RUN_ID, runId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
    }
}


internal fun requestRunningOverlayPermission(context: Context) {
    val permission = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
    runCatching { context.startActivity(permission) }
}
