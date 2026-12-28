package com.openrunpod.algo

import com.openrunpod.platform.toDegrees
import com.openrunpod.platform.toRadians
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt
import kotlin.math.tan

/** Faces refer to the phone's native sensor axes, independent of screen rotation. */
enum class LevelFace { FACE_UP, FACE_DOWN, LEFT, RIGHT, TOP, BOTTOM }

data class LevelZero(val x: Double = 0.0, val y: Double = 0.0)

data class LevelReading(val face: LevelFace, val x: Double, val y: Double) {
    val flat: Boolean get() = face == LevelFace.FACE_UP || face == LevelFace.FACE_DOWN

    fun corrected(zero: LevelZero) = copy(x = x - zero.x, y = y - zero.y)

    /** Screen coordinates: x to the right, y toward the top. Rotation is 0..3. */
    fun screen(rotation: Int): Pair<Double, Double> = when (rotation) {
        1 -> y to -x
        2 -> -x to -y
        3 -> -y to x
        else -> x to y
    }

    // An edge uses only the axis along the supporting edge; out-of-plane lean is ignored.
    fun edgeAngle(rotation: Int): Double {
        val (sx, sy) = screen(rotation)
        val nativeX = face == LevelFace.TOP || face == LevelFace.BOTTOM
        return if (nativeX == (rotation % 2 == 0)) sx else sy
    }
}

fun levelGradePercent(degrees: Double): Double = tan(toRadians(degrees)) * 100.0

/** Track how long the pod stays level during one automatic calibration attempt. */
internal class PodAutoCalibrationGate {
    private var levelSinceMs: Long? = null
    private var lastSampleMs = 0L

    fun update(reading: LevelReading?, timeMs: Long): Long {
        if (reading?.face != LevelFace.FACE_UP ||
            !(abs(reading.x) <= 0.1 && abs(reading.y) <= 0.1)
        ) {
            reset()
            return 0L
        }
        val start = levelSinceMs.takeIf { timeMs > lastSampleMs && timeMs - lastSampleMs <= 250 } ?: timeMs
        levelSinceMs = start
        lastSampleMs = timeMs
        return (timeMs - start).coerceAtMost(REQUIRED_MS)
    }

    fun reset() {
        levelSinceMs = null
        lastSampleMs = 0L
    }

    companion object {
        const val REQUIRED_MS = 3_000L
    }
}

/** Pure sensor geometry and stability gate, also used for calibration. */
class LevelMeter {
    private var face: LevelFace? = null
    private val recent = ArrayDeque<Pair<Long, LevelReading>>()

    fun update(x: Double, y: Double, z: Double, timeMs: Long): LevelReading? {
        val magnitude = sqrt(x * x + y * y + z * z)
        if (!magnitude.isFinite() || magnitude !in 7.0..12.5) {
            recent.clear()
            return null
        }
        val wasFlat = face == LevelFace.FACE_UP || face == LevelFace.FACE_DOWN
        val flat = abs(z) / magnitude >= if (wasFlat) 0.65 else 0.78
        val nextFace = if (flat) {
            if (z >= 0) LevelFace.FACE_UP else LevelFace.FACE_DOWN
        } else {
            val wasX = face == LevelFace.LEFT || face == LevelFace.RIGHT
            val useX = if (wasX) abs(x) * 1.15 >= abs(y) else abs(x) > abs(y) * 1.15
            if (useX) {
                if (x >= 0) LevelFace.LEFT else LevelFace.RIGHT
            } else {
                if (y >= 0) LevelFace.BOTTOM else LevelFace.TOP
            }
        }
        val reading = when (nextFace) {
            LevelFace.FACE_UP, LevelFace.FACE_DOWN -> LevelReading(
                nextFace, toDegrees(atan2(x, abs(z))), toDegrees(atan2(y, abs(z))),
            )
            LevelFace.LEFT, LevelFace.RIGHT -> LevelReading(nextFace, 0.0, toDegrees(atan2(y, abs(x))))
            LevelFace.TOP, LevelFace.BOTTOM -> LevelReading(nextFace, toDegrees(atan2(x, abs(y))), 0.0)
        }
        if (face != nextFace || recent.lastOrNull()?.let { timeMs - it.first > 250 || timeMs <= it.first } == true) {
            recent.clear()
        }
        face = nextFace
        recent.addLast(timeMs to reading)
        while (recent.isNotEmpty() && timeMs - recent.first().first > 1200) recent.removeFirst()
        return reading
    }

    /** Require a full second of stationary samples, and average rather than using one event. */
    fun calibration(): LevelZero? {
        if (recent.size < 10 || recent.last().first - recent.first().first < 1000) return null
        val xs = recent.map { it.second.x }
        val ys = recent.map { it.second.y }
        if (xs.max() - xs.min() > 0.3 || ys.max() - ys.min() > 0.3) return null
        return LevelZero(xs.average(), ys.average())
    }
}
