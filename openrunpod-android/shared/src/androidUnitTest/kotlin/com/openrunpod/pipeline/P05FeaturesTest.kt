package com.openrunpod.pipeline

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class P05FeaturesTest {
    private fun compute(input: FloatArray) = P05Features.compute(input, GradePhysics.compute(input))

    @Test fun matchesExportedP24Features() {
        val assets = File("../app/src/main/assets")
        val bytes = File(assets, MambaE23Model.MAMBA_CHECK_ASSET).readBytes()
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        repeat(2) {
            assertTrue(buffer.get().isFinite())
            val input = FloatArray(GradePhysics.INPUT_SIZE) { buffer.get() }
            val actual = compute(input)
            assertTrue(actual.quality[0] >= 2)
            for (array in listOf(actual.cycles, actual.quality, actual.context, actual.support)) {
                assertArrayEquals(FloatArray(array.size) { buffer.get() }, array, 0.001f)
            }
        }
        assertFalse(buffer.hasRemaining())
    }

    @Test fun p66RetriesAfterDurationFilteringAndPreservesCellTimes() {
        fun supports(vararg cells: Int) = cells.map { GradePhysics.Support(it, 1.0, 1.0, 1.0) }
        val grade = GradePhysics.Result(FloatArray(52), 0f,
            supports(100, 200, 500), supports(100, 400, 700))
        val feature = P05Features.compute(FloatArray(GradePhysics.INPUT_SIZE), grade)
        val observed = P05Context().observe(feature)
        assertEquals(100f / 416, observed.cycles[1], 1e-6f)
        assertEquals(300f / 416, observed.trendCycles[1], 1e-6f)
        assertArrayEquals(floatArrayOf(100f, 400f, 400f, 700f), observed.times.copyOf(4), 0f)
        assertTrue(observed.times.drop(4).all { it == 0f })
    }

    @Test fun emptySignalSupportsFallback() {
        val features = compute(FloatArray(GradePhysics.INPUT_SIZE))
        assertTrue(features.trendCycles.all { it == 0f } && features.times.all { it == 0f })
        assertTrue(features.cycles.all { it == 0f })
        assertTrue(features.quality.all { it == 0f })
        assertTrue(features.context.all { it == 0f })
    }

    @Test fun contextUsesDisjointWindowsAndResets() {
        val context = P05Context()
        val training = P05Context(8)
        fun sample(i: Int) = P05Features(FloatArray(247), FloatArray(10), FloatArray(24) { i.toFloat() })
        for (i in 0..80) {
            val observed = context.observe(sample(i))
            if (i % 8 == 0) assertArrayEquals(training.observe(sample(i)).context, observed.context, 0f)
            if (i == 80) assertEquals(56f, observed.context[0], 0f)
        }
        context.reset()
        assertEquals(1f, context.observe(sample(1)).context[0], 0f)
    }

    @Test fun deadlineJitterAndGapsAreLocalToEachStream() {
        val first = P05Context(8)
        val second = P05Context(8)
        fun sample(i: Int) = P05Features(FloatArray(247), FloatArray(10), FloatArray(24) { i.toFloat() })
        first.observe(sample(2), 8000)
        assertEquals(3f, first.observe(sample(4), 15995).context[0], 0f)
        assertEquals(6f, second.observe(sample(6), 15995).context[0], 0f)
        assertEquals(8f, first.observe(sample(8), 24100).context[0], 0f)
        assertEquals(9f, first.observe(sample(10), 24100).context[0], 0f)
        val live = P05Context()
        for (i in 0..8) live.observe(sample(i), 8000L + i * 999)
        assertEquals(5f, live.observe(sample(9), 16991).context[0], 0f)
        assertEquals(20f, live.observe(sample(20), 19000).context[0], 0f)
    }

    @Test fun fullTrainingStatisticsIgnoreInvalidCycles() {
        val layout = JSONObject(File("../app/src/main/assets/phone-training/layout.json").readText())
        val speed = layout.getJSONObject("speed")
        val offsets = speed.getJSONObject("normalization")
        val stats = FloatArray(speed.getJSONObject("statistics").getInt("count"))
        val valid = P05Features(FloatArray(247), FloatArray(10), FloatArray(24))
        valid.support[0] = 1f
        valid.quality[0] = 2f
        valid.cycles[0] = 1f
        valid.cycles[13] = 3f
        val missing = compute(FloatArray(GradePhysics.INPUT_SIZE))
        P05Statistics.write(listOf(valid, missing), stats, offsets)
        assertEquals(2f, stats[offsets.getInt("tcn.normalize.mean")], 0f)
        assertEquals(1f, stats[offsets.getInt("tcn.normalize.scale")], 0f)
        assertEquals(1f, stats[offsets.getInt("tcn.normalize.active")], 0f)
        assertEquals(0f, stats[offsets.getInt("gate.normalize.active")], 0f)
        assertThrows(IllegalArgumentException::class.java) { P05Statistics.write(listOf(missing), stats, offsets) }
    }

    @Test fun ridgeAndDetectorUseApprovedRows() {
        val layout = JSONObject(File("../app/src/main/assets/phone-training/layout.json").readText())
        val speed = layout.getJSONObject("speed")
        val offsets = speed.getJSONObject("normalization")
        val stats = FloatArray(speed.getJSONObject("statistics").getInt("count"))
        fun row(value: Float, original: Boolean): PhoneTrainingData.Row {
            val features = P05Features(FloatArray(247), FloatArray(10), FloatArray(24))
            features.quality[0] = 2f
            features.support[0] = if (original) 1f else 0f
            features.first[0] = value
            features.last[0] = value
            for (i in listOf(0, 13)) {
                features.cycles[i] = 1f
                features.cycles[i + 1] = 1f
                features.cycles[i + 2] = 3.6f
            }
            return PhoneTrainingData.Row(0L, value, 0f, java.time.LocalDate.of(2026, 12, 23), "test", p05 = features)
        }
        val rows = listOf(row(6f, true), row(8f, true), row(16f, false))
        val pairs = P24Statistics.pairs(rows)
        assertTrue(P24Statistics.pairs(rows.take(1)).isEmpty())
        P24Statistics.write(rows, pairs, stats, offsets)
        assertEquals(3.4f, stats[offsets.getInt("ridge.coefficient") + 13], 0.0001f)
        assertEquals(1f, stats[offsets.getInt("detector.0.active")], 0f)
    }
}
