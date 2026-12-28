package com.openrunpod.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun App(
    vm: MainViewModel,
    intervalsNavigationRequest: Int,
    localIntervalNavigationRequest: Int,
) {
    ActivitySaveDialog(vm)
    val program by vm.programProgress.collectAsStateWithLifecycle()
    val openProgram = rememberTreadmillProgramLauncher()
    LaunchedEffect(program != null) {
        if (program != null) openProgram()
    }
    val pod by vm.podConnection.collectAsStateWithLifecycle()
    var requestedTab by rememberSaveable { mutableIntStateOf(MainTab.initial(pod.connected).ordinal) }
    var learningTab by rememberSaveable { mutableIntStateOf(LearningTab.Models.ordinal) }
    var measurementTab by rememberSaveable { mutableIntStateOf(MeasurementTab.Intervals.ordinal) }
    var historyTab by rememberSaveable { mutableIntStateOf(HistoryTab.Activities.ordinal) }
    var deviceTab by rememberSaveable { mutableIntStateOf(DeviceTab.Connections.ordinal) }
    var showConnection by rememberSaveable { mutableStateOf(false) }
    val selected = MainTab.entries.getOrElse(requestedTab) { MainTab.Workout }
    val screens = rememberSaveableStateHolder()

    fun openIntervalsConnection() {
        showConnection = true
    }

    LaunchedEffect(intervalsNavigationRequest) {
        if (intervalsNavigationRequest > 0) {
            historyTab = HistoryTab.Activities.ordinal
            requestedTab = MainTab.History.ordinal
        }
    }

    if (showConnection) {
        AlertDialog(
            onDismissRequest = { showConnection = false },
            title = { Text(localized("Intervals.icu 로그인", "Sign in to Intervals.icu")) },
            text = { IntervalsConnectionSection(vm, busy = false) },
            confirmButton = { TextButton(onClick = { showConnection = false }) { Text(localized("닫기", "Close")) } },
        )
    }

    if (!showConnection) ProgramUploadDialog(vm, ::openIntervalsConnection) {
        historyTab = HistoryTab.Training.ordinal
        requestedTab = MainTab.History.ordinal
    }

    LaunchedEffect(localIntervalNavigationRequest) {
        if (localIntervalNavigationRequest > 0) {
            measurementTab = MeasurementTab.Intervals.ordinal
            requestedTab = MainTab.Workout.ordinal
        }
    }

    Scaffold { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            TabRow(selectedTabIndex = selected.ordinal) {
                MainTab.entries.forEach { tab ->
                    Tab(
                        selected = tab == selected,
                        modifier = Modifier.height(48.dp),
                        onClick = {
                            requestedTab = tab.ordinal
                        },
                    ) {
                        Text(tab.label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
                    }
                }
            }
            Box(Modifier.weight(1f)) {
                screens.SaveableStateProvider(selected.name) {
                    when (selected) {
                        MainTab.Live -> LiveScreen(vm) {
                            deviceTab = DeviceTab.Connections.ordinal
                            requestedTab = MainTab.Devices.ordinal
                        }
                        MainTab.Training -> LearningScreen(vm, pod.connected, learningTab) { learningTab = it }
                        MainTab.Workout -> MeasurementScreen(
                            vm,
                            MeasurementTab.entries.getOrElse(measurementTab) { MeasurementTab.Intervals },
                            onSelect = { measurementTab = it },
                            onOpenIntervalsConnection = ::openIntervalsConnection,
                        )
                        MainTab.History -> {
                            val tab = HistoryTab.entries.getOrElse(historyTab) { HistoryTab.Activities }
                            TabbedScaffold(HistoryTab.entries.map { it.label }, tab.ordinal, { historyTab = it }, tab.name) {
                                RecordsScreen(
                                    vm,
                                    isMlTraining = tab == HistoryTab.Training,
                                    onOpenIntervalsConnection = ::openIntervalsConnection,
                                )
                            }
                        }
                        MainTab.Devices -> {
                            val tab = DeviceTab.entries.getOrElse(deviceTab) { DeviceTab.Connections }
                            TabbedScaffold(DeviceTab.entries.map { it.label }, tab.ordinal, { deviceTab = it }, tab.name) {
                                when (tab) {
                                    DeviceTab.Connections -> RunPodScreen(vm)
                                    DeviceTab.Level -> LevelScreen()
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProgramUploadDialog(vm: MainViewModel, onLogin: () -> Unit, onShowRecords: () -> Unit) {
    val pending by vm.programUpload.collectAsStateWithLifecycle()
    val progress by vm.programProgress.collectAsStateWithLifecycle()
    val connection by vm.intervalsConnection.collectAsStateWithLifecycle()
    val id = pending ?: return
    if (progress != null) return
    val connected = connection is com.openrunpod.data.IntervalsConnectionState.Connected
    AlertDialog(
        onDismissRequest = { vm.dismissProgramUpload(id) },
        title = { Text(localized("트레드밀 프로그램 저장 완료", "Treadmill program saved")) },
        text = { Text(localized("전체 운동 기록을 Intervals.icu에 업로드할까요?", "Upload the full workout to Intervals.icu?")) },
        confirmButton = {
            TextButton(onClick = {
                if (connected) {
                    vm.uploadSession(id)
                    vm.dismissProgramUpload(id)
                    onShowRecords()
                } else {
                    onLogin()
                }
            }) { Text(if (connected) localized("업로드", "Upload") else localized("로그인", "Sign in")) }
        },
        dismissButton = { TextButton(onClick = { vm.dismissProgramUpload(id) }) { Text(localized("나중에", "Later")) } },
    )
}
