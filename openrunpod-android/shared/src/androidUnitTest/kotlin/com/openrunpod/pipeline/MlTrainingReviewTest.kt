package com.openrunpod.pipeline

import com.openrunpod.data.IMU_SPEED_TRAINING_SOURCE
import com.openrunpod.data.LabelLog
import com.openrunpod.data.SessionStore
import com.openrunpod.ui.MlTrainingMode
import com.openrunpod.ui.MlComparisonStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate

class MlTrainingReviewTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun coverageUsesObservedPairsAndModeSpecificChecks() {
        val rows = List(12) { index ->
            val features = P05Features(FloatArray(247), FloatArray(10), FloatArray(24))
            features.support[0] = 1f
            PhoneTrainingData.Row(
                index.toLong(), if (index < 7) 5f else 4f, if (index < 7) 0f else 2f,
                LocalDate.of(2026, 12, if (index < 7) 17 else 23), "record-${index / 7}",
                p05 = features, gradeCovered = true,
            )
        }
        val plan = MlTrainingPlan(rows, 1, null, "incompatible")
        val coverage = plan.coverage()
        assertEquals(2, coverage.records)
        assertEquals(12, coverage.windows)
        assertEquals(listOf(5, 7), coverage.conditions.map { it.windows })
        assertEquals(5, coverage.recentWindows)
        assertNull(coverage.fullIssue)
        assertEquals("incompatible", coverage.recentIssue)
        val recent = MlTrainingPlan(rows, 1, null, null).select(MlTrainingMode.Recent)
        assertEquals(10, recent.size)
        assertEquals(rows.takeLast(5), recent.take(5))
        assertNotNull(MlTrainingPlan(rows.map { it.copy(gradeCovered = false) }, 0, null, null).fullIssue)
    }

    @Test fun comparisonUsesOnlyMatchedPredictionsAndSurvivesSerialization() {
        val scores = ComparisonScores()
        val before = TemporalEstimate(8.0, 4.0)
        val after = TemporalEstimate(7.5, 2.5)
        scores.add("first", 7f, 2f, before, null)
        scores.add("first", 7f, 2f, null, after)
        assertNull(scores.result())
        scores.add("second", 7f, 2f, before, after)
        scores.add("second", 9f, 3f, before, after)
        val result = checkNotNull(scores.result())
        assertEquals(1, result.records)
        assertEquals(2, result.windows)
        assertEquals(1.0, result.beforeSpeed, 0.0)
        assertEquals(1.0, result.afterSpeed, 0.0)
        assertEquals(1.5, result.beforeGrade, 0.0)
        assertEquals(.5, result.afterGrade, 0.0)
        val saved = ComparisonBasis("builtin_old", 1000, setOf("source"), result, MlComparisonStatus.Ready, "hash")
        assertEquals(saved, MlModelComparison.read(MlModelComparison.encode(saved)))
        val previous = saved.copy(status = MlComparisonStatus.NoWindows, digest = null)
        assertEquals(previous, MlModelComparison.read(MlModelComparison.encode(previous)))
    }

    @Test fun comparisonRequiresNewIndependentRecordingWithoutRemovingTrainingRows() = runBlocking {
        val store = SessionStore(temp.newFolder())
        fun record(name: String, purpose: TreadmillCapture, program: String, started: Long?) {
            val dir = File(store.root, name).apply { mkdir() }
            File(dir, "meta.txt").writeText(
                "source=$IMU_SPEED_TRAINING_SOURCE\ncapture_purpose=${purpose.name}\n" +
                    "recording_duration_ms=8100\ngait=${TreadmillGait.Walking.title}\n" +
                    "treadmill_grade_pct=2\ninitial_incline_degrees=0\ntreadmill_program_id=$program\n" +
                    (started?.let { "recording_started_at_ms=$it\n" } ?: ""),
            )
            val speed = name.substringAfterLast('_').toDouble()
            File(dir, LabelLog.FILE).writeText(LabelLog.line(1L, 0L, speed, speed, 2.0, 2.0, 0))
            File(dir, "training_windows.csv").writeText(buildString {
                appendLine("first_idx,last_idx,seconds")
                repeat(4) { i -> appendLine("${i * 1700},${(i + 1) * 1700 - 1},2.0") }
            })
            File(dir, "raw.csv").bufferedWriter().use { out ->
                out.write("idx,gx,gy,gz,ax,ay,az\n")
                repeat(6800) { i -> out.write("$i,0,0,0,0,0,2048\n") }
            }
        }
        record("20261217_090000_ml_2_4", TreadmillCapture.Training, "a", 900)
        record("20261218_090000_ml_2_4", TreadmillCapture.Training, "a", 1100)
        record("20261219_090000_ml_2_5.9", TreadmillCapture.Training, "b", 1100)
        record("20261220_090000_ml_2_4", TreadmillCapture.Validation, "c", 1100)
        record("20261221_090000_ml_2_4", TreadmillCapture.Training, "d", null)
        val basis = ComparisonBasis("builtin_old", 1000, setOf("a"))
        PhoneTrainingData(temp.newFile(), basis).use { data ->
            data.collect(store)
            assertEquals(4, data.rows.size)
            assertEquals(listOf("20261219_090000_ml_2_5.9"), data.comparisonRows.map { it.source })
            assertEquals(5.9f, data.comparisonRows.single().speed, 0f)
            assertNotNull(data.trainingIssue())
        }
    }
}
