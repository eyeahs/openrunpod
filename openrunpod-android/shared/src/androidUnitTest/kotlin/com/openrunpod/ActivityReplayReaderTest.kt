package com.openrunpod

import com.openrunpod.pipeline.ActivityReplayReader
import com.openrunpod.pipeline.SpeedReplayPoint
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ActivityReplayReaderTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun archivedTrainingWithoutMambaDoesNotUseLegacyModels() = runBlocking {
        val dir = temp.newFolder()
        File(dir, "meta.txt").writeText(
            "source=imu_speed_training\ninitial_incline_degrees=0.3\ntreadmill_grade_pct=2.0\n",
        )
        File(dir, "labels.txt").writeText("0,0,9.0,9.0,2.5,2.0,0\n")
        val wave = FloatArray(4800) { i ->
            val frame = i / 6
            val channel = i % 6
            (((frame * 13 + channel * 53) % 641 - 320) * 4 + if (channel == 5) 2048 else 0).toFloat()
        }
        File(dir, "raw.csv").bufferedWriter().use { raw ->
            raw.appendLine("idx,gx,gy,gz,ax,ay,az")
            repeat(6400) { frame ->
                val axes = (0..5).joinToString(",") { axis -> wave[(frame / 8) * 6 + axis].toInt().toString() }
                raw.appendLine("$frame,$axes")
            }
        }
        File(dir, "training_windows.csv").writeText(
            "first_idx,last_idx,seconds\n0,1599,2.0\n1600,3199,2.0\n3200,4799,2.0\n4800,6399,2.0\n",
        )

        val replay = ActivityReplayReader.replay(dir)
        val series = replay.series.single()
        assertEquals("P121 속도 · E23-B4 경사", series.title)
        assertEquals("P121 속도 · E23-B4 경사를 불러오지 못했습니다.", series.unavailableReason)
        assertEquals(emptyList<Any>(), series.points)
    }

    @Test
    fun workoutReplayUsesPacketTimeAndShowsChangingTargetsWithoutTrainingLabels() = runBlocking {
        val dir = temp.newFolder()
        File(dir, "meta.txt").writeText("recording_duration_ms=4500\n")
        File(dir, "raw.csv").writeText("idx,gx,gy,gz,ax,ay,az\n10,0,0,0,0,0,2048\n20,0,0,0,0,0,2048\n")
        File(dir, "packet_timing.csv").writeText("first_idx,count,last_ms,dt_ms,gap\n10,1,100,1.25,false\n20,1,3100,1.25,true\n")
        File(dir, "workout_targets.csv").writeText("0,2.5\n2500,3.0\n4000,\n")

        val streamed = mutableListOf<SpeedReplayPoint>()
        val replay = ActivityReplayReader.replay(dir, onPoint = { streamed += it })

        assertEquals(replay.series.single().points, streamed)
        assertEquals(4.5, replay.durationSeconds, 1e-6)
        assertNull(replay.referenceKmh)
        assertEquals(listOf(0.0, 2.5, 4.0), replay.targets.map { it.seconds })
        assertEquals(9.0, requireNotNull(replay.targets[0].speedKmh), 1e-6)
        assertEquals(10.8, requireNotNull(replay.targets[1].speedKmh), 1e-6)
        assertNull(replay.targets[2].speedKmh)
        assertEquals(3.1, replay.series.single().points.single { it.isGap }.seconds, 1e-6)
    }

    @Test
    fun legacyRawRecordingReplaysWithoutWorkoutMetadata() = runBlocking {
        val dir = temp.newFolder()
        File(dir, "meta.txt").writeText("odr_hz_at_start=800\n")
        File(dir, "raw.csv").writeText("idx,gx,gy,gz,ax,ay,az\n30,0,0,0,0,0,2048\n32,0,0,0,0,0,2048\n")

        val replay = ActivityReplayReader.replay(dir)

        assertEquals(0.0025, replay.durationSeconds, 1e-6)
        assertEquals(1, replay.series.single().points.count { it.isGap })
    }
}
