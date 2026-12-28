package com.openrunpod.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

internal enum class MainTab(val label: String) {
    RunPod("Devices"),
    Training("ML학습"),
    Measurement("활동"),
    Ml("ML"),
    Other("기타"),
}

internal enum class LearningTab(val label: String, private val requiresPod: Boolean = true) {
    Treadmill("트레드밀 런닝 학습"),
    Walking("트레드밀 걷기 학습"),
    Records("기록", requiresPod = false);

    fun canOpen(podConnected: Boolean): Boolean = !requiresPod || podConnected
}

internal enum class MeasurementTab(val label: String) {
    Intervals("인터벌"),
    Stairs("계단 활동"),
    Records("기록결과"),
}

internal enum class MlTab(val label: String) {
    Models("ML"),
    Live("실시간 모니터링");

    fun canOpen(podConnected: Boolean): Boolean = this == Models || podConnected
}

@Composable
internal fun SecondaryTabs(
    labels: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    canOpen: (Int) -> Boolean = { true },
) {
    TabRow(
        selectedTabIndex = selected,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        labels.forEachIndexed { index, label ->
            val enabled = canOpen(index)
            Tab(
                selected = index == selected,
                onClick = { onSelect(index) },
                enabled = enabled,
                modifier = if (enabled) Modifier else Modifier.semantics { stateDescription = "포드 연결 필요" },
                text = { Text(label) },
            )
        }
    }
}

@Composable
internal fun TabbedScaffold(
    labels: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    key: String,
    canOpen: (Int) -> Boolean = { true },
    content: @Composable () -> Unit,
) {
    val pages = rememberSaveableStateHolder()
    Column(Modifier.fillMaxSize()) {
        SecondaryTabs(labels, selected, onSelect, canOpen)
        Box(Modifier.weight(1f)) {
            pages.SaveableStateProvider(key) { content() }
        }
    }
}

@Composable
internal fun MeasurementScreen(
    vm: MainViewModel,
    tab: MeasurementTab,
    onSelect: (Int) -> Unit,
    onOpenIntervalsConnection: () -> Unit,
) {
    TabbedScaffold(
        labels = MeasurementTab.entries.map { it.label },
        selected = tab.ordinal,
        onSelect = onSelect,
        key = tab.name,
    ) {
        when (tab) {
            MeasurementTab.Intervals -> LocalIntervalsScreen(vm)
            MeasurementTab.Stairs -> StairActivityScreen(vm, onOpenIntervalsConnection)
            MeasurementTab.Records -> RecordsScreen(vm, onOpenIntervalsConnection = onOpenIntervalsConnection)
        }
    }
}

@Composable
internal fun MlScreen(
    vm: MainViewModel,
    podConnected: Boolean,
    requestedTab: Int,
    onSelect: (Int) -> Unit,
) {
    val tab = MlTab.entries.getOrNull(requestedTab)?.takeIf { it.canOpen(podConnected) } ?: MlTab.Models
    LaunchedEffect(tab, requestedTab) {
        if (requestedTab != tab.ordinal) onSelect(tab.ordinal)
    }
    TabbedScaffold(
        labels = MlTab.entries.map { it.label },
        selected = tab.ordinal,
        onSelect = onSelect,
        key = tab.name,
        canOpen = { MlTab.entries[it].canOpen(podConnected) },
    ) {
        when (tab) {
            MlTab.Models -> MlModelsScreen(vm)
            MlTab.Live -> LiveScreen(vm)
        }
    }
}

@Composable
internal fun LearningScreen(
    vm: MainViewModel,
    podConnected: Boolean,
    onOpenIntervalsConnection: () -> Unit,
    requestedTab: Int,
    onSelect: (Int) -> Unit,
) {
    val tab = LearningTab.entries.getOrNull(requestedTab)?.takeIf { it.canOpen(podConnected) } ?: LearningTab.Records
    LaunchedEffect(tab, requestedTab) {
        if (requestedTab != tab.ordinal) onSelect(tab.ordinal)
    }
    TabbedScaffold(
        labels = LearningTab.entries.map { it.label },
        selected = tab.ordinal,
        onSelect = onSelect,
        key = tab.name,
        canOpen = { LearningTab.entries[it].canOpen(podConnected) },
    ) {
        when (tab) {
            LearningTab.Treadmill, LearningTab.Walking -> TreadmillTrainingScreen(vm, tab == LearningTab.Walking)
            LearningTab.Records -> RecordsScreen(vm, isMlTraining = true, onOpenIntervalsConnection = onOpenIntervalsConnection)
        }
    }
}

@Composable
private fun TreadmillTrainingScreen(vm: MainViewModel, walking: Boolean) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ImuTrainingSection(vm, walking)
    }
}
