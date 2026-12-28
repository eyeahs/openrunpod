package com.openrunpod

import com.openrunpod.ui.DeviceTab
import com.openrunpod.ui.HistoryTab
import com.openrunpod.ui.LearningTab
import com.openrunpod.ui.MainTab
import com.openrunpod.ui.MeasurementTab
import org.junit.Assert.assertEquals
import org.junit.Test

class RunPodTabsTest {
    @Test
    fun initialTabDependsOnPodConnection() {
        assertEquals(MainTab.Devices, MainTab.initial(false))
        assertEquals(MainTab.Live, MainTab.initial(true))
        assertEquals(
            listOf(MainTab.Live, MainTab.Workout, MainTab.Training, MainTab.History, MainTab.Devices),
            MainTab.entries,
        )
    }

    @Test
    fun trainingRequiresPodOnlyForDataCollection() {
        assertEquals(listOf(LearningTab.Models), LearningTab.entries.filter { it.canOpen(false) })
        assertEquals(LearningTab.entries, LearningTab.entries.filter { it.canOpen(true) })
    }

    @Test
    fun workoutsHistoryAndDevicesHaveSeparatePages() {
        assertEquals(listOf(MeasurementTab.Intervals, MeasurementTab.Calendar, MeasurementTab.Stairs), MeasurementTab.entries)
        assertEquals(listOf(HistoryTab.Activities, HistoryTab.Training), HistoryTab.entries)
        assertEquals(listOf(DeviceTab.Connections, DeviceTab.Level), DeviceTab.entries)
    }
}
