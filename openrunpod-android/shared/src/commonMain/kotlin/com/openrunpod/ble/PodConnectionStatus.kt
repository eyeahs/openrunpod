package com.openrunpod.ble

import com.openrunpod.ui.localized

internal data class PodConnectionStatus(
    val connected: Boolean = false,
    val busy: Boolean = false,
    private val message: String? = null,
    private val mtu: Int? = null,
    val battery: PodBatteryStatus? = null,
    val isBle: Boolean = false,
    val bleSamplesPerSecond: Double? = null,
) {
    val active get() = connected || busy
    val text: String get() = when {
        message != null -> message
        !connected -> localized("연결 안 됨", "Disconnected")
        !isBle -> localized("USB 연결됨", "USB connected")
        else -> localized("연결됨 (MTU $mtu)", "Connected (MTU $mtu)")
    }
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
