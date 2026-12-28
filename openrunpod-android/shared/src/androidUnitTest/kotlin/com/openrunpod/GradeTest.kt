package com.openrunpod

import com.openrunpod.algo.AccelCalibration
import com.openrunpod.algo.AccelCalibrator
import com.openrunpod.algo.AccelPoseCollector
import com.openrunpod.algo.AccelVerificationPose
import com.openrunpod.algo.GradeWindow
import com.openrunpod.algo.ImuSample
import com.openrunpod.algo.Vec3
import com.openrunpod.data.LabelLog
import com.openrunpod.data.SessionReplay
import com.openrunpod.protocol.PodProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 경사 추정, 가속도계 보정, 세션 재처리 (합성 데이터).
 *
 * 걸음 하나의 경사 노이즈가 약 0.9%라서(샘플 사이에 걸리는 급한 가속도 변화 때문) 60초 평균도 ±0.1% 흔들린다.
 * 방법이 맞는지 보는 테스트는 길게(수 분) 돌려 노이즈를 줄인다.
 */
class GradeTest {
    private val g = Sim.G

    private fun mg(
        x: Double,
        y: Double,
        z: Double,
    ) = Vec3(x, y, z) * (g / 1000)

    private val LONG = 300.0 // 초: 표준오차 약 0.045%

    private fun grade(
        c: Sim.Cfg,
        map: (ImuSample) -> ImuSample = { it },
    ): Double {
        val w = GradeWindow(windowSec = 1e9)
        Sim.strides(c, map).drop(5).forEach(w::add)
        return w.rawPct!!
    }

    @Test
    fun trapezoidIntegrationIsUnbiased() {
        // 합성 데이터에서 경사 추정의 편향을 검증한다.
        val zero = grade(Sim.Cfg(10 / 3.6, seconds = LONG))
        println("zero offset (trapezoid, %.0f s): %.3f%%".format(LONG, zero))
        assertEquals(0.0, zero, 0.15)
        for (gr in listOf(3.0, 6.0)) assertEquals("grade $gr", gr, grade(Sim.Cfg(10 / 3.6, seconds = LONG, gradePct = gr, seed = 2)), 0.15)
    }

    @Test
    fun perStrideNoiseAndWindowError() {
        // 표시값의 오차 막대(sePct)가 실제 흩어짐과 맞는지: 30초 창을 여러 번 만들어 비교
        val vals = ArrayList<Double>()
        val ses = ArrayList<Double>()
        for (seed in 1L..20L) {
            val w = GradeWindow()
            Sim.strides(Sim.Cfg(10 / 3.6, seconds = 45.0, seed = seed)).forEach(w::add)
            vals += w.rawPct!!
            ses += w.sePct!!
        }
        val m = vals.average()
        val sd = kotlin.math.sqrt(vals.sumOf { (it - m) * (it - m) } / (vals.size - 1))
        println("30 s window: actual sd %.3f%%, reported se %.3f%%".format(sd, ses.average()))
        assertTrue(sd < 0.3)
        assertEquals(sd, ses.average(), sd * 0.6)
    }

    @Test
    fun accelBiasMakesOffsetDependOnMount() {
        // 같은 센서(바이어스)라도 장착 각도가 바뀌면 영점이 달라짐 → 재장착 후 재영점이 필요한 이유
        val b = mg(20.0, 0.0, 20.0)
        val a = grade(Sim.Cfg(9 / 3.6, seconds = LONG, accBias = b, mountAngle = 0.0))
        val c = grade(Sim.Cfg(9 / 3.6, seconds = LONG, accBias = b, mountAngle = 0.7))
        println("20 mg bias: mount 0 → %.2f%%, mount 0.7 → %.2f%%".format(a, c))
        assertTrue(abs(a) > 0.5 && abs(a - c) > 0.3)
    }

