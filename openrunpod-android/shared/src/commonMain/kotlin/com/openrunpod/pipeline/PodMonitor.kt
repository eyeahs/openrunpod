package com.openrunpod.pipeline

import com.openrunpod.algo.AccelCalibrator
import com.openrunpod.algo.ImuSample
import com.openrunpod.algo.Quat
import com.openrunpod.algo.Vec3
import kotlin.math.abs
import kotlin.math.exp

internal const val MOTION_TRAIL_SECONDS = 2.0
internal const val MOTION_PLANE_SECONDS = 6.0

internal data class RawImuRow(
    val index: Long,
    val gx: Short,
    val gy: Short,
    val gz: Short,
    val ax: Short,
    val ay: Short,
    val az: Short,
)

internal data class MotionTracePoint(val position: Vec3, val ageSeconds: Float)

internal data class MotionTrail(
    val points: List<MotionTracePoint>,
    val receivedAtMs: Long,
    val planePoints: List<MotionTracePoint>,
)

internal data class PodMonitorState(
    val trail: MotionTrail? = null,
    val rawRows: List<RawImuRow> = emptyList(),
    val recoveringTrajectory: Boolean = false,
    val peakXMetres: Double = 0.0,
    val peakYMetres: Double = 0.0,
    val peakZMetres: Double = 0.0,
)

/** 파이프라인 스레드에서 포드 수신 데이터를 모니터링용으로만 유지한다. */
internal class PodMonitor {
    private data class Kinematics(val position: Vec3, val velocity: Vec3) {
        fun integrate(acceleration: Vec3, dt: Double): Kinematics {
            val nextVelocity = velocity + acceleration * dt
            return Kinematics(position + (velocity + nextVelocity) * (0.5 * dt), nextVelocity)
        }
    }

    private data class PositionSample(
        val time: Double,
        val position: Vec3,
        var anchored: Kinematics?,
        val acceleration: Vec3 = Vec3.ZERO,
        val dt: Double = 0.0,
        val attitude: Quat? = null,
        val estimatedPosition: Vec3 = position,
    )

    private val rawRows = ArrayDeque<RawImuRow>()
    private val motion = ArrayDeque<PositionSample>()
    private val rest = PodRestWindow()
    private val zero = PodZeroCalibration()
    val zeroStatus get() = zero.status

    private var time = 0.0
    private var position = Vec3.ZERO
    private var blockTrack = BlockMotionTracker(Vec3.ZERO)
    private var plotOrigin = Vec3.ZERO
    private var displayOffset = Vec3.ZERO
    private var velocity = Vec3.ZERO
    private var movingSince: Double? = null
    private var movementEvidenceSeconds = 0.0
    private var candidateAttitude: Quat? = null
    private var movementDetectedAt = 0.0
    private var movementStartUpInBody = Vec3.EZ
    private var lastMovementConfirmedAt = 0.0
    private var nearRestSeconds = 0.0
    private var movementOrigin = Vec3.ZERO
    private var filteredDisplacement = Vec3.ZERO
    private var filteredVelocityBaseline = Vec3.ZERO
    private var directTrackingEndsAt = 0.0
    private var anchored: Kinematics? = null
    private var orientation: Quat? = null
    private var gyroBias = Vec3.ZERO
    private var restingAcceleration = Vec3.ZERO
    private var gravity = Vec3.EZ * AccelCalibrator.G
    private var lastSampleReceivedAtMs = 0L
    private var lastTrail: MotionTrail? = null
    private var peakXMetres = 0.0
    private var peakYMetres = 0.0
    private var peakZMetres = 0.0

    fun awaitHardwareZero() = zero.awaitHardware()

    fun hardwareZeroResult(applied: Boolean, receivedAtMs: Long) {
        if (applied) {
            interruptTrajectory()
            position = Vec3.ZERO
            plotOrigin = Vec3.ZERO
            orientation = null
            lastTrail = null
            peakXMetres = 0.0
            peakYMetres = 0.0
            peakZMetres = 0.0
        }
        zero.hardwareResult(applied, receivedAtMs)
    }

