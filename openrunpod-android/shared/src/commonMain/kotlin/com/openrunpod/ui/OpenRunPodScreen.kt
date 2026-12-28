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
    var requestedTab by rememberSaveable { mutableIntStateOf(MainTab.RunPod.ordinal) }
    var learningTab by rememberSaveable { mutableIntStateOf(LearningTab.Treadmill.ordinal) }
    var measurementTab by rememberSaveable { mutableIntStateOf(MeasurementTab.Intervals.ordinal) }
    var mlTab by rememberSaveable { mutableIntStateOf(MlTab.Models.ordinal) }
    var showConnection by rememberSaveable { mutableStateOf(false) }
    val selected = MainTab.entries.getOrElse(requestedTab) { MainTab.Measurement }
    val screens = rememberSaveableStateHolder()

    fun openIntervalsConnection() {
        showConnection = true
    }

    LaunchedEffect(intervalsNavigationRequest) {
        if (intervalsNavigationRequest > 0) {
            measurementTab = MeasurementTab.Records.ordinal
            requestedTab = MainTab.Measurement.ordinal
        }
    }

    if (showConnection) {
        AlertDialog(
            onDismissRequest = { showConnection = false },
            title = { Text("Intervals.icu 로그인") },
            text = { IntervalsConnectionSection(vm, busy = false) },
            confirmButton = { TextButton(onClick = { showConnection = false }) { Text("닫기") } },
        )
    }

    if (!showConnection) ProgramUploadDialog(vm, ::openIntervalsConnection) {
        learningTab = LearningTab.Records.ordinal
        requestedTab = MainTab.Training.ordinal
    }

    LaunchedEffect(localIntervalNavigationRequest) {
        if (localIntervalNavigationRequest > 0) {
            measurementTab = MeasurementTab.Intervals.ordinal
            requestedTab = MainTab.Measurement.ordinal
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
                        MainTab.RunPod -> RunPodScreen(vm)
                        MainTab.Training -> LearningScreen(vm, pod.connected, ::openIntervalsConnection, learningTab) { learningTab = it }
                        MainTab.Measurement -> MeasurementScreen(
                            vm,
                            MeasurementTab.entries.getOrElse(measurementTab) { MeasurementTab.Records },
                            onSelect = { measurementTab = it },
                            onOpenIntervalsConnection = ::openIntervalsConnection,
                        )
                        MainTab.Ml -> MlScreen(vm, pod.connected, mlTab) { mlTab = it }
                        MainTab.Other -> LevelScreen()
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
        title = { Text("트레드밀 프로그램 저장 완료") },
        text = { Text("전체 운동 기록을 Intervals.icu에 업로드할까요?") },
        confirmButton = {
            TextButton(onClick = {
                if (connected) {
                    vm.uploadSession(id)
                    vm.dismissProgramUpload(id)
                    onShowRecords()
                } else {
                    onLogin()
                }
            }) { Text(if (connected) "업로드" else "로그인") }
        },
        dismissButton = { TextButton(onClick = { vm.dismissProgramUpload(id) }) { Text("나중에") } },
    )
}
