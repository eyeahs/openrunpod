package com.openrunpod.algo

/** Running moments let the same samples be evaluated against updated bias and gravity. */
internal class ContactEnergyWindow(private val size: Int) {
    private val samples = arrayOfNulls<ImuSample>(size)
    private val norms = DoubleArray(size)
    private var next = 0
    private var count = 0
    var acceleration = Vec3.ZERO
        private set
    var rotation = Vec3.ZERO
        private set
    private var rotationSquares = 0.0
    private var normSum = 0.0
    private var normSquares = 0.0

    val full get() = count == size

    fun push(sample: ImuSample) {
        samples[next]?.let { old ->
            val norm = norms[next]
            acceleration -= old.acc
            rotation -= old.gyro
            rotationSquares -= old.gyro.dot(old.gyro)
            normSum -= norm
            normSquares -= norm * norm
        } ?: run { count++ }

        val norm = sample.acc.norm()
        acceleration += sample.acc
        rotation += sample.gyro
        rotationSquares += sample.gyro.dot(sample.gyro)
        normSum += norm
        normSquares += norm * norm
        samples[next] = sample
        norms[next] = norm
        next = (next + 1) % size
    }

    fun energy(gyroBias: Vec3, gravity: Double, gyroLimit: Double, accelLimit: Double): Double {
        val gyroError = (rotationSquares - 2 * gyroBias.dot(rotation) + count * gyroBias.dot(gyroBias)).coerceAtLeast(0.0)
        val accelError = (normSquares - 2 * gravity * normSum + count * gravity * gravity).coerceAtLeast(0.0)
        return gyroError / (count * gyroLimit * gyroLimit) + accelError / (count * accelLimit * accelLimit)
    }

    fun reset() {
        samples.fill(null)
        next = 0
        count = 0
        acceleration = Vec3.ZERO
        rotation = Vec3.ZERO
        rotationSquares = 0.0
        normSum = 0.0
        normSquares = 0.0
    }
}