    fun timeOutZeroCalibration() = zero.timeOut()

    fun push(sample: ImuSample, raw: ShortArray, offset: Int, dt: Double, receivedAtMs: Long = 0L) {
        lastSampleReceivedAtMs = receivedAtMs
        if (rawRows.size == RAW_LIMIT) rawRows.removeFirst()
        rawRows.addLast(
            RawImuRow(
                sample.index, raw[offset], raw[offset + 1], raw[offset + 2],
                raw[offset + 3], raw[offset + 4], raw[offset + 5],
            ),
        )

        if (sample.saturated) {
            interruptTrajectory()
            return
        }

        zero.push(sample, dt, receivedAtMs)?.let { reference ->
            applyRestReference(reference.acc, reference.gyro, Quat.IDENTITY)
            interruptTrajectory()
            position = Vec3.ZERO
            motion.addLast(PositionSample(time, position, null))
            lastTrail = null
            return
        }

        blockTrack.push(sample, dt, position, orientation ?: Quat.IDENTITY)?.let { estimate ->
            position = estimate.position
            if (estimate.reconciled) reanchorDisplay(position)
            time += dt
            motion.addLast(PositionSample(time, displayPosition(dt), null, estimatedPosition = position))
            while (time - motion.first().time > MOTION_PLANE_SECONDS + RECOVERY_REST_SECONDS) motion.removeFirst()
            return
        }

        if (motion.isEmpty()) {
            rest.add(sample, dt)
            if (rest.seconds >= AUTO_REST_SECONDS) {
                applyRestReference(rest, orientation ?: Quat.IDENTITY)
                motion.addLast(PositionSample(time, position, null))
            }
            return
        }

        val gyro = sample.gyro - gyroBias
        val prior = checkNotNull(orientation)
        val lowRotation = gyro.norm() < 0.08
        val quiet = lowRotation && (sample.acc - restingAcceleration).norm() < POD_REST_ACCEL_TOLERANCE
        val alreadyMoving = movingSince != null
        movementEvidenceSeconds = if (alreadyMoving || quiet) 0.0 else movementEvidenceSeconds + dt
        val motionConfirmed = movementEvidenceSeconds >= MOTION_CONFIRM_SECONDS
        val updated = when {
            alreadyMoving -> prior.integrate(gyro, dt)
            quiet -> prior
            else -> (candidateAttitude ?: prior).integrate(gyro, dt)
        }
        candidateAttitude = updated.takeIf { !alreadyMoving && !quiet && !motionConfirmed }
        if (alreadyMoving || motionConfirmed) orientation = updated
        val acceleration = updated.rotate(sample.acc) - gravity
        val nearRestReference = lowRotation && acceleration.norm() < POD_REST_ACCEL_TOLERANCE
        time += dt

        if (!alreadyMoving && quiet) {
            rest.add(sample, dt)
            if (rest.seconds >= REST_REFERENCE_REFRESH_SECONDS) {
                applyRestReference(rest, prior)
            }
        } else if (motionConfirmed) {
            rest.clear()
            movementOrigin = position
            filteredDisplacement = Vec3.ZERO
            filteredVelocityBaseline = Vec3.ZERO
            movementDetectedAt = time - movementEvidenceSeconds
            directTrackingEndsAt = movementDetectedAt + DIRECT_TRACKING_SECONDS
            movementStartUpInBody = prior.conjugate().rotate(Vec3.EZ)
            // 동작 감지 문턱을 넘기 전의 완만한 가속도 짧게 복원한다.
            val lookbackStart = maxOf(lastMovementConfirmedAt, time - dt - MOTION_START_LOOKBACK_SECONDS)
            val leadIn = motion.asReversed().takeWhile { it.time > lookbackStart }
            movingSince = leadIn.lastOrNull()?.let { it.time - it.dt } ?: (time - dt)
            var start = Kinematics(position, Vec3.ZERO)
            leadIn.asReversed().forEach { frame ->
                start = start.integrate(frame.acceleration, frame.dt)
                frame.anchored = start
            }
            anchored = start
        }
        val movementStart = movingSince
        if (movementStart != null) {
            if (lowRotation) rest.add(sample, dt) else rest.clear()

            // 속도나 자세 추정이 이미 틀어진 경우에도 원시 IMU 값이 안정되면 정지를 다시 잡는다.
            val speed = (anchored?.velocity ?: velocity).norm()
            nearRestSeconds = if (nearRestReference && speed < REST_SPEED_METRES_PER_SECOND) nearRestSeconds + dt else 0.0
            val confirmedRest = rest.seconds >= AUTO_REST_SECONDS && nearRestSeconds >= AUTO_REST_SECONDS
            val gravityMagnitudeStable = rest.seconds >= RECOVERY_REST_SECONDS &&
                abs(rest.acc.norm() - gravity.z) < REST_GRAVITY_MAGNITUDE_TOLERANCE
            if (confirmedRest || gravityMagnitudeStable) {
                // 작은 가속도에서 감속 중인 구간도 적분에 포함한다. 중력 기준이 틀어졌다면
                // 원시값이 안정되기 시작한 지점에서 끊어 가짜 가속도가 더해지는 것을 막는다.
                val stoppedAt = if (nearRestReference) time - dt else time - rest.seconds
                finishMovement(movementStart, stoppedAt, rest.acc)
                lastMovementConfirmedAt = time
                nearRestSeconds = 0.0
                applyRestReference(rest, updated)
            } else {
                // 실시간 추정에서 적분 오차가 누적되는 것을 제한한다.
                val memory = exp(-dt / DRIFT_TIME_CONSTANT_SECONDS)
                val nextVelocity = velocity * memory + acceleration * (DRIFT_TIME_CONSTANT_SECONDS * (1.0 - memory))
                val averageVelocity = (velocity + nextVelocity) * 0.5
                val filteredStep = (averageVelocity - filteredVelocityBaseline) * dt
                filteredVelocityBaseline = filteredVelocityBaseline * memory + averageVelocity * (1.0 - memory)
                filteredDisplacement += filteredStep
                velocity = nextVelocity
                val previousAnchor = anchored
                anchored = if (time - movementStart <= MOTION_PLANE_SECONDS + RECOVERY_REST_SECONDS) {
                    anchored?.integrate(acceleration, dt)
                } else {
                    null
                }
                val direct = anchored
                position += if (direct != null) {
                    // 전환 시에는 두 추정의 이동량을 섞어서 이미 표시한 위치를 이어 간다.
                    val difference = filteredDisplacement - (direct.position - movementOrigin)
                    val tiltChange = (updated.rotate(movementStartUpInBody) - Vec3.EZ).norm()
                    val estimateIsUncertain = tiltChange > DIRECT_TRACKING_TILT_LIMIT ||
                        time - movementDetectedAt > DIRECT_TRACKING_MAX_UNCHECKED_SECONDS
                    if (acceleration.norm() > DIRECT_TRACKING_MAX_ACCELERATION ||
                        estimateIsUncertain && difference.norm() > DIRECT_TRACKING_MAX_DIFFERENCE_METRES
                    ) {
                        directTrackingEndsAt = minOf(directTrackingEndsAt, time)
                    }
                    val progress = ((time - directTrackingEndsAt) / DIRECT_TRACKING_BLEND_SECONDS).coerceIn(0.0, 1.0)
                    val weight = progress * progress * (3.0 - 2.0 * progress)
                    val priorDirectPosition = if (motionConfirmed) null else previousAnchor?.position
                    val directStep = direct.position - (priorDirectPosition ?: movementOrigin)
                    directStep * (1.0 - weight) + filteredStep * weight
                } else {
                    filteredStep
                }
            }
        }

        motion.addLast(PositionSample(time, displayPosition(dt), anchored, acceleration, dt, updated, position))
        while (time - motion.first().time > MOTION_PLANE_SECONDS + RECOVERY_REST_SECONDS) motion.removeFirst()
    }

