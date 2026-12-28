package com.openrunpod.protocol

import com.openrunpod.platform.toRadians
import com.openrunpod.algo.AccelCalibration
import com.openrunpod.algo.AccelCalibrator
import com.openrunpod.algo.Vec3
import kotlin.math.roundToInt

/** Matches firmware protocol.h v1. */
object PodProtocol {
    const val SERVICE_UUID = "7a6b0001-3c1e-4b7d-9a4f-6f70656e7270"
    const val STREAM_UUID = "7a6b0002-3c1e-4b7d-9a4f-6f70656e7270"
    const val CALIBRATION_UUID = "7a6b0003-3c1e-4b7d-9a4f-6f70656e7270"
    const val STORED_ACCEL_OFFSET_UUID = "7a6b0004-3c1e-4b7d-9a4f-6f70656e7270"
    const val BATTERY_STATUS_UUID = "7a6b0005-3c1e-4b7d-9a4f-6f70656e7270"
    const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"

    const val VERSION = 1
    const val HEADER_LEN = 16
    const val SAMPLE_LEN = 12

    const val FLAG_FIFO_OVERRUN = 0x01
    const val FLAG_PACKET_DROP = 0x02
    const val FLAG_ACCEL_ZERO_APPLIED = 0x04
    const val FLAG_ACCEL_ZERO_FAILED = 0x08
    const val FLAG_ACCEL_OFFSET = 0x10
    const val FLAG_ACCEL_STORE_APPLIED = 0x20
    const val FLAG_ACCEL_STORE_FAILED = 0x40
    const val FLAG_ACCEL_OFFSET_PERSISTENT = 0x80
    const val CALIBRATE_ACCEL_ZERO: Byte = 0x01
    internal const val OFFSET_COUNTS_PER_STEP = 2
    const val ACCEL_OFFSET_TRAILER_LEN = 3

    const val NOMINAL_ODR_HZ = 833.0
    const val MIN_SOURCE_ODR_HZ = 750.0
    const val MAX_SOURCE_ODR_HZ = 920.0
    fun supportsSourceOdr(hz: Double) = hz in MIN_SOURCE_ODR_HZ..MAX_SOURCE_ODR_HZ
    fun supportsSourceInterval(seconds: Double) = seconds in (1.0 / MAX_SOURCE_ODR_HZ)..(1.0 / MIN_SOURCE_ODR_HZ)
    const val ACC_G_PER_LSB = 0.000488 // ±16 g
    const val GYRO_DPS_PER_LSB = 0.070 // ±2000 dps
    const val SATURATION_LSB = 32760

    internal fun accelOffsetCounts(step: Byte) = step.toInt() * OFFSET_COUNTS_PER_STEP
}

internal data class AccelOffsetSteps(val x: Byte, val y: Byte, val z: Byte) {
    fun bytes() = byteArrayOf(x, y, z)

    fun asBiasCalibration() = AccelCalibration.IDENTITY.copy(
        bias = Vec3(x.toDouble(), y.toDouble(), z.toDouble()) * -MPS2_PER_STEP,
    )

    companion object {
        private const val MPS2_PER_STEP = PodProtocol.OFFSET_COUNTS_PER_STEP * PodProtocol.ACC_G_PER_LSB * AccelCalibrator.G

        fun fromBias(bias: Vec3): AccelOffsetSteps? {
            val steps = listOf(bias.x, bias.y, bias.z).map { -it / MPS2_PER_STEP }
            if (steps.any { !it.isFinite() || it <= -127.5 || it >= 127.5 }) return null
            return AccelOffsetSteps(steps[0].roundToInt().toByte(), steps[1].roundToInt().toByte(), steps[2].roundToInt().toByte())
        }
    }
}

