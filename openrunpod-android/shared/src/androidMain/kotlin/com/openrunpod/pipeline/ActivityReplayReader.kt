package com.openrunpod.pipeline

import com.openrunpod.ui.localized

import com.openrunpod.algo.AccelCalibration
import com.openrunpod.algo.StrideEstimator
import com.openrunpod.data.IMU_SPEED_TRAINING_SOURCE
import com.openrunpod.data.LabelLog
import com.openrunpod.data.SessionReplay
import com.openrunpod.ml.ImuMetricPrediction
import com.openrunpod.ml.TreadmillIncline
import com.openrunpod.protocol.ImuConverter
import com.openrunpod.protocol.PodProtocol
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import kotlin.math.abs

internal object ActivityReplayReader {
    suspend fun replay(
        dir: File,
        mambaE23: MambaE23Model? = null,
        onPoint: ((SpeedReplayPoint) -> Unit)? = null,
    ): TrainingSpeedReplay {
        val context = currentCoroutineContext()
        val training = if (SessionReplay.meta(dir, "source") == IMU_SPEED_TRAINING_SOURCE) ImuTrainingRecording(dir) else null
        val labels = training?.labels ?: LabelLog.read(dir)
        fun metaNumber(key: String) = SessionReplay.meta(dir, key)?.toDoubleOrNull()?.takeIf(Double::isFinite)
        val reference = labels.events.map { it.labelKmh }.distinct().singleOrNull()?.takeIf { it.isFinite() && it > 0 }
        val recordedAngle = training?.treadmillIncline?.initialAngleDegrees ?: metaNumber("initial_incline_degrees")
        val angle = recordedAngle ?: 0.0
        val incline = training?.treadmillIncline ?: angle.let { initial ->
            metaNumber("treadmill_grade_pct")?.let { TreadmillIncline(initial, it) }
        }
        val converter = ImuConverter(
            SessionReplay.readMetaAccelCal(dir) ?: AccelCalibration.IDENTITY, SessionReplay.readMetaGyroCal(dir),
        )
        val temporalPoints = mutableListOf<SpeedReplayPoint>()
        fun emit(point: SpeedReplayPoint) {
            temporalPoints += point
            onPoint?.invoke(point)
        }
        var steps = 0
        var strideSeconds = 0.0
        var length = 0.0
        var contactMs = 0.0
        var contacts = 0
        var vertical = 0.0
        var verticalRatio = 0.0
        var trajectories = 0
        val estimator = StrideEstimator(onTrajectory = { trajectory ->
            vertical += trajectory.footVerticalExcursionM
            verticalRatio += trajectory.footVerticalExcursionM / (trajectory.stride.lengthM / 2) * 100
            trajectories++
        })
        val mambaWindow = mambaE23?.newWindow()
        var elapsed = 0.0
        var packetDeadline: Long? = null
        fun consume(index: Long, axes: ShortArray, dt: Double, seconds: Double, gap: Boolean) {
            context.ensureActive()
            elapsed = seconds
            if (gap) {
                estimator.reset()
                mambaWindow?.reset()
                emit(SpeedReplayPoint(seconds, null, isGap = true))
            }
            if (onPoint == null) estimator.push(converter.sample(index, axes, 0), dt)?.let { stride ->
                steps++
                strideSeconds += stride.timeSec
                length += stride.lengthM
                stride.groundContactMs?.let { contactMs += it; contacts++ }
            }
            if (mambaE23 != null && mambaWindow != null) {
                mambaWindow.push(axes, 0, dt)?.let { input ->
                    val estimate = runCatching { mambaE23.predict(mambaWindow.observation(input, packetDeadline)) }.getOrNull()
                    val metrics = estimate?.let { ImuMetricPrediction(it.actualGradePct(angle), null) }
                    emit(SpeedReplayPoint(seconds, estimate?.speedKmh, metrics))
                }
            }
        }
        if (training == null) {
            readSamples(dir, check = { context.ensureActive() }, onPacket = { packetDeadline = it }, consume = ::consume)
        } else {
            training.forEachSample { index, axes, dt, gap -> consume(index, axes, dt, elapsed + dt, gap) }
        }
        require(elapsed > 0) { localized("재생할 원시 IMU 샘플이 없습니다.", "No raw IMU samples to replay.") }
        val duration = maxOf(elapsed, (metaNumber("recording_duration_ms") ?: 0.0) / 1000)
        val targets = File(dir, WORKOUT_TARGETS).takeIf { it.isFile }?.useLines { lines ->
            lines.mapNotNull { line ->
                val seconds = (line.substringBefore(',').toLongOrNull() ?: return@mapNotNull null) / 1000.0
                if (seconds !in 0.0..duration) return@mapNotNull null
                val speed = line.substringAfter(',', "").toDoubleOrNull()?.takeIf { it in 0.0..9.0 }?.times(3.6)
                SpeedReplayPoint(seconds, speed)
            }.toList()
        }.orEmpty()
        val dynamics = if (steps == 0 || trajectories == 0) null else ZuptReplayDynamics(
            length / steps / 2,
            if (contacts > 0) contactMs / contacts else null,
            vertical / trajectories,
            verticalRatio / trajectories,
        )
        fun series(title: String, detail: String, points: List<SpeedReplayPoint>, withGrade: Boolean = false): SpeedReplaySeries {
            val speeds = points.mapNotNull { it.speedKmh }
            val grade = points.mapNotNull { it.metrics?.gradePct }.average().takeIf(Double::isFinite)
            return SpeedReplaySeries(
                title, detail, points, speeds.average().takeIf(Double::isFinite),
                reference?.takeIf { targets.isEmpty() }?.let { label ->
                    speeds.map { abs(it - label) }.average().takeIf(Double::isFinite)
                },
                localized("이 기록에서 속도를 산출하지 못했습니다.", "Could not estimate speed for this recording.").takeIf { speeds.isEmpty() },
                if (withGrade) ImuMetricPrediction(grade, null) else null,
            )
        }
        val angleDetail = if (recordedAngle == null) localized("기본 벨트 각도 기록이 없어 0°를 사용합니다.", "No base belt angle was recorded. Using 0°.") else
            localized("기록의 기본 벨트 각도를 사용합니다.", "Using the recorded base belt angle.")
        val trainingDetail = if (training != null) localized(" 앱에 포함된 모델로 재생하며, 별도 검증 점수는 아닙니다.", " This replay uses the current model and is separate from validation.") else ""
        val temporalSeries = series(
            localized("P121 속도 · E23-B4 경사", "P121 speed · E23-B4 grade"),
            localized("실시간과 같은 모델로 다시 계산합니다. $angleDetail$trainingDetail", "Recomputed with the live model. $angleDetail$trainingDetail"),
            temporalPoints, withGrade = true,
        )
        val series = listOf(
            if (mambaE23 == null) {
                temporalSeries.copy(unavailableReason = localized("P121 속도 · E23-B4 경사를 불러오지 못했습니다.", "Could not load P121 speed and E23-B4 grade."))
            } else temporalSeries,
        )
        return TrainingSpeedReplay(
            duration, reference.takeIf { targets.isEmpty() }, labels.referenceGradePct ?: incline?.actualGradePct,
            if (strideSeconds > 0) steps * 60 / strideSeconds else null, dynamics, series, incline, targets,
        )
    }

