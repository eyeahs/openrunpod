package com.openrunpod

import com.garmin.fit.Decode
import com.garmin.fit.Event
import com.garmin.fit.EventMesg
import com.garmin.fit.EventType
import com.garmin.fit.Mesg
import com.garmin.fit.MesgListener
import com.garmin.fit.MesgNum
import com.garmin.fit.RecordMesg
import com.garmin.fit.SessionMesg
import com.garmin.fit.Sport
import com.garmin.fit.SubSport
import com.openrunpod.algo.Stride
import com.openrunpod.data.RunningSample
import com.openrunpod.data.read
import com.openrunpod.data.SessionFitExporter
import com.openrunpod.data.SessionRecorder
import com.openrunpod.data.SessionStore
import com.openrunpod.data.TREADMILL_PROGRAM_ACTIVITY_SOURCE
import com.openrunpod.data.StrideCsv
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant

class FitExportTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()
    private val start = Instant.parse("2026-11-20T00:00:00Z").toEpochMilli()

    @Test
    fun programActivityAppearsOnceAfterFinishAndExportsWholeElapsedTime() {
        val store = SessionStore(temporaryFolder.newFolder())
        val dir = store.newSessionDir("program_$start")
        SessionRecorder(dir, mapOf(
            "source" to TREADMILL_PROGRAM_ACTIVITY_SOURCE,
            "recording_started_at_ms" to start.toString(),
            "initial_incline_degrees" to "0.18",
        )).use { recorder ->
            recorder.writeRaw(1, ShortArray(6), 0)
            recorder.writePacketTiming(1, 1, 20, 2.5, false)
            assertTrue(store.list().isEmpty())
            recorder.finishTiming(135_000)
        }

        val activity = store.list().single()
        assertEquals(dir.name, activity.id)
        assertFalse(activity.isMlTraining)
        assertFalse(activity.workoutRaw)
        assertTrue(activity.hasRaw)
        val messages = decode(store.exportFit(activity.id))
        val session = SessionMesg(messages.single { it.num == MesgNum.SESSION })
        assertEquals(SubSport.TREADMILL, session.subSport)
        assertEquals(135.0, session.totalTimerTime.toDouble(), 1e-6)
        assertTrue(messages.filter { it.num == MesgNum.RECORD }.map(::RecordMesg).all { it.enhancedSpeed == null })
    }

    @Test
    fun exportsValidRunningActivityWithCorrectUnitsDistanceAndCadenceConvention() {
        val dir = recording()
        val file = SessionFitExporter.export(dir)
        assertTrue(file.inputStream().use { Decode().checkFileIntegrity(it) })
        val messages = decode(file)
        val session = SessionMesg(messages.single { it.num == MesgNum.SESSION })
        assertEquals(Sport.RUNNING, session.sport)
        assertEquals(SubSport.TREADMILL, session.subSport)
        assertEquals(18.0, session.totalDistance.toDouble(), 0.01)
        assertEquals(8.0, session.totalTimerTime.toDouble(), 0.001)
        assertEquals(start, session.startTime.date.time)
        val records = messages.filter { it.num == MesgNum.RECORD }.map { RecordMesg(it) }
        val running = records.first { it.enhancedSpeed != null }
        assertEquals(3.0, running.enhancedSpeed.toDouble(), 0.001)
        assertEquals(80, running.cadence.toInt()) // FIT cycles/min; total cadence is 160 steps/min.
        assertEquals(1125.0, running.stepLength.toDouble(), 0.1)
        assertEquals(150.0, running.stanceTime.toDouble(), 0.1)
        assertEquals(18.0, records.last().distance.toDouble(), 0.01)
        val timers = messages.filter { it.num == MesgNum.EVENT }.map { EventMesg(it) }.filter { it.event == Event.TIMER }
        assertEquals(listOf(EventType.START, EventType.STOP_ALL), timers.map { it.eventType })
        assertTrue(records.all { it.positionLat == null && it.positionLong == null })
    }

    @Test
    fun developerFieldsPreserveStridePaceAndFootSpecificVerticalMetrics() {
        val messages = decode(SessionFitExporter.export(recording()))
        val running = messages.first { it.num == MesgNum.RECORD && it.developerFields.any() }
        val values = running.developerFields.associate { it.name to (it.value as Number).toDouble() }
        assertEquals(2.25, values.getValue("stride_length_m"), 0.0001)
        assertEquals(120.0, values.getValue("foot_vertical_excursion"), 0.001)
        assertEquals(1000.0 / 3.0, values.getValue("pace_seconds_per_km"), 0.001)
        assertEquals(10.666667, values.getValue("foot_vertical_ratio"), 0.001)
        assertEquals(-1.25, values.getValue("footpod_grade_pct"), 0.001)
        assertEquals(-1.25, RecordMesg(running).grade.toDouble(), 0.001)
        assertNull(RecordMesg(running).verticalOscillation)
        assertNull(RecordMesg(running).verticalRatio)
    }

    @Test
    fun heartRateContactGapsAreNotFilledWithTheLastValidValue() {
        val records = decode(SessionFitExporter.export(recording())).filter { it.num == MesgNum.RECORD }.map { RecordMesg(it) }

        fun at(second: Int) = records.single { it.timestamp.date.time == start + second * 1000 }
        assertEquals(150, at(1).heartRate.toInt())
        assertNull(at(2).heartRate)
        assertNull(at(5).heartRate)
        assertEquals(160, at(6).heartRate.toInt())
    }

    @Test
    fun footMetricsSurviveCsvRoundTripAndOldStrideRowsStillParse() {
        val stride = Stride(0, 600, 0.75, 2.25, 2.25, 0.0, 5.0, 1.0, 0.0, 0.0, 0.2, 150.0)
        assertEquals(150.0, StrideCsv.parse(StrideCsv.line(stride, null))!!.first.groundContactMs!!, 0.001)
        assertNull(StrideCsv.parse("0,300,,0.75,2.25,2.25,0,5,1,0,0,0.2,3,")!!.first.groundContactMs)
        val samples = RunningSample.read(recording())
        assertEquals(8, samples.size)
        assertEquals(0.12, samples.first().footVerticalM!!, 0.000001)
        assertEquals(-1.25, samples.first().gradePct!!, 0.001)
        val oldCsv = File(recording(), RunningSample.FILE)
        oldCsv.writeText(oldCsv.readLines().joinToString("\n") { it.substringBeforeLast(',') } + "\n")
        assertTrue(RunningSample.read(oldCsv.parentFile!!).all { it.gradePct == null })
        val oldRecords = decode(SessionFitExporter.export(oldCsv.parentFile!!)).filter { it.num == MesgNum.RECORD }
        assertTrue(oldRecords.all { RecordMesg(it).grade == null && it.developerFields.none { field -> field.name == "footpod_grade_pct" } })
    }

    @Test
    fun emptyOrCorruptRecordsDoNotReplaceAnExistingExport() {
        val dir = recording()
        val destination = File(dir, "activity.fit").apply { writeText("previous file") }
        File(dir, RunningSample.FILE).writeText(RunningSample.HEADER + "\ninvalid\n")
        assertThrows(IllegalArgumentException::class.java) { SessionFitExporter.export(dir) }
        assertEquals("previous file", destination.readText())
        File(dir, RunningSample.FILE).writeText(RunningSample.HEADER + "\n")
        File(dir, "heart_rate.csv").writeText("timestamp_ms,elapsed_ms,bpm,sensor_contact\n")
        assertThrows(IllegalArgumentException::class.java) { SessionFitExporter.export(dir) }
        assertFalse(dir.listFiles()!!.any { it.name.startsWith("activity-") })
    }

    @Test
    fun oldRecordsExportAvailableMetricsWithoutInventingGctOrVerticalRatio() {
        val dir = temporaryFolder.newFolder("20261120_090000")
        val stride = Stride(0, 600, 0.75, 2.25, 2.25, 0.0, 5.0, 1.0, 0.0, 0.0, 0.2)
        File(dir, "meta.txt").writeText("recording_started_at_ms=$start\nodr_hz_at_start=800\n")
        File(dir, "strides.csv").writeText(
            StrideCsv.HEADER + "\n" +
                (1..4).joinToString("\n") {
                    StrideCsv.line(stride.copy(startIndex = (it - 1) * 600L, endIndex = it * 600L), null)
                },
        )
        val records = decode(SessionFitExporter.export(dir)).filter { it.num == MesgNum.RECORD }.map { RecordMesg(it) }
        assertEquals(9.0, records.last().distance.toDouble(), 0.01)
        assertTrue(records.all { it.stanceTime == null && it.verticalRatio == null })
    }

    private fun recording(): File {
        val dir = temporaryFolder.newFolder()
        SessionRecorder(dir, mapOf("recording_started_at_ms" to start.toString())).use { recorder ->
            repeat(8) { index ->
                recorder.writeRunningSample(RunningSample((index + 1) * 750L, 0.75, 2.25, 160.0, 3.0, 150.0, 0.12, 10.666667, gradePct = -1.25))
            }
            recorder.writeHeartRate(start + 1000, 1000, 150, true)
            recorder.writeHeartRate(start + 2000, 2000, null, false)
            recorder.writeHeartRate(start + 6000, 6000, 160, true)
            recorder.finishTiming(8000)
        }
        return dir
    }

    private fun decode(file: File): List<Mesg> {
        val messages = ArrayList<Mesg>()
        file.inputStream().use { assertTrue(Decode().read(it, MesgListener { message -> messages.add(Mesg(message)) })) }
        return messages
    }
}
