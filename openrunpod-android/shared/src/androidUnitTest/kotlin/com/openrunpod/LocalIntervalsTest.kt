package com.openrunpod

import com.openrunpod.data.IntervalsCalendarEntry
import com.openrunpod.intervals.IntervalsRun
import com.openrunpod.intervals.LocalIntervals
import com.openrunpod.intervals.RunReading
import com.openrunpod.intervals.intervalPace
import com.openrunpod.intervals.intervalTimeSeconds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalIntervalsTest {
    @Test
    fun presetSchedulesWarmupRecoveryAndCooldownAndFinishesAutomatically() {
        val plan = LocalIntervals(12.0, 600, 60, 3, 60, 60)
        val steps = plan.steps()
        assertEquals(listOf("웜업", "인터벌 1/3", "휴식", "인터벌 2/3", "휴식", "인터벌 3/3", "쿨다운"), steps.map { it.title })
        assertEquals(3, steps.count { it.target == "12 km/h" })
        assertEquals(2, steps.count { it.recovery })
        val duration = steps.sumOf { checkNotNull(it.durationMs) }
        val workout = IntervalsCalendarEntry("", "", "", "인터벌", "Run", false, true, duration, null, steps, localInterval = true)
        val run = IntervalsRun("test", "", workout, 0, 0)
        run.advance(60_000, RunReading())
        assertEquals(1, run.currentStepIndex)
        run.advance(duration, RunReading())
        assertTrue(run.finished)
        assertEquals(duration, run.finish().elapsedMs)
    }

    @Test
    fun timeAndPaceParsingRespectClockBoundaries() {
        assertEquals(60, intervalTimeSeconds("1"))
        assertEquals(90, intervalTimeSeconds("1:30"))
        assertNull(intervalTimeSeconds("1:60"))
        assertEquals("5:00", intervalPace(12.0))
        assertFalse(LocalIntervals(12.0, 10_800, 60, 100, 60, 60).valid)
        assertEquals(1, LocalIntervals(12.0, 30, 0, 1, 0, 0).steps().size)
    }
}
