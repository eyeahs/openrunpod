package com.openrunpod

import com.openrunpod.algo.OdrEstimator
import com.openrunpod.ml.LabeledStride
import com.openrunpod.ml.Ridge
import com.openrunpod.ml.Trainer
import com.openrunpod.protocol.StreamPacket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random

/** Basic algorithm tests using synthetic data from [Sim]. */
class AlgorithmTest {
    private fun simulate(
        speedMps: Double,
        seconds: Double = 60.0,
        seed: Long = 1,
    ) = Sim.strides(speedMps, seconds, seed)

    @Test
    fun zuptRecoversSpeed() {
        for (kmh in listOf(8.0, 12.0, 16.0, 20.0)) {
            val v = kmh / 3.6
            val strides = simulate(v)
            assertTrue("strides at $kmh", strides.size > 60)
            val mean = strides.drop(5).map { it.zuptSpeed }.average()
            assertEquals("speed at $kmh km/h", v, mean, v * 0.005)
        }
    }

    @Test
    fun odrEstimatorConverges() {
        val est = OdrEstimator()
        val trueHz = 863.1
        var idx = 0L
        while (idx < trueHz * 60) {
            val tUs = ((idx / trueHz) * 1e6).toLong() + 4_294_000_000L // Includes wraparound
            est.add(idx, tUs and 0xFFFFFFFFL)
            idx += 20
        }
        assertEquals(trueHz, est.odrHz, 0.01)
    }

    @Test
    fun odrEstimatorRejectsUnsupportedSourceRate() {
        val est = OdrEstimator()
        for (idx in 0L..8000L step 20) est.add(idx, idx * 2500)
        assertEquals(400.0, requireNotNull(est.unsupportedRate), 0.01)
        assertFalse(est.isConverged)
        assertEquals(833.0, est.odrHz, 0.0)
    }

    @Test
    fun ridgeRecoversLinear() {
        val rnd = Random(3)
        val x = List(500) { DoubleArray(3) { rnd.nextGaussian() } }
        val y = DoubleArray(500) { 2.0 + 0.5 * x[it][0] - 1.5 * x[it][2] }
        val m = Ridge.fit(x, y, 1e-6)
        assertEquals(2.0 + 0.5 - 1.5, m.predict(doubleArrayOf(1.0, 7.0, 1.0)), 1e-3)
    }

    @Test
    fun trainerLearnsScaleError() {
        // Simulate a 3% ZUPT overestimate and verify that calibration corrects it.
        val data = ArrayList<LabeledStride>()
        for (session in 0 until 3) {
            for (kmh in listOf(9.0, 12.0, 15.0)) {
                val v = kmh / 3.6
                simulate(v * 1.03, seconds = 30.0, seed = session * 10L + kmh.toLong())
                    .forEach { data += LabeledStride("s$session", v, it) }
            }
        }
        val model = Trainer.train(data, 0)
        assertNotNull(model.ml)
        val test = simulate(12.0 / 3.6 * 1.03, seconds = 20.0, seed = 99)
        assertEquals(12.0 / 3.6, test.map { model.calibrated(it) }.average(), 0.03)
        assertEquals(12.0 / 3.6, test.map { model.predictMl(it)!! }.average(), 0.05)
    }

    @Test
    fun parsesPacket() {
        val bb = ByteBuffer.allocate(16 + 24).order(ByteOrder.LITTLE_ENDIAN)
        bb
            .put(1)
            .put(0x01)
            .putShort(65535.toShort())
            .putInt(-1)
            .putInt(123)
            .putInt(456)
        for (k in 0 until 12) bb.putShort((k - 6).toShort())
        val p = StreamPacket.parse(bb.array())!!
        assertEquals(2, p.sampleCount)
        assertEquals(65535, p.seq)
        assertEquals(4294967295L, p.firstSampleIndex)
        assertEquals(-6, p.raw[0].toInt())
    }
}