    private fun reanchorDisplay(corrected: Vec3) {
        displayOffset = (motion.lastOrNull()?.position ?: corrected) - corrected
    }

    private fun displayPosition(dt: Double): Vec3 {
        val remaining = displayOffset.norm()
        val step = DISPLAY_ALIGNMENT_METRES_PER_SECOND * dt
        displayOffset = if (remaining > step) displayOffset * (1.0 - step / remaining) else Vec3.ZERO
        return position + displayOffset
    }

    private fun applyRestReference(window: PodRestWindow, prior: Quat) {
        applyRestReference(window.acc, window.gyro, prior)
        window.clear()
    }

    private fun applyRestReference(acc: Vec3, gyro: Vec3, prior: Quat) {
        orientation = (Quat.fromTo(prior.rotate(acc), Vec3.EZ) * prior).normalized()
        gravity = Vec3.EZ * acc.norm()
        restingAcceleration = acc
        gyroBias = gyro
    }

    private fun finishMovement(start: Double, stoppedAt: Double, restingAcceleration: Vec3) {
        val stop = motion.lastOrNull { it.time <= stoppedAt + 1e-9 } ?: motion.first()
        val duration = stop.time - start
        val anchor = stop.anchored?.takeIf { duration > 0.0 && duration <= MOTION_PLANE_SECONDS }
        val driftDuration = (stop.time - movementDetectedAt).coerceAtLeast(0.0)
        // 끝 정지 자세에서 중력 제거 후 남은 성분으로, 운동 중 커진 자세 오차를 추정한다.
        val gravityLeak = if (anchor != null && driftDuration > 0.0) {
            stop.attitude?.let { attitude ->
                val residual = attitude.rotate(restingAcceleration.normalized() * gravity.z) - gravity
                // 끝 정지 판정에 약한 감속이 섞여도, 자이로가 본 기울기 변화보다 크게 보정하지 않는다.
                val tiltChange = (attitude.rotate(movementStartUpInBody) - Vec3.EZ).norm() * gravity.z
                val residualMagnitude = residual.norm()
                if (residualMagnitude > tiltChange) residual * (tiltChange / residualMagnitude) else residual
            } ?: Vec3.ZERO
        } else {
            Vec3.ZERO
        }
        // 변하는 중력 오차를 빼고, 나머지 끝 속도 오차는 일정한 가속도 오차로 보정한다.
        val constantError = if (anchor != null) {
            (anchor.velocity - gravityLeak * (0.5 * driftDuration)) * (1.0 / duration)
        } else {
            Vec3.ZERO
        }
        fun correctedPosition(estimate: Kinematics, at: Double): Vec3 {
            val elapsed = at - start
            val driftElapsed = (at - movementDetectedAt).coerceAtLeast(0.0)
            val gravityOffset = if (driftDuration > 0.0) {
                gravityLeak * (driftElapsed * driftElapsed * driftElapsed / (6.0 * driftDuration))
            } else {
                Vec3.ZERO
            }
            return estimate.position - constantError * (0.5 * elapsed * elapsed) - gravityOffset
        }

        val stoppedPosition = if (anchor != null) correctedPosition(anchor, stop.time) else stop.estimatedPosition
        reanchorDisplay(stoppedPosition)
        position = stoppedPosition
        velocity = Vec3.ZERO
        movingSince = null
        anchored = null
    }

