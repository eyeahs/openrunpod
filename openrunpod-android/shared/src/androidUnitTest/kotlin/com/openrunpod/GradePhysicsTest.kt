package com.openrunpod

import com.openrunpod.pipeline.GradePhysics
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class GradePhysicsTest {
    @Test
    fun uniformFilterReflectMatchesScipy() {
        val input = doubleArrayOf(1.0, 2.0, 3.0, 4.0, 5.0)
        val expected = doubleArrayOf(4.0 / 3, 2.0, 3.0, 4.0, 14.0 / 3)
        val actual = GradePhysics.uniformFilter1dReflect(input, 3)
        assertArrayEquals(expected, actual, 1e-12)
    }

    @Test
    fun findPeaksMatchesScipyDistanceAndPlateauRules() {
        assertArrayEquals(
            intArrayOf(1, 3, 5),
            GradePhysics.findPeaks(doubleArrayOf(0.0, 1.0, 0.0, 2.0, 0.0, 1.0, 0.0), 2),
        )
        assertArrayEquals(
            intArrayOf(3),
            GradePhysics.findPeaks(doubleArrayOf(0.0, 1.0, 0.0, 2.0, 0.0, 1.0, 0.0), 3),
        )
        assertArrayEquals(
            intArrayOf(3),
            GradePhysics.findPeaks(doubleArrayOf(0.0, 2.0, 0.0, 2.0, 0.0), 3),
        )
        assertArrayEquals(
            intArrayOf(1),
            GradePhysics.findPeaks(doubleArrayOf(0.0, 1.0, 1.0, 0.0), 1),
        )
        assertArrayEquals(
            intArrayOf(2),
            GradePhysics.findPeaks(doubleArrayOf(0.0, 1.0, 1.0, 1.0, 0.0), 1),
        )
    }

    @Test
    fun insufficientEventsReturnZeroCoverageAndFeatures() {
        val result = GradePhysics.compute(FloatArray(GradePhysics.INPUT_SIZE))
        assertEquals(0f, result.coverage, 0f)
        assertTrue(result.features.all { it == 0f })
    }

    @Test
    fun matchesExportedE23Fixture() {
        val candidates = listOf(
            File("../app/src/main/assets/${com.openrunpod.pipeline.MambaE23Model.E23_CHECK_ASSET}"),
            File("app/src/main/assets/${com.openrunpod.pipeline.MambaE23Model.E23_CHECK_ASSET}"),
            File("openrunpod-android/app/src/main/assets/${com.openrunpod.pipeline.MambaE23Model.E23_CHECK_ASSET}"),
        )
        val fixtureFile = candidates.firstOrNull(File::isFile)
        assertTrue("Missing E23 check fixture in assets", fixtureFile != null)
        val bytes = ByteBuffer.wrap(fixtureFile!!.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        var maxDiff = 0f
        repeat(2) { index ->
            bytes.float // expected grade
            val input = FloatArray(GradePhysics.INPUT_SIZE) { bytes.float }
            val expectedPhys = FloatArray(GradePhysics.FEATURE_SIZE) { bytes.float }
            val expectedCov = bytes.float
            val actual = GradePhysics.compute(input)
            assertEquals("coverage mismatch on fixture $index", expectedCov, actual.coverage, 1e-6f)
            for (i in 0 until GradePhysics.FEATURE_SIZE) {
                val diff = abs(actual.features[i] - expectedPhys[i])
                if (diff > maxDiff) maxDiff = diff
                assertEquals("feature[$i] mismatch on fixture $index", expectedPhys[i], actual.features[i], 1e-3f)
            }
        }
        assertTrue("unexpected trailing bytes", !bytes.hasRemaining())
        assertTrue("maxDiff=$maxDiff", maxDiff < 1e-3f)
    }
}
