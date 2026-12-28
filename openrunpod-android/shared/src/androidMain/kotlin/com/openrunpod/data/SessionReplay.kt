package com.openrunpod.data

import com.openrunpod.algo.GyroCalibration
import com.openrunpod.algo.AccelCalibration
import com.openrunpod.algo.OdrEstimator
import com.openrunpod.algo.Stride
import com.openrunpod.algo.StrideEstimator
import com.openrunpod.algo.Vec3
import com.openrunpod.protocol.ImuConverter
import com.openrunpod.protocol.PodProtocol
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** labels.txt 한 줄: 시각, 적용 시점 샘플 인덱스, 실측 속도, 표시 속도, 실제 경사, 표시 경사, 안정화 ms */
class LabelEvent(
    val index: Long,
    val labelKmh: Double?,
    val gradePct: Double?,
    val settleMs: Long?,
    val displayGradePct: Double? = null,
)

/**
 * labels.txt 내용.
 * voids: 라벨을 무효로 하는 샘플 구간. 보정 프로그램에서 단계를 다시 할 때, 버린 시도의 걸음이
 * 라벨이 붙은 채 남지 않도록 기록한다 (줄 형식: 시각,void,시작 인덱스,끝 인덱스).
 */
class Labels(
    val events: List<LabelEvent>,
    val voids: List<LongRange>,
) {
    fun isVoid(endIndex: Long) = voids.any { endIndex in it }

    internal val referenceGradePct get() = events.mapNotNull { it.gradePct?.takeIf(Double::isFinite) }.distinct().singleOrNull()

    companion object {
        val EMPTY = Labels(emptyList(), emptyList())
    }
}

object LabelLog {
    const val FILE = "labels.txt"

    fun line(
        timeMs: Long,
        index: Long,
        labelKmh: Double?,
        displayKmh: Double?,
        gradePct: Double?,
        displayGrade: Double?,
        settleMs: Long,
    ) = "$timeMs,$index,${labelKmh ?: ""},${displayKmh ?: ""},${gradePct ?: ""},${displayGrade ?: ""},$settleMs\n"

    fun voidLine(
        timeMs: Long,
        fromIndex: Long,
        toIndex: Long,
    ) = "$timeMs,void,$fromIndex,$toIndex\n"

    fun read(dir: File): Labels {
        val file = File(dir, FILE)
        if (!file.exists()) return Labels.EMPTY
        val events = ArrayList<LabelEvent>()
        val voids = ArrayList<LongRange>()
        for (l in file.readLines()) {
            val c = l.split(',')
            if (c.size < 3) continue
            if (c[1] == "void") {
                val a = c[2].toLongOrNull() ?: continue
                val b = c.getOrNull(3)?.toLongOrNull() ?: continue
                voids += a..b
                continue
            }
            val idx = c[1].toLongOrNull() ?: continue
            events += LabelEvent(
                idx, c[2].toDoubleOrNull(), c.getOrNull(4)?.toDoubleOrNull(),
                c.getOrNull(6)?.toLongOrNull(), c.getOrNull(5)?.toDoubleOrNull(),
            )
        }
        // 파일 순서가 곧 시간 순서. (기기가 재부팅해 인덱스가 0부터 다시 시작한 세션은 재처리에서 라벨이 어긋날 수 있음)
        return Labels(events, voids)
    }
}

/**
 * 저장된 raw.csv를 지금의 알고리즘으로 다시 처리해 strides.csv를 새로 만든다.
 * 알고리즘(적분, 정지 검출, 가속도계 보정)을 고친 뒤 예전 기록에 그대로 적용하려는 용도.
 * 실시간과 달리 세션 전체의 sync로 ODR을 먼저 확정하므로 앞부분 걸음도 정확한 ODR로 계산된다.
 *
 * Android 의존성이 없어서 PC에서 JVM 테스트로도 돌릴 수 있다.
 */
object SessionReplay {
    class Result(
        val strides: Int,
        val labeled: Int,
        val odrHz: Double,
    )

    fun run(
        dir: File,
        accelCal: AccelCalibration,
        defaultSettleMs: Long = 20_000,
        writeCsv: Boolean = true,
    ): Result {
        val raw = File(dir, "raw.csv")
        require(raw.exists()) { "raw.csv 없음: ${dir.name}" }

        // 1) ODR: 세션 전체 sync로 확정. 펌웨어 FIFO 오버런 위치도 같이 모음
        val overrunAt = ArrayList<Long>()
        val odr = estimateOdr(dir) { overrunAt += it }
        val dt = odr.dt
        val labels = LabelLog.read(dir)

        // 2) raw → 걸음
        val conv = ImuConverter(accelCal, readMetaGyroCal(dir))
        val est = StrideEstimator()
        val rows = ArrayList<Triple<Stride, Double?, Double?>>()
        var ov = 0
        val r6 = ShortArray(6)
        raw.useLines { lines ->
            lines.drop(1).forEach { l ->
                val c = l.split(',')
                if (c.size < 7) return@forEach
                val idx = c[0].toLongOrNull() ?: return@forEach
                for (k in 0 until 6) r6[k] = (c[k + 1].toIntOrNull() ?: return@forEach).toShort()
                while (ov < overrunAt.size && overrunAt[ov] <= idx) {
                    est.reset()
                    ov++
                }
                est.push(conv.sample(idx, r6, 0), dt)?.let { s ->
                    val (lab, grade) = labelFor(labels, s.endIndex, odr.odrHz, defaultSettleMs)
                    rows += Triple(s, lab, grade)
                }
            }
        }

        // 3) 기록 (처음 재처리할 때 실시간 결과를 strides_live.csv로 보존)
        if (writeCsv) {
            val out = File(dir, "strides.csv")
            val live = File(dir, "strides_live.csv")
            if (out.exists() && !live.exists()) replaceCsv(live) { out.copyTo(it, overwrite = true) }
            replaceCsv(out) { temp ->
                temp.bufferedWriter().use { w ->
                    w.write(StrideCsv.HEADER + "\n")
                    rows.forEach { (s, l, g) -> w.write(StrideCsv.line(s, l, g) + "\n") }
                }
            }
        }
        return Result(rows.size, rows.count { it.second != null }, odr.odrHz)
    }

