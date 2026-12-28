package com.openrunpod

import com.openrunpod.ui.LearningTab
import com.openrunpod.ui.MainTab
import com.openrunpod.ui.MeasurementTab
import com.openrunpod.ui.MlTab
import org.junit.Assert.assertEquals
import org.junit.Test

class RunPodTabsTest {
    @Test
    fun mlModelsAreAvailableWithoutPodAndLiveMonitoringMovedToMl() {
        assertEquals(listOf("Devices", "ML학습", "활동", "ML", "기타"), MainTab.entries.map { it.label })
        assertEquals(listOf("인터벌", "계단 활동", "기록결과"), MeasurementTab.entries.map { it.label })
        assertEquals(listOf("ML", "실시간 모니터링"), MlTab.entries.map { it.label })
        assertEquals(listOf(MlTab.Models), MlTab.entries.filter { it.canOpen(podConnected = false) })
        assertEquals(MlTab.entries, MlTab.entries.filter { it.canOpen(podConnected = true) })
    }

    @Test
    fun learningRecordsRemainAvailableBeforeConnection() {
        assertEquals(
            listOf(LearningTab.Records),
            LearningTab.entries.filter { it.canOpen(podConnected = false) },
        )
        assertEquals(
            listOf(LearningTab.Treadmill, LearningTab.Walking, LearningTab.Records),
            LearningTab.entries.filter { it.canOpen(podConnected = true) },
        )
    }
}