    @Test
    fun accelSixFaceCalibrationRemovesBias() {
        val bias = mg(15.0, -10.0, 25.0)
        val scale = Vec3(1.01, 0.995, 1.004)
        val cfg = Sim.Cfg(9 / 3.6, accBias = bias, accScale = scale)
        val rnd = Random(5)
        val col = AccelPoseCollector(833.0)
        var idx = 0L
        val faces =
            listOf(
                Vec3(0.0, 0.0, 1.0),
                Vec3(0.0, 0.0, -1.0),
                Vec3(1.0, 0.0, 0.0),
                Vec3(-1.0, 0.0, 0.0),
                Vec3(0.0, 1.0, 0.0),
                Vec3(0.0, -1.0, 0.0),
                Vec3(0.3, 0.4, 0.87),
            )
        for (up in faces) {
            Sim.staticSamples(up, 3.0, cfg, idx, rnd).forEach { col.push(it.acc, it.gyro) }
            idx += 2499
            // 자세 사이에 들어 옮기는 움직임
            repeat(200) { col.push(Vec3(rnd.nextGaussian() * 3, rnd.nextGaussian() * 3, g), Vec3(1.0, 0.5, 0.0)) }
        }
        assertEquals(AccelPoseCollector.ALL_FACES.toSet(), col.faces)
        val (cal, msg) = AccelCalibrator.fit(col.poses.map { it.meanAcc })
        println(msg)
        assertNotNull(msg, cal)
        assertEquals(0.0, (cal!!.bias - bias).norm() / g * 1000, 1.0) // 1 mg 안쪽
        assertEquals(scale.x, 1 / cal.scale.x, 1e-3)

        // 보정한 가속도로 달리면 장착 방향과 무관하게 영점이 거의 0
        for (m in listOf(0.0, 0.7)) {
            val c = Sim.Cfg(9 / 3.6, seconds = LONG, accBias = bias, accScale = scale, mountAngle = m)
            val raw = grade(c)
            val fixed = grade(c) { ImuSample(it.index, it.gyro, cal.apply(it.acc), it.saturated) }
            println("mount %.1f: raw %.2f%% → accel-calibrated %.2f%%".format(m, raw, fixed))
            assertTrue(abs(raw) > 0.5)
            assertEquals(0.0, fixed, 0.15)
        }
    }

    @Test
    fun angledCalibrationPoseDoesNotFinishAnAxisFace() {
        val collector = AccelPoseCollector(100.0)
        val diagonal = Vec3(1.0, 0.0, 1.0).normalized() * g
        repeat(425) { collector.push(diagonal, Vec3.ZERO) }
        assertTrue(collector.still)
        assertEquals(null, collector.restingFace)
        assertTrue(collector.faces.isEmpty())
        assertEquals(1, collector.poses.size)

        repeat(425) { collector.push(Vec3.EZ * g, Vec3.ZERO) }
        assertEquals("+Z", collector.restingFace)
        assertEquals(setOf("+Z"), collector.faces)
        assertEquals(2, collector.poses.size)
    }

    @Test
    fun verificationHoldDetectsSlowTiltsAndRestartsAfterSampleLoss() {
        val collector = AccelPoseCollector(100.0)
        fun pushPose(degrees: Double, count: Int) {
            val tilt = Math.toRadians(degrees)
            val acc = Vec3(sin(tilt), 0.0, cos(tilt)) * g
            repeat(count) { collector.push(acc, Vec3.ZERO) }
        }

        pushPose(0.0, 425)
        assertEquals(setOf("+Z"), collector.faces)
        assertEquals(0, collector.holdTenthsRemaining)

        // A tilt slow enough to pass the short-window variance check.
        repeat(900) { pushPose((it + 1) * 0.05, 1) }
        pushPose(45.0, 80)
        assertTrue(AccelVerificationPose.matches(checkNotNull(collector.restingUp)))
        assertTrue(collector.holdTenthsRemaining in 1..39)
        assertTrue(collector.poses.none { it.verifiesCalibration })

        collector.interrupt()
        assertEquals(null, collector.restingUp)
        assertEquals(40, collector.holdTenthsRemaining)
        assertEquals(setOf("+Z"), collector.faces)

        pushPose(45.0, 425)
        assertEquals(0, collector.holdTenthsRemaining)
        assertTrue(collector.poses.any { it.verifiesCalibration })
    }

    @Test
    fun accelCalibrationNeedsAllFaces() {
        val (cal, msg) = AccelCalibrator.fit(List(6) { Vec3(0.0, 0.0, g) })
        assertTrue(cal == null && msg.isNotBlank())
    }

    @Test
    fun walkingGaitAndCadenceAliasing() {
        // 걷기(긴 접지)와, 주기가 샘플 간격의 정수배인 케이던스(120 spm = 833샘플)에서도 영점이 튀지 않아야 함
        for ((kmh, cad, stance) in listOf(Triple(4.0, 105.0, 0.65), Triple(6.0, 120.0, 0.55), Triple(20.0, 195.0, 0.11))) {
            val cfg = Sim.Cfg(kmh / 3.6, cadenceSpm = cad, seconds = LONG, stanceSec = stance)
            val st = Sim.strides(cfg).drop(3)
            val w = GradeWindow(windowSec = 1e9)
            st.forEach(w::add)
            val speedKmh = st.sumOf { it.lengthM } / st.sumOf { it.timeSec } * 3.6
            println("gait %.0f km/h cad %.0f stance %.2f: speed %.3f grade %.3f%%".format(kmh, cad, stance, speedKmh, w.rawPct))
            assertEquals(kmh, speedKmh, kmh * 0.01)
            assertEquals(0.0, w.rawPct!!, 0.2)
        }
    }