    fun setPlotOriginHere(): PodMonitorState? {
        if (zeroStatus.busy) return null
        val sample = motion.lastOrNull() ?: return null
        plotOrigin = sample.position
        return snapshot(lastSampleReceivedAtMs)
    }

    fun snapshot(receivedAtMs: Long): PodMonitorState {
        val tracking = motion.isNotEmpty()
        if (tracking) {
            val frames = motion.toList()
            val recentStart = frames.indexOfFirst { time - it.time <= MOTION_TRAIL_SECONDS }
            val planeStart = frames.indexOfFirst { time - it.time <= MOTION_PLANE_SECONDS }
            val plane = frames.subList(planeStart, frames.size)
            plane.forEach { frame ->
                peakXMetres = maxOf(peakXMetres, abs(frame.position.x - plotOrigin.x))
                peakYMetres = maxOf(peakYMetres, abs(frame.position.y - plotOrigin.y))
                peakZMetres = maxOf(peakZMetres, abs(frame.position.z - plotOrigin.z))
            }
            lastTrail = MotionTrail(
                trace(frames.subList(recentStart, frames.size), PLOT_LIMIT),
                receivedAtMs,
                trace(plane, PLANE_PLOT_LIMIT),
            )
        }
        return PodMonitorState(
            trail = lastTrail,
            rawRows = rawRows.toList(),
            recoveringTrajectory = !tracking && rawRows.isNotEmpty(),
            peakXMetres = peakXMetres,
            peakYMetres = peakYMetres,
            peakZMetres = peakZMetres,
        )
    }

