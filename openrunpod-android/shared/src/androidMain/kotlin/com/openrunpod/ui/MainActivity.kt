package com.openrunpod.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModelProvider
import com.openrunpod.OpenRunPodApp

class MainActivity : ComponentActivity() {
    private val mainViewModel: MainViewModel by lazy {
        ViewModelProvider(this, (application as OpenRunPodApp).graph.mainViewModelFactory)[MainViewModel::class.java]
    }

    private var intervalsNavigationRequest by mutableIntStateOf(0)
    private var localIntervalNavigationRequest by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Keep the screen awake for treadmill use. The service handles background processing.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (savedInstanceState == null && mainViewModel.handleIntervalsCallback(intent.dataString)) {
            intervalsNavigationRequest++
        }
        if (savedInstanceState == null && intent.action == OPEN_LOCAL_INTERVAL) localIntervalNavigationRequest++
        setContent {
            MaterialTheme(colorScheme = OpenRunPodColors) {
                App(mainViewModel, intervalsNavigationRequest, localIntervalNavigationRequest)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (mainViewModel.handleIntervalsCallback(intent.dataString)) intervalsNavigationRequest++
        if (intent.action == OPEN_LOCAL_INTERVAL) localIntervalNavigationRequest++
    }

    internal companion object {
        private const val OPEN_LOCAL_INTERVAL = "com.openrunpod.OPEN_LOCAL_INTERVAL"

        fun openLocalIntervalIntent(context: Context) =
            Intent(context, MainActivity::class.java).setAction(OPEN_LOCAL_INTERVAL)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
}
