package com.openrunpod.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.compose.ui.unit.dp
import com.openrunpod.data.IntervalsCalendarEntry
import com.openrunpod.data.IntervalsRunResult
import com.openrunpod.data.IntervalsWeek
import com.openrunpod.intervals.ui.WeeklyTrainingCalendar
import com.openrunpod.intervals.ui.WeeklyWorkoutGraph

private val BLE_PERMISSIONS = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)

@Composable
internal actual fun rememberBluetoothPermissionRequest(onResult: (Boolean) -> Unit): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        onResult(BLE_PERMISSIONS.all { result[it] == true })
    }
    return {
        if (BLE_PERMISSIONS.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }) {
            onResult(true)
        } else {
            launcher.launch(BLE_PERMISSIONS)
        }
    }
}

@Composable
internal actual fun rememberNotificationPermissionRequest(): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    return {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

@Composable
internal actual fun rememberFitExportAction(vm: MainViewModel): (String, String) -> Unit {
    val resolver = LocalContext.current.applicationContext.contentResolver
    var exportId by rememberSaveable { mutableStateOf<String?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.ant.fit")) { uri ->
        val id = exportId
        exportId = null
        if (uri != null && id != null) vm.saveFit(id) { resolver.openOutputStream(uri) }
    }
    return { id, filename ->
        exportId = id
        launcher.launch(filename)
    }
}

@Composable
internal actual fun ScreenBackHandler(onBack: () -> Unit) = BackHandler(onBack = onBack)

@Composable
internal actual fun rememberRunningWorkoutLauncher(): (String) -> Unit {
    val context = LocalContext.current
    return { id ->
        context.startActivity(RunningWorkoutActivity.openIntent(context, id))
    }
}

@Composable
internal actual fun IntervalsWeeklyCalendar(
    week: IntervalsWeek,
    canRead: Boolean,
    saved: List<IntervalsRunResult>,
    onWeek: (Int?) -> Unit,
    onSelectRun: (String) -> Unit,
    onSelectResult: (String) -> Unit,
    header: @Composable () -> Unit,
) = WeeklyTrainingCalendar(week, canRead, saved, onWeek, onSelectRun, onSelectResult, header)

@Composable
internal actual fun IntervalsWorkoutPreviewGraph(entry: IntervalsCalendarEntry) {
    WeeklyWorkoutGraph(entry, 150.dp, topPadding = 8.dp)
}


@Composable
internal actual fun rememberTreadmillProgramLauncher(): () -> Unit {
    val context = LocalContext.current
    return { context.startActivity(RunningWorkoutActivity.openProgramIntent(context)) }
}
