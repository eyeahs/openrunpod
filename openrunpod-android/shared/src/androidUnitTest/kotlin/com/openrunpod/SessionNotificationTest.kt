package com.openrunpod

import com.openrunpod.pipeline.LiveState
import com.openrunpod.service.sessionNotificationContent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionNotificationTest {
    private val live =
        LiveState(
            zuptMps = 2.0,
            mlMps = 3.0,
            mlTemporalSeconds = 8,
            mlGradePct = 6.0,
            mlCadenceRpm = 90.0,
            gradeRawPct = 4.0,
            cadenceSpm = 172.0,
            strides = 123,
            lostPackets = 2,
            workoutRawSession = "session",
        )

    @Test
    fun showsLiveMeasurementsAndRecordingStatus() {
        val content = sessionNotificationContent(true, "연결됨", live)
        assertTrue(content.title.contains("10.80 km/h"))
        assertTrue(content.summary.contains("경사 6.0%"))
        assertTrue(content.summary.contains("172 spm"))
        assertTrue(content.summary.contains("기록 중"))
        assertTrue(content.details.contains("걸음 123 · 패킷 유실 2"))
    }

    @Test
    fun disconnectedPodDoesNotShowStaleMeasurementsAsCurrent() {
        val content = sessionNotificationContent(false, "재연결 중", live)
        val text = "${content.title}\n${content.summary}\n${content.details}"
        assertFalse(text.contains("10.80"))
        assertFalse(text.contains("6.0%"))
        assertFalse(text.contains("172 spm"))
        assertTrue(content.details.contains("재연결 중"))
        assertTrue(content.details.contains("걸음 123"))
    }

    @Test
    fun unreadyModelDoesNotFallBackToRawMeasurements() {
        val content = sessionNotificationContent(true, "연결됨", LiveState(zuptMps = 2.0, gradeRawPct = 1.5, mlMps = 3.0, mlGradePct = 6.0))
        assertTrue(content.title.contains("— km/h"))
        assertTrue(content.details.contains("경사 —%"))
        assertTrue(content.summary.contains("— spm"))
        assertTrue(content.summary.contains("기록 안 함"))
    }
}
