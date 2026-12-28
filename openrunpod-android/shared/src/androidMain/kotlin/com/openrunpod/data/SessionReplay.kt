package com.openrunpod.data

import com.openrunpod.ui.localized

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

/** Each labels.txt row stores time, effective sample index, measured and displayed speeds, actual and displayed grades, and settling time in ms. */
class LabelEvent(
    val index: Long,
    val labelKmh: Double?,
    val gradePct: Double?,
    val settleMs: Long?,
    val displayGradePct: Double? = null,
)

/**
 * Contents of labels.txt.
 * Voids invalidate labels on discarded attempts when a calibration stage is repeated.
 * Each row contains time, void, start index and end index.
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
        // Read in file order. A reboot that resets indices mid-session can misalign replayed labels.
        return Labels(events, voids)
    }
}

/**
 * Rebuild strides.csv from raw.csv with the current algorithm.
 * Replay old sessions after changes to integration, stationary detection or accelerometer calibration.
 * Estimate ODR from all sync points first so even the earliest strides use the full-session estimate.
 *
 * Runs in JVM tests on a desktop without Android dependencies.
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
        require(raw.exists()) { localized("raw.csv 없음: ${dir.name}", "Missing raw.csv in ${dir.name}") }

        // 1. Fit ODR over the entire session and collect firmware FIFO overrun positions.
        val overrunAt = ArrayList<Long>()
        val odr = estimateOdr(dir) { overrunAt += it }
        val dt = odr.dt
        val labels = LabelLog.read(dir)

        // 2. Convert raw samples to strides.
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

        // 3. Save results. Preserve the original live output as strides_live.csv on the first replay.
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

    /** Label in effect when the stride was confirmed, or none during settling. */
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
        require(meta(dir, "unsupported_odr_hz") == null) { localized("800Hz대 IMU 기록만 지원합니다.", "Use IMU recordings at 750–920 Hz.") }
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
                if (lastIdx >= 0 && idx + 1000 < lastIdx) odr.reset() // Device reboot
                lastIdx = idx
                odr.add(idx, t)
                if (flags and PodProtocol.FLAG_FIFO_OVERRUN != 0) onOverrun(idx)
            }
        }
        val observed = odr.measuredHz ?: recordedHz
        require(observed != null && PodProtocol.supportsSourceOdr(observed)) {
            localized("800Hz대 IMU 기록만 지원합니다. (${observed ?: "ODR 정보 없음"} Hz)",
                "Only 750–920 Hz recordings are supported. (${observed ?: "unknown ODR"} Hz)")
        }
        return odr
    }

    private fun readMetaOdr(dir: File): Double? = meta(dir, "odr_hz_at_start")?.toDoubleOrNull()

    /** Accelerometer calibration recorded in meta.txt. Return null if missing or set to "none". */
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
