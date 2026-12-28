package com.openrunpod

import com.openrunpod.ble.PodConnectionStatus
import com.openrunpod.data.SessionSummary
import com.openrunpod.data.TrainingFoot
import com.openrunpod.intervals.workoutDisplayName
import com.openrunpod.ml.MotionLabel
import com.openrunpod.pipeline.TreadmillGait
import com.openrunpod.ui.MainTab
import com.openrunpod.ui.MlModelSource
import com.openrunpod.ui.displayName
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class LanguageTest {
    @Test
    fun switchingLanguagesKeepsRecordingIdentifiersAndCustomNames() {
        val original = Locale.getDefault()
        fun record(name: String) = SessionSummary("id", 1, 1, listOf(6.0), listOf(1.0), true, false, name)
        val oldName = "6축 ML · 1% · 6 km/h"
        val newName = "6-axis ML · 1% · 6 km/h"
        val pod = PodConnectionStatus(isBle = true)
        val savedGait = TreadmillGait.Walking.title
        try {
            Locale.setDefault(Locale.US)
            assertEquals(listOf("Live", "Workout", "Training", "History", "Devices"), MainTab.entries.map { it.label })
            assertEquals("Disconnected", pod.text)
            assertEquals("Built-in model", MlModelSource.BuiltIn.title)
            assertEquals("Left", TrainingFoot.Left.label)
            assertEquals("Running", MotionLabel.Running.title)
            assertEquals("Stepmill", workoutDisplayName("스텝밀"))
            assertEquals(newName, record(oldName).displayName())
            assertEquals("내 운동", record("내 운동").displayName())
            assertEquals(savedGait, TreadmillGait.Walking.title)
            Locale.setDefault(Locale.KOREA)
            assertEquals(listOf("실시간", "운동", "학습", "기록", "기기"), MainTab.entries.map { it.label })
            assertEquals("연결 안 됨", pod.text)
            assertEquals("앱 내장 모델", MlModelSource.BuiltIn.title)
            assertEquals("왼발", TrainingFoot.Left.label)
            assertEquals("러닝", MotionLabel.Running.title)
            assertEquals(oldName, record(newName).displayName())
            assertEquals("left", TrainingFoot.Left.value)
            Locale.setDefault(Locale.FRANCE)
            assertEquals("Workout", MainTab.Workout.label)
        } finally {
            Locale.setDefault(original)
        }
    }
}
