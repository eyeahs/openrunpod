package com.openrunpod.algo

import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class Vec3(
    val x: Double,
    val y: Double,
    val z: Double,
) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)

    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)

    operator fun times(s: Double) = Vec3(x * s, y * s, z * s)

    fun dot(o: Vec3) = x * o.x + y * o.y + z * o.z

    fun cross(o: Vec3) = Vec3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)

    fun norm() = sqrt(x * x + y * y + z * z)

    fun normalized(): Vec3 = norm().let { if (it > 0) this * (1.0 / it) else this }

    companion object {
        val ZERO = Vec3(0.0, 0.0, 0.0)
        val EZ = Vec3(0.0, 0.0, 1.0)
    }
}

/** Unit quaternion (w, x, y, z) rotating from body to navigation coordinates */
data class Quat(
    val w: Double,
    val x: Double,
    val y: Double,
    val z: Double,
) {
    operator fun times(q: Quat) =
        Quat(
            w * q.w - x * q.x - y * q.y - z * q.z,
            w * q.x + x * q.w + y * q.z - z * q.y,
            w * q.y - x * q.z + y * q.w + z * q.x,
            w * q.z + x * q.y - y * q.x + z * q.w,
        )

    fun normalized(): Quat {
        val n = sqrt(w * w + x * x + y * y + z * z)
        return Quat(w / n, x / n, y / n, z / n)
    }

    /** v_nav = q ⊗ v_body ⊗ q* */
    fun rotate(v: Vec3): Vec3 {
        val u = Vec3(x, y, z)
        val t = u.cross(v) * 2.0
        return v + t * w + u.cross(t)
    }

    fun conjugate() = Quat(w, -x, -y, -z)

    /** Integrate body angular velocity ω (rad/s) over dt: q ← q ⊗ exp(ω dt / 2) */
    fun integrate(
        omega: Vec3,
        dt: Double,
    ): Quat {
        val rate = omega.norm()
        val angle = rate * dt
        if (angle < 1e-12) return this
        val s = sin(angle / 2) / rate
        return (this * Quat(cos(angle / 2), omega.x * s, omega.y * s, omega.z * s)).normalized()
    }

    companion object {
        val IDENTITY = Quat(1.0, 0.0, 0.0, 0.0)

        /** Shortest rotation from unit vector from to unit vector to */
        fun fromTo(
            from: Vec3,
            to: Vec3,
        ): Quat {
            val a = from.normalized()
            val b = to.normalized()
            val d = a.dot(b)
            if (d < -0.999999) {
                var axis = Vec3(1.0, 0.0, 0.0).cross(a)
                if (axis.norm() < 1e-6) axis = Vec3(0.0, 1.0, 0.0).cross(a)
                axis = axis.normalized()
                return Quat(0.0, axis.x, axis.y, axis.z)
            }
            val c = a.cross(b)
            return Quat(1.0 + d, c.x, c.y, c.z).normalized()
        }

        fun axisAngle(
            axis: Vec3,
            angle: Double,
        ): Quat {
            val a = axis.normalized()
            val s = sin(angle / 2)
            return Quat(cos(angle / 2), a.x * s, a.y * s, a.z * s)
        }
    }
}
