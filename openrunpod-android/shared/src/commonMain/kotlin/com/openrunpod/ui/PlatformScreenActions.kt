package com.openrunpod.ui

import androidx.compose.runtime.Composable
import com.openrunpod.algo.LevelFace
import com.openrunpod.algo.LevelZero
import com.openrunpod.data.IntervalsCalendarEntry
import com.openrunpod.data.IntervalsRunResult
import com.openrunpod.data.IntervalsWeek

@Composable
internal fun rememberPodConnectAction(vm: MainViewModel): () -> Unit {
    val requestNotifications = rememberNotificationPermissionRequest()
    return rememberBluetoothPermissionRequest { granted ->
        if (granted) {
            vm.connect()
            requestNotifications()
        }
    }
}

@Composable
internal expect fun rememberBluetoothPermissionRequest(onResult: (Boolean) -> Unit): () -> Unit

@Composable
internal expect fun rememberNotificationPermissionRequest(): () -> Unit

@Composable
internal expect fun rememberFitExportAction(vm: MainViewModel): (String, String) -> Unit

internal interface PhoneLevelSettings {
    fun load(): Map<LevelFace, LevelZero>
    fun save(face: LevelFace, zero: LevelZero)
    fun clear(face: LevelFace)
}

@Composable
internal expect fun rememberPhoneLevelSettings(): PhoneLevelSettings

@Composable
internal expect fun phoneDisplayRotation(): Int

@Composable
internal expect fun BindPhoneMotion(
    active: Boolean,
    onStart: (Boolean) -> Unit,
    onSample: (x: Double, y: Double, z: Double, timeMs: Long) -> Unit,
    onStop: () -> Unit,
)

@Composable
internal expect fun ScreenBackHandler(onBack: () -> Unit)

@Composable
internal expect fun rememberRunningWorkoutLauncher(): (String) -> Unit

@Composable
internal expect fun rememberTreadmillProgramLauncher(): () -> Unit

@Composable
internal expect fun IntervalsWeeklyCalendar(
    week: IntervalsWeek,
    canRead: Boolean,
    saved: List<IntervalsRunResult>,
    onWeek: (Int?) -> Unit,
    onSelectRun: (String) -> Unit,
    onSelectResult: (String) -> Unit,
    header: @Composable () -> Unit,
)

@Composable
internal expect fun IntervalsWorkoutPreviewGraph(entry: IntervalsCalendarEntry)