    internal fun readSamples(
        dir: File,
        check: () -> Unit,
        onPacket: (Long) -> Unit = {},
        consume: (Long, ShortArray, Double, Double, Boolean) -> Unit,
    ) {
        require(SessionReplay.meta(dir, "unsupported_odr_hz") == null) { localized("800Hz대 IMU 기록만 지원합니다.", "Use IMU recordings at 750–920 Hz.") }
        val timing = File(dir, "packet_timing.csv")
        File(dir, "raw.csv").bufferedReader().use { raw ->
            require(raw.readLine() == "idx,gx,gy,gz,ax,ay,az") { localized("원시 IMU 파일 형식이 올바르지 않습니다.", "Invalid raw IMU file.") }
            val axes = ShortArray(6)
            fun parse(line: String): Long {
                val fields = line.split(',')
                require(fields.size == 7) { localized("원시 IMU 샘플 형식이 올바르지 않습니다.", "Invalid raw IMU sample.") }
                for (axis in axes.indices) axes[axis] = fields[axis + 1].toShort()
                return fields[0].toLong()
            }
            var previous: Long? = null
            if (timing.isFile) {
                var lastEnd = 0.0
                timing.useLines { lines ->
                    for (line in lines.drop(1)) {
                        check()
                        val (firstField, countField, endField, dtField, gapField) = line.split(',')
                        val first = firstField.toLong()
                        val count = countField.toInt()
                        val end = endField.toDouble() / 1000
                        val dt = dtField.toDouble() / 1000
                        require(count in 1..1024 && end.isFinite() && PodProtocol.supportsSourceInterval(dt)) {
                            localized("800Hz대 IMU 패킷 시간 정보가 필요합니다.", "Packet timing data at 750–920 Hz is required.")
                        }
                        onPacket(endField.toDouble().toLong())
                        val start = end - count * dt
                        val gap = gapField.toBooleanStrict() || previous?.let { first != it + 1 || abs(start - lastEnd) > 0.25 } == true
                        var firstSample = true
                        repeat(count) { offset ->
                            val index = parse(requireNotNull(raw.readLine()) { localized("원시 IMU 샘플과 시간 정보가 일치하지 않습니다.", "Raw IMU samples and timestamps do not match.") })
                            require(index == first + offset) { localized("원시 IMU 샘플과 시간 정보가 일치하지 않습니다.", "Raw IMU samples and timestamps do not match.") }
                            val seconds = start + (offset + 1) * dt
                            if (seconds >= 0) {
                                consume(index, axes, dt, maxOf(lastEnd, seconds), gap && firstSample)
                                firstSample = false
                            }
                        }
                        previous = first + count - 1
                        lastEnd = maxOf(lastEnd, end)
                    }
                }
                require(raw.readLine() == null) { localized("원시 IMU 샘플과 시간 정보가 일치하지 않습니다.", "Raw IMU samples and timestamps do not match.") }
            } else {
                val overruns = ArrayDeque<Long>()
                val dt = SessionReplay.estimateOdr(dir) { overruns.addLast(it) }.dt
                var elapsed = 0.0
                raw.lineSequence().forEach { line ->
                    check()
                    val index = parse(line)
                    var gap = previous?.let { index != it + 1 } == true
                    while (overruns.firstOrNull()?.let { it <= index } == true) {
                        overruns.removeFirst()
                        gap = true
                    }
                    elapsed += dt
                    consume(index, axes, dt, elapsed, gap)
                    previous = index
                }
            }
        }
    }
}