class StreamPacket(
    val flags: Int,
    val seq: Int,
    val firstSampleIndex: Long,
    val syncTimeUs: Long, // 32-bit micros() before wrap correction
    val syncSampleIndex: Long,
    /** n × 6 raw counts in gx, gy, gz, ax, ay, az order */
    val raw: ShortArray,
    private val accelOffsetSteps: ByteArray? = null,
) {
    val sampleCount: Int get() = raw.size / 6
    internal val persistentAccelOffset: AccelOffsetSteps?
        get() = accelOffsetSteps?.takeIf { flags and PodProtocol.FLAG_ACCEL_OFFSET_PERSISTENT != 0 }
            ?.let { AccelOffsetSteps(it[0], it[1], it[2]) }

    /** Restore samples in the sensor frame used by six-position calibration, training and replay. */
    internal fun rawBeforeHardwareOffset(): ShortArray {
        val steps = accelOffsetSteps ?: return raw
        return raw.copyOf().apply {
            for (offset in indices step 6) {
                for (axis in steps.indices) {
                    val i = offset + 3 + axis
                    if (kotlin.math.abs(this[i].toInt()) < PodProtocol.SATURATION_LSB) {
                        this[i] = (this[i] - PodProtocol.accelOffsetCounts(steps[axis]))
                            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                    }
                }
            }
        }
    }

    companion object {
        private fun readU16(bytes: ByteArray, offset: Int): Int =
            (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

        private fun readU32(bytes: ByteArray, offset: Int): Long =
            readU16(bytes, offset).toLong() or (readU16(bytes, offset + 2).toLong() shl 16)

        internal fun sampleCountIn(bytes: ByteArray): Int {
            if (bytes.size < PodProtocol.HEADER_LEN || bytes[0].toInt() and 0xFF != PodProtocol.VERSION) return 0
            val hasOffset = bytes[1].toInt() and PodProtocol.FLAG_ACCEL_OFFSET != 0
            val trailerLength = if (hasOffset) PodProtocol.ACCEL_OFFSET_TRAILER_LEN else 0
            val payload = bytes.size - PodProtocol.HEADER_LEN - trailerLength
            return if (payload < 0 || payload % PodProtocol.SAMPLE_LEN != 0) 0 else payload / PodProtocol.SAMPLE_LEN
        }

        fun parse(bytes: ByteArray): StreamPacket? {
            if (bytes.size < PodProtocol.HEADER_LEN) return null
            if (bytes[0].toInt() and 0xFF != PodProtocol.VERSION) return null
            val flags = bytes[1].toInt() and 0xFF
            val seq = readU16(bytes, 2)
            val first = readU32(bytes, 4)
            val syncT = readU32(bytes, 8)
            val syncIdx = readU32(bytes, 12)
            val hasOffset = flags and PodProtocol.FLAG_ACCEL_OFFSET != 0
            val trailerLength = if (hasOffset) PodProtocol.ACCEL_OFFSET_TRAILER_LEN else 0
            val payload = bytes.size - PodProtocol.HEADER_LEN - trailerLength
            if (payload < 0 || hasOffset && payload % PodProtocol.SAMPLE_LEN != 0) return null
            val n = payload / PodProtocol.SAMPLE_LEN
            val raw = ShortArray(n * 6) { readU16(bytes, PodProtocol.HEADER_LEN + it * 2).toShort() }
            val offset = if (hasOffset) bytes.copyOfRange(bytes.size - trailerLength, bytes.size) else null
            return StreamPacket(flags, seq, first, syncT, syncIdx, raw, offset)
        }
    }
}

/** Convert six raw counts to physical units and apply the same accelerometer calibration for live and replay. */
class ImuConverter(
    var accelCal: com.openrunpod.algo.AccelCalibration = com.openrunpod.algo.AccelCalibration.IDENTITY,
    var gyroCal: com.openrunpod.algo.GyroCalibration? = null,
) {
    private val accScale = PodProtocol.ACC_G_PER_LSB * 9.80665
    private val gyroScale = toRadians(PodProtocol.GYRO_DPS_PER_LSB)

    fun sample(
        index: Long,
        r: ShortArray,
        o: Int,
    ): com.openrunpod.algo.ImuSample {
        var sat = false
        for (k in 0 until 6) if (kotlin.math.abs(r[o + k].toInt()) >= PodProtocol.SATURATION_LSB) sat = true
        val gyro = com.openrunpod.algo.Vec3(r[o] * gyroScale, r[o + 1] * gyroScale, r[o + 2] * gyroScale)
        return com.openrunpod.algo.ImuSample(
            index = index,
            gyro = gyroCal?.apply(gyro) ?: gyro,
            acc = accelCal.apply(com.openrunpod.algo.Vec3(r[o + 3] * accScale, r[o + 4] * accScale, r[o + 5] * accScale)),
            saturated = sat,
        )
    }

    /** Uncorrected acceleration for six-position calibration */
    fun rawAcc(
        r: ShortArray,
        o: Int,
    ) = com.openrunpod.algo.Vec3(r[o + 3] * accScale, r[o + 4] * accScale, r[o + 5] * accScale)
}
