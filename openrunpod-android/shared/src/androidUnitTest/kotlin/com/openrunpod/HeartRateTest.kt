package com.openrunpod

import com.openrunpod.algo.HeartRateHistory
import com.openrunpod.algo.HeartRateReading
import com.openrunpod.data.SessionRecorder
import com.openrunpod.protocol.HeartRateMeasurement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class HeartRateTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun parsesUnsignedEightAndSixteenBitHeartRates() {
        assertEquals(200, HeartRateMeasurement.parse(byteArrayOf(0, 200.toByte()))!!.bpm)
        assertEquals(300, HeartRateMeasurement.parse(byteArrayOf(1, 44, 1))!!.bpm)
        assertNull(HeartRateMeasurement.parse(byteArrayOf(0, 100))!!.sensorContact)
    }

    @Test
    fun parsesContactStatusAndSkipsEnergyBeforeRrIntervals() {
        val value = byteArrayOf(30, 150.toByte(), 42, 0, 0, 4, 0, 2)
        val measurement = HeartRateMeasurement.parse(value)!!
        assertEquals(150, measurement.bpm)
        assertTrue(measurement.sensorContact!!)
        assertEquals(listOf(1000.0, 500.0), measurement.rrIntervalsMs)
        assertFalse(HeartRateMeasurement.parse(byteArrayOf(4, 100))!!.sensorContact!!)
    }

    @Test
    fun rejectsTruncatedFields() {
        listOf(byteArrayOf(), byteArrayOf(0), byteArrayOf(1, 1), byteArrayOf(8, 100), byteArrayOf(16, 100, 1))
            .forEach { assertNull(HeartRateMeasurement.parse(it)) }
    }

    @Test
    fun graphKeepsOnlyRecentBoundedDataAndPreservesGaps() {
        val history = HeartRateHistory()
        repeat(1000) { history.add(HeartRateReading(it * 1000L, it * 1000L, 140)) }
        assertTrue(history.snapshot.size <= HeartRateHistory.MAX_POINTS)
        assertEquals(879_000L, history.snapshot.first().elapsedMs)
        history.add(HeartRateReading(1_000_000, 1_000_000, null))
        assertNull(history.snapshot.last().bpm)
        history.clear()
        assertTrue(history.snapshot.isEmpty())
    }

    @Test
    fun graphIsBoundedEvenWithHighFrequencyNotifications() {
        val history = HeartRateHistory()
        repeat(2000) { history.add(HeartRateReading(it.toLong(), it.toLong(), 140)) }
        assertEquals(HeartRateHistory.MAX_POINTS, history.snapshot.size)
    }

    @Test
    fun sessionPersistsHeartRatesAndContactGapsAlongsideRawData() {
        val dir = temporaryFolder.newFolder("record")
        SessionRecorder(dir, emptyMap()).use {
            it.writeHeartRate(100_000, 0, 145, true)
            it.writeHeartRate(101_000, 1000, null, false)
            it.writeRaw(0, shortArrayOf(1, 2, 3, 4, 5, 6), 0)
            it.flush()
            assertEquals(3, File(dir, "heart_rate.csv").readLines().size)
        }
        assertEquals(
            listOf("timestamp_ms,elapsed_ms,bpm,sensor_contact", "100000,0,145,true", "101000,1000,,false"),
            File(dir, "heart_rate.csv").readLines(),
        )
        assertTrue(File(dir, "raw.csv").readText().contains("0,1,2,3,4,5,6"))
    }
}
