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

internal enum class MainTab(private val ko: String, private val en: String) {
    Live("실시간", "Live"),
    Workout("운동", "Workout"),
    Training("학습", "Training"),
    History("기록", "History"),
    Devices("기기", "Devices");

    val label get() = localized(ko, en)

    companion object {
        fun initial(connected: Boolean) = if (connected) Live else Devices
    }
}

internal enum class LearningTab(private val ko: String, private val en: String) {
    Models("모델", "Models"),
    Treadmill("러닝", "Running"),
    Walking("걷기", "Walking");

    val label get() = localized(ko, en)
    fun canOpen(podConnected: Boolean) = this == Models || podConnected
}

internal enum class MeasurementTab(private val ko: String, private val en: String) {
    Intervals("인터벌", "Intervals"),
    Calendar("Intervals.icu", "Intervals.icu"),
    Stairs("계단", "Stairs");

    val label get() = localized(ko, en)
}

internal enum class HistoryTab(private val ko: String, private val en: String) {
    Activities("운동 결과", "Activities"),
    Training("학습 기록", "Training records");

    val label get() = localized(ko, en)
}

internal enum class DeviceTab(private val ko: String, private val en: String) {
    Connections("연결", "Connections"),
    Level("수평계", "Level");

    val label get() = localized(ko, en)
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
                modifier = if (enabled) Modifier else Modifier.semantics { stateDescription = localized("포드 연결 필요", "Connect a pod first") },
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
            MeasurementTab.Calendar -> IntervalsScreen(
                vm,
                showConnection = false,
                onCloseConnection = {},
                onOpenStairs = { onSelect(MeasurementTab.Stairs.ordinal) },
            )
            MeasurementTab.Stairs -> StairActivityScreen(vm, onOpenIntervalsConnection)
        }
    }
}

@Composable
internal fun LearningScreen(
    vm: MainViewModel,
    podConnected: Boolean,
    requestedTab: Int,
    onSelect: (Int) -> Unit,
) {
    val tab = LearningTab.entries.getOrNull(requestedTab)?.takeIf { it.canOpen(podConnected) } ?: LearningTab.Models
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
            LearningTab.Models -> MlModelsScreen(vm)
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
