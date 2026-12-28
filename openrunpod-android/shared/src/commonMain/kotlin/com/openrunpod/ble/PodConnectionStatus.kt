package com.openrunpod.ble

internal data class PodConnectionStatus(
    val connected: Boolean = false,
    val busy: Boolean = false,
    val text: String,
    val battery: PodBatteryStatus? = null,
    val isBle: Boolean = false,
    val bleSamplesPerSecond: Double? = null,
) {
    val active get() = connected || busy
}

internal data class PodBatteryStatus(val percent: Int?, val usbPowered: Boolean, val charging: Boolean) {
    companion object {
        fun decode(value: ByteArray): PodBatteryStatus? {
            if (value.size != 2) return null
            val percent = value[0].toInt() and 0xff
            val flags = value[1].toInt()
            if (percent !in 0..100 && percent != 255) return null
            if (flags !in 0..3 || flags == 2) return null
            return PodBatteryStatus(percent.takeIf { it <= 100 }, flags and 1 != 0, flags and 2 != 0)
        }
    }
}
