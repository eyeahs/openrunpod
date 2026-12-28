package com.openrunpod

import com.openrunpod.algo.ImuSample
import com.openrunpod.algo.Quat
import com.openrunpod.algo.Vec3

/** Compares corrections for an independently annotated rest-to-rest move. */
internal object OfflineEndpointComparison {
    data class Result(val direct: Vec3, val zeroVelocity: Vec3, val gravityAndVelocity: Vec3) {
        fun estimates() = listOf(direct, zeroVelocity, gravityAndVelocity)
    }

    fun estimate(before: List<ImuSample>, move: List<ImuSample>, after: List<ImuSample>, dt: Double): Result {
        require(before.isNotEmpty() && after.isNotEmpty() && move.size >= 2 && dt.isFinite() && dt > 0)
        val reference = before.averageAcceleration()
        val endReference = after.averageAcceleration()
        require(reference.norm() > 1.0 && endReference.norm() > 1.0)
        val bias = before.fold(Vec3.ZERO) { sum, sample -> sum + sample.gyro } * (1.0 / before.size)
        val gravity = Vec3.EZ * reference.norm()
        var attitude = Quat.fromTo(reference, Vec3.EZ)
        var position = Vec3.ZERO
        var velocity = Vec3.ZERO
        var acceleration = attitude.rotate(move.first().acc) - gravity
        for ((previous, next) in move.zipWithNext()) {
            attitude = attitude.integrate((previous.gyro + next.gyro) * 0.5 - bias, dt)
            val nextAcceleration = attitude.rotate(next.acc) - gravity
            val nextVelocity = velocity + (acceleration + nextAcceleration) * (0.5 * dt)
            position += (velocity + nextVelocity) * (0.5 * dt)
            acceleration = nextAcceleration
            velocity = nextVelocity
        }
        val duration = (move.size - 1) * dt
        val zeroVelocity = position - velocity * (duration * 0.5)
        val gravityError = attitude.rotate(endReference.normalized() * gravity.z) - gravity
        // End zero velocity and linearly growing acceleration error, as in the monitor replay.
        val gravityAndVelocity = zeroVelocity + gravityError * (duration * duration / 12.0)
        return Result(position, zeroVelocity, gravityAndVelocity)
    }

    private fun List<ImuSample>.averageAcceleration() =
        fold(Vec3.ZERO) { sum, sample -> sum + sample.acc } * (1.0 / size)
}