    private fun trace(frames: List<PositionSample>, limit: Int): List<MotionTracePoint> = buildList {
        val interval = (frames.size + limit - 2) / (limit - 1)
        frames.forEachIndexed { i, frame ->
            if (i % interval == 0 || i == frames.lastIndex) {
                add(MotionTracePoint(frame.position - plotOrigin, (time - frame.time).toFloat()))
            }
        }
    }

    fun interruptTrajectory() {
        position = motion.lastOrNull()?.position ?: position
        blockTrack = BlockMotionTracker(position)
        time = 0.0
        lastMovementConfirmedAt = 0.0
        nearRestSeconds = 0.0
        movementEvidenceSeconds = 0.0
        candidateAttitude = null
        velocity = Vec3.ZERO
        movingSince = null
        anchored = null
        rest.clear()
        zero.interrupt()
        displayOffset = Vec3.ZERO
        motion.clear()
    }

    /** 재연결 시 샘플을 비우고 앱 실행 중 넓어진 그래프 축은 유지한다. */
    fun reset() {
        interruptTrajectory()
        position = Vec3.ZERO
        blockTrack = BlockMotionTracker(position)
        plotOrigin = Vec3.ZERO
        zero.reset()
        orientation = null
        gyroBias = Vec3.ZERO
        lastTrail = null
        rawRows.clear()
    }

    private companion object {
        const val AUTO_REST_SECONDS = 0.25
        const val RECOVERY_REST_SECONDS = 0.75
        const val REST_REFERENCE_REFRESH_SECONDS = 1.50
        const val MOTION_CONFIRM_SECONDS = 0.032
        const val REST_SPEED_METRES_PER_SECOND = 0.05
        const val REST_GRAVITY_MAGNITUDE_TOLERANCE = 0.12
        const val DISPLAY_ALIGNMENT_METRES_PER_SECOND = 0.20
        const val DIRECT_TRACKING_TILT_LIMIT = 0.01
        const val DIRECT_TRACKING_MAX_UNCHECKED_SECONDS = 4.5
        const val MOTION_START_LOOKBACK_SECONDS = 0.50
        const val DRIFT_TIME_CONSTANT_SECONDS = 0.50
        const val DIRECT_TRACKING_SECONDS = MOTION_PLANE_SECONDS - MOTION_START_LOOKBACK_SECONDS
        const val DIRECT_TRACKING_BLEND_SECONDS = 0.25
        const val DIRECT_TRACKING_MAX_ACCELERATION = 10.0
        const val DIRECT_TRACKING_MAX_DIFFERENCE_METRES = 0.12
        const val RAW_LIMIT = 120
        const val PLOT_LIMIT = 96
        const val PLANE_PLOT_LIMIT = 192
    }
}