    private fun replaceCsv(
        target: File,
        write: (File) -> Unit,
    ) {
        val temp = File.createTempFile(target.name, ".tmp", target.parentFile)
        try {
            write(temp)
            Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    /** 걸음이 확정된 시점에 유효한 라벨 (안정화 시간 안이면 없음) */
    private fun labelFor(
        labels: Labels,
        endIndex: Long,
        odrHz: Double,
        defaultSettleMs: Long,
    ): Pair<Double?, Double?> {
        if (labels.isVoid(endIndex)) return null to null
        val ev = labels.events.lastOrNull { it.index <= endIndex } ?: return null to null
        val kmh = ev.labelKmh ?: return null to null
        val settleSamples = (ev.settleMs ?: defaultSettleMs) / 1000.0 * odrHz
        if (endIndex - ev.index < settleSamples) return null to null
        return kmh / 3.6 to ev.gradePct
    }

    internal fun meta(
        dir: File,
        key: String,
    ): String? =
        File(dir, "meta.txt")
            .takeIf { it.exists() }
            ?.readLines()
            ?.firstOrNull { it.startsWith("$key=") }
            ?.substringAfter('=')

    internal fun estimateOdr(dir: File, onOverrun: (Long) -> Unit = {}): OdrEstimator {
        require(meta(dir, "unsupported_odr_hz") == null) { "800Hz대 IMU 기록만 지원합니다." }
        val recordedHz = readMetaOdr(dir)
        val odr = OdrEstimator(recordedHz ?: PodProtocol.NOMINAL_ODR_HZ)
        File(dir, "sync.csv").takeIf { it.exists() }?.useLines { lines ->
            var lastIdx = -1L
            lines.drop(1).forEach { l ->
                val c = l.split(',')
                if (c.size < 4) return@forEach
                val flags = c[1].toIntOrNull() ?: 0
                val idx = c[2].toLongOrNull() ?: return@forEach
                val t = c[3].toLongOrNull() ?: return@forEach
                if (lastIdx >= 0 && idx + 1000 < lastIdx) odr.reset() // 기기 재부팅
                lastIdx = idx
                odr.add(idx, t)
                if (flags and PodProtocol.FLAG_FIFO_OVERRUN != 0) onOverrun(idx)
            }
        }
        val observed = odr.measuredHz ?: recordedHz
        require(observed != null && PodProtocol.supportsSourceOdr(observed)) {
            "800Hz대 IMU 기록만 지원합니다. (${observed ?: "ODR 정보 없음"} Hz)"
        }
        return odr
    }

    private fun readMetaOdr(dir: File): Double? = meta(dir, "odr_hz_at_start")?.toDoubleOrNull()

    /** 기록 당시의 가속도계 보정 (meta.txt). 없거나 "none"이면 null */
    fun readMetaAccelCal(dir: File): AccelCalibration? = meta(dir, "accel_cal")?.let(::parseAccelCal)

    fun readMetaGyroCal(dir: File): GyroCalibration? = parseGyroCal(meta(dir, "gyro_cal"))

    fun formatGyroCal(c: GyroCalibration?): String = c?.let {
        listOf(it.bias, it.x, it.y, it.z).joinToString(";") { v -> "${v.x},${v.y},${v.z}" }
    } ?: "none"

    fun parseGyroCal(s: String?): GyroCalibration? {
        val groups = s?.split(';') ?: return null
        if (groups.size != 4) return null
        val vectors = groups.map { group ->
            val n = group.split(',').map { it.toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null }
            if (n.size != 3) return null
            Vec3(n[0], n[1], n[2])
        }
        return GyroCalibration(vectors[0], vectors[1], vectors[2], vectors[3])
    }

    fun formatAccelCal(c: AccelCalibration?): String =
        c?.let {
            "bias=${it.bias.x};${it.bias.y};${it.bias.z} scale=${it.scale.x};${it.scale.y};${it.scale.z}"
        } ?: "none"

    fun parseAccelCal(s: String): AccelCalibration? {
        fun vec(key: String): Vec3? {
            val v =
                Regex("$key=([^ ]+)")
                    .find(s)
                    ?.groupValues
                    ?.get(1)
                    ?.split(';')
                    ?.mapNotNull { it.toDoubleOrNull() }
            return if (v != null && v.size == 3) Vec3(v[0], v[1], v[2]) else null
        }
        return AccelCalibration(vec("bias") ?: return null, vec("scale") ?: return null, 0.0, 0)
    }
}