    @Test
    fun replayRebuildsStridesFromRaw() {
        val dir = Files.createTempDirectory("orp_replay").toFile()
        try {
            val odr = 863.1 // 공칭 833과 다른 실제 ODR: 재처리는 sync로 이를 찾아야 함
            val accLsb = PodProtocol.ACC_G_PER_LSB * g
            val gyroLsb = Math.toRadians(PodProtocol.GYRO_DPS_PER_LSB)
            val seg = 40.0
            val n = (seg * odr).toLong()
            val labels = StringBuilder()
            File(dir, "raw.csv").bufferedWriter().use { w ->
                w.write("idx,gx,gy,gz,ax,ay,az\n")
                for ((k, gr) in listOf(0.0, 4.0).withIndex()) {
                    labels.append(LabelLog.line(0, k * n, 9.0, 9.0, gr, gr, 5_000))
                    Sim.samples(Sim.Cfg(9 / 3.6, seconds = seg, odrHz = odr, gradePct = gr, startIndex = k * n, seed = k + 7L)).forEach {
                        fun q(
                            x: Double,
                            l: Double,
                        ) = (x / l).roundToInt()
                        w.write(
                            "${it.index},${q(it.gyro.x, gyroLsb)},${q(it.gyro.y, gyroLsb)},${q(it.gyro.z, gyroLsb)}," +
                                "${q(it.acc.x, accLsb)},${q(it.acc.y, accLsb)},${q(it.acc.z, accLsb)}\n",
                        )
                    }
                }
            }
            File(dir, "sync.csv").bufferedWriter().use { w ->
                w.write("seq,flags,sync_idx,sync_t_us\n")
                var i = 0L
                while (i < 2 * n) {
                    w.write("0,0,$i,${(i / odr * 1e6).toLong()}\n")
                    i += 20
                }
            }
            // 두 번째 단계의 20~25초 구간은 "이 단계 다시"로 버린 시도라고 가정
            val voidFrom = n + (20 * odr).toLong()
            val voidTo = n + (25 * odr).toLong()
            labels.append(LabelLog.voidLine(0, voidFrom, voidTo))
            File(dir, "labels.txt").writeText(labels.toString())
            File(dir, "strides.csv").writeText("live\n")
            File(dir, "meta.txt").writeText(
                "accel_cal=" +
                    SessionReplay.formatAccelCal(AccelCalibration(Vec3(0.1, -0.2, 0.3), Vec3(1.01, 0.99, 1.0), 0.0, 6)) + "\n",
            )
            val metaCal = SessionReplay.readMetaAccelCal(dir)!!
            assertEquals(-0.2, metaCal.bias.y, 0.0)
            assertEquals(1.01, metaCal.scale.x, 0.0)

            val r = SessionReplay.run(dir, AccelCalibration.IDENTITY)
            println(
                "replay: strides ${r.strides}, labeled ${r.labeled}, odr " + "%.2f".format(r.odrHz),
            )
            assertEquals(odr, r.odrHz, 0.05)
            assertEquals("live\n", File(dir, "strides_live.csv").readText()) // 실시간 결과 보존
            assertTrue(File(dir, "strides.csv").readLines().size > 50)
            val firstReplay = File(dir, "strides.csv").readText()
            SessionReplay.run(dir, AccelCalibration.IDENTITY)
            assertEquals(firstReplay, File(dir, "strides.csv").readText())
            assertEquals("live\n", File(dir, "strides_live.csv").readText())

            // 무효 구간의 걸음은 라벨 없음, 그 앞뒤는 라벨 있음
            val rows =
                com.openrunpod.data.StrideCsv
                    .read(dir)
            val inVoid = rows.filter { it.first.endIndex in voidFrom..voidTo }
            assertTrue(inVoid.size >= 5 && inVoid.all { it.second == null && it.third == null })
            assertTrue(rows.any { it.first.endIndex > voidTo && it.second != null })

            // 실시간 기록처럼 무효 구간에도 라벨이 적힌 파일 → 읽을 때 걸러지고, blankVoidLabels가 파일에서도 지움
            val stale = File(dir, "strides.csv").readLines().toMutableList()
            val k = stale.indexOfFirst { it.split(',')[1].toLongOrNull()?.let { e -> e in voidFrom..voidTo } == true }
            stale[k] =
                stale[k]
                    .split(',')
                    .toMutableList()
                    .also {
                        it[2] = "2.50000"
                        it[13] = "4.00"
                    }.joinToString(",")
            File(dir, "strides.csv").writeText(stale.joinToString("\n") + "\n")
            assertTrue(
                com.openrunpod.data.StrideCsv
                    .read(dir)
                    .first { it.first.endIndex in voidFrom..voidTo }
                    .second == null,
            )
            com.openrunpod.data.StrideCsv
                .blankVoidLabels(dir)
            assertEquals("", File(dir, "strides.csv").readLines()[k].split(',')[2])
        } finally {
            dir.deleteRecursively()
        }
    }
}
