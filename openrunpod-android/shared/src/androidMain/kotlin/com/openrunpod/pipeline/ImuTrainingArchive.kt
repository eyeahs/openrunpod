package com.openrunpod.pipeline

import com.openrunpod.ui.localized

import com.openrunpod.data.IMU_SPEED_TRAINING_SOURCE
import com.openrunpod.data.LabelLog
import com.openrunpod.data.SessionRecorder
import com.openrunpod.data.SessionReplay
import com.openrunpod.data.SessionStore
import com.openrunpod.data.TrainingFoot
import com.openrunpod.ml.RawSpeedCase
import com.openrunpod.ml.TreadmillIncline
import com.openrunpod.protocol.PodProtocol
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Keep the complete capture alongside the samples used to learn the speed models. */
internal class ImuTrainingArchive(
    private val store: SessionStore,
    private val case: RawSpeedCase,
    private val incline: TreadmillIncline,
    private val speedMps: Double,
    private val corrections: SpeedCorrections,
    private val foot: TrainingFoot?,
    private val purpose: TreadmillCapture = TreadmillCapture.Training,
    private val gait: TreadmillGait? = null,
    private val workoutId: String? = null,
    private val gradeCaptureStep: GradeCaptureStep? = null,
    private val treadmillProgramId: String? = null,
) : ImuTrainingArchiveSink {
    private val samples = ArrayList<ShortArray>()
    private val indices = ArrayList<Long>()
    private var seconds = 0.0
    private var recorder: SessionRecorder? = null
    private var directory: File? = null
    private var completeRaw: BufferedWriter? = null
    private var packetLog: BufferedWriter? = null
    private var lastPacketBytes: ByteArray? = null
    private var previousIndex: Long? = null
    private var recordedSeconds = 0.0
    private val startedAt = System.currentTimeMillis()

    override fun push(index: Long, raw: ShortArray, offset: Int, dt: Double) {
        val writer = completeRaw ?: openCompleteRaw()
        val row = StringBuilder(80).append(index)
        for (axis in 0 until 6) row.append(',').append(raw[offset + axis].toInt())
        writer.write(row.append(',').append(dt).append(',').append(foot?.value.orEmpty()).append('\n').toString())
        samples.add(raw.copyOfRange(offset, offset + 6))
        indices.add(index)
        seconds += dt
    }

    @OptIn(ExperimentalStdlibApi::class)
    override fun recordPacket(firstIndex: Long, bytes: ByteArray) {
        if (lastPacketBytes === bytes) return
        val writer = packetLog ?: File(checkNotNull(directory), "source_packets.csv").bufferedWriter().also {
            packetLog = it
            it.write("first_idx,payload_hex\n")
        }
        writer.write("$firstIndex,${bytes.toHexString()}\n")
        lastPacketBytes = bytes
    }

    override fun acceptWindow() {
        val first = indices.first()
        val rec = recorder ?: openAcceptedRaw(checkNotNull(directory)).also { recorder = it }
        for (i in samples.indices) rec.writeRaw(indices[i], samples[i], 0)
        File(rec.dir, "training_windows.csv").appendText("$first,${indices.last()},$seconds\n")
        if (previousIndex?.plus(1) != first) {
            File(rec.dir, LabelLog.FILE).appendText(label(first))
        }
        previousIndex = indices.last()
        recordedSeconds += seconds
        resetWindow()
    }

    override fun resetWindow() {
        samples.clear()
        indices.clear()
        seconds = 0.0
    }

    private fun label(index: Long) =
        LabelLog.line(startedAt, index, speedMps * 3.6, case.speed, incline.actualGradePct, incline.settingPct, 0)

    private fun openCompleteRaw(): BufferedWriter {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(startedAt))
        val staging = File(store.root, ".imu-training").apply { mkdirs() }
        val dir = Files.createTempDirectory(staging.toPath(), "${stamp}_ml_${case.key}_").toFile()
        directory = dir
        val writer = File(dir, "raw_all.csv").bufferedWriter()
        completeRaw = writer
        writer.write("idx,gx,gy,gz,ax,ay,az,dt_sec,foot\n")
        return writer
    }

    private fun openAcceptedRaw(directory: File): SessionRecorder {
        File(directory, "name.txt").writeText(if (workoutId == null) localized("6축 ML · ${case.title}", "6-axis ML · ${case.title}") else localized("인터벌 학습 · ${case.title}", "Interval training · ${case.title}"))
        File(directory, "training_windows.csv").writeText("first_idx,last_idx,seconds\n")
        return SessionRecorder(directory, mapOf(
            "recording_started_at_ms" to startedAt.toString(),
            "odr_hz_at_start" to (samples.size / seconds).toString(),
            "protocol_version" to PodProtocol.VERSION.toString(),
            "accel_cal" to SessionReplay.formatAccelCal(corrections.accel),
            "gyro_cal" to SessionReplay.formatGyroCal(corrections.gyroCalibration),
            "gyro_bias_rad_s" to (corrections.gyro?.let { "${it.x};${it.y};${it.z}" } ?: "none"),
            "initial_incline_degrees" to incline.initialAngleDegrees.toString(),
            "treadmill_grade_pct" to incline.settingPct.toString(),
            "source" to IMU_SPEED_TRAINING_SOURCE,
            "foot" to foot?.value.orEmpty(),
            "capture_purpose" to purpose.name,
            "gait" to (gait?.title ?: ""),
        ) + listOfNotNull(
            workoutId?.let { "source_workout_id" to it },
            treadmillProgramId?.let { "treadmill_program_id" to it },
        ).toMap() +
            gradeCaptureStep?.let { step ->
                mapOf(
                    "grade_capture_id" to step.capture.id,
                    "grade_capture_role" to step.role.key,
                    "grade_capture_step_index" to step.index.toString(),
                    "grade_capture_plan_key" to step.capture.planKey,
                    "grade_reference_speed_kmh" to step.capture.referenceSpeed.toString(),
                )
            }.orEmpty())
    }

    override fun close(publish: Boolean): String? {
        resetWindow()
        val dir = directory ?: return null
        val rec = recorder
        val raw = completeRaw
        recorder = null
        completeRaw = null
        directory = null
        try {
            try {
                if (publish) rec?.finishTiming((recordedSeconds * 1_000).toLong())
            } finally {
                try {
                    rec?.close()
                } finally {
                    try {
                        raw?.close()
                    } finally {
                        packetLog?.close()
                    }
                }
            }
            if (!publish || rec == null) return null
            val id = dir.name.substringBeforeLast('_')
            val destination = store.newSessionDir(id)
            try {
                Files.move(dir.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (failure: IOException) {
                destination.delete()
                throw failure
            }
            return destination.name
        } finally {
            dir.deleteRecursively()
        }
    }
}
