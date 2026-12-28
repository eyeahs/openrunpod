package com.openrunpod.pipeline

import com.openrunpod.ui.localized

import com.openrunpod.data.isStairActivity
import com.openrunpod.algo.Vec3
import com.openrunpod.data.IMU_SPEED_TRAINING_SOURCE
import com.openrunpod.data.LabelLog
import com.openrunpod.data.SessionReplay
import com.openrunpod.ml.RAW_WINDOWS_PER_CASE
import com.openrunpod.ml.RawSpeedCase
import com.openrunpod.ml.TreadmillIncline
import com.openrunpod.protocol.PodProtocol
import java.io.File

internal class ImuTrainingRecording(
    private val dir: File,
    private val acceptHistoricalWindowCounts: Boolean = false,
    respectTrainingExclusions: Boolean = false,
) {
    private data class Window(val first: Long, val last: Long, val seconds: Double)
    private data class Sample(val index: Long, val axes: ShortArray)

    init {
        require(!dir.isStairActivity() && SessionReplay.meta(dir, "source") == IMU_SPEED_TRAINING_SOURCE) { localized("6축 ML 학습 기록이 필요합니다.", "A six-axis ML training recording is required.") }
    }

    val labels = LabelLog.read(dir)
    val referenceGradePct get() = labels.referenceGradePct
    val treadmillIncline: TreadmillIncline? by lazy {
        val setting = SessionReplay.meta(dir, "treadmill_grade_pct")?.toDoubleOrNull()?.takeIf(Double::isFinite)
            ?: labels.events.mapNotNull { it.displayGradePct?.takeIf(Double::isFinite) }.distinct().singleOrNull()
        val angle = SessionReplay.meta(dir, "initial_incline_degrees")?.toDoubleOrNull()?.takeIf(Double::isFinite)
        when {
            setting == null -> null
            angle != null -> TreadmillIncline(angle, setting)
            else -> referenceGradePct?.let { TreadmillIncline.fromDeckOffset(it - setting, setting) }
        }
    }
    val corrections = SpeedCorrections(
        gyro = SessionReplay.meta(dir, "gyro_bias_rad_s")?.split(';')?.let { axes ->
            val values = axes.mapNotNull { it.toDoubleOrNull()?.takeIf(Double::isFinite) }
            if (axes.size == 3 && values.size == 3) Vec3(values[0], values[1], values[2]) else null
        },
        accel = SessionReplay.readMetaAccelCal(dir)?.takeIf { (bias, scale) ->
            listOf(bias.x, bias.y, bias.z).all(Double::isFinite) &&
                listOf(scale.x, scale.y, scale.z).all { it.isFinite() && it > 0.0 }
        },
        gyroCalibration = SessionReplay.readMetaGyroCal(dir),
    )

    private val windows = File(dir, "training_windows.csv").readLines().let { lines ->
        require(lines.firstOrNull() == "first_idx,last_idx,seconds" && lines.size >= 2 &&
            (acceptHistoricalWindowCounts || lines.size <= RAW_WINDOWS_PER_CASE + 1)) {
            localized("저장된 학습 구간 정보가 올바르지 않습니다.", "Invalid training window metadata.")
        }
        lines.drop(1).map { line ->
            val columns = line.split(',')
            val first = columns.getOrNull(0)?.toLongOrNull()
            val last = columns.getOrNull(1)?.toLongOrNull()
            val seconds = columns.getOrNull(2)?.toDoubleOrNull()
            require(columns.size == 3 && first != null && first >= 0 && last != null && last >= first && last - first <= 2500 &&
                seconds != null && seconds in 1.999..2.10) { localized("저장된 학습 구간 정보가 올바르지 않습니다.", "Invalid training window metadata.") }
            Window(first, last, seconds)
        }.also { windows ->
            require(windows.zipWithNext().all { (a, b) -> a.last < b.first }) { localized("저장된 학습 구간이 서로 겹칩니다.", "Saved training windows overlap.") }
        }
    }
    private val allowedRanges = if (respectTrainingExclusions) WorkoutBlockExclusions.importedAllowedRanges(dir) else null
    private fun allowed(window: Window) = allowedRanges?.any { window.first >= it.first && window.last <= it.last } ?: true
    val windowCount get() = windows.count(::allowed)

    /** Recover interval ODR from recorded duration and actual sample count, leaving gaps in the index. */
    fun forEachSample(
        requireContiguousWindows: Boolean = false,
        onWindowEnd: () -> Unit = {},
        consume: (index: Long, axes: ShortArray, dt: Double, gap: Boolean) -> Unit,
    ) {
        var previous: Long? = null
        var skipped = false
        File(dir, "raw.csv").bufferedReader().use { raw ->
            require(raw.readLine() == "idx,gx,gy,gz,ax,ay,az") { localized("원시 IMU 파일 형식이 올바르지 않습니다.", "Invalid raw IMU file.") }
            for (window in windows) {
                val samples = ArrayList<Sample>()
                var lastRead = window.first - 1
                while (lastRead < window.last) {
                    val columns = raw.readLine()?.split(',')
                    val index = columns?.firstOrNull()?.toLongOrNull()
                    require(columns?.size == 7 && index != null && index > lastRead && index <= window.last &&
                        (samples.isNotEmpty() || index == window.first)) {
                        localized("저장된 학습 구간과 원시 IMU 샘플이 일치하지 않습니다.", "Saved windows do not match the raw IMU samples.")
                    }
                    val axes = ShortArray(6) { axis ->
                        requireNotNull(columns[axis + 1].toShortOrNull()) { localized("원시 IMU 샘플 값이 올바르지 않습니다.", "Invalid raw IMU reading.") }
                    }
                    samples += Sample(index, axes)
                    lastRead = index
                }
                require(!requireContiguousWindows || samples.size.toLong() == window.last - window.first + 1) {
                    localized("연속된 학습 구간이 필요합니다.", "Continuous training windows are required.")
                }
                val dt = window.seconds / samples.size
                require(PodProtocol.supportsSourceInterval(dt)) { localized("800Hz대 IMU 학습 구간이 필요합니다.", "Training windows must use 750–920 Hz IMU input.") }
                if (!allowed(window)) {
                    skipped = true
                    continue
                }
                for ((index, axes) in samples) {
                    val gap = skipped || previous?.let { it + 1 != index } == true
                    skipped = false
                    consume(index, axes, dt, gap)
                    previous = index
                }
                onWindowEnd()
            }
            require(raw.readLine() == null) { localized("학습 구간에 속하지 않는 원시 IMU 샘플이 있습니다.", "Some raw IMU samples fall outside training windows.") }
        }
    }

    companion object {
        private val archiveName = Regex("""\d{8}_\d{6}_ml_([^_]+)_([^_]+)(?:_\d+)?""")

        fun isWalking(dir: File) = SessionReplay.meta(dir, "gait") == TreadmillGait.Walking.title

        fun purpose(dir: File): TreadmillCapture {
            val value = SessionReplay.meta(dir, "capture_purpose")
            return TreadmillCapture.entries.firstOrNull { it.name == value } ?: TreadmillCapture.Training
        }

        fun speedCase(name: String): RawSpeedCase? {
            val match = archiveName.matchEntire(name) ?: return null
            return RawSpeedCase.fromKey("${match.groupValues[1]}_${match.groupValues[2]}")
        }
    }
}
