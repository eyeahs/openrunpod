package com.openrunpod.ble

import com.openrunpod.algo.HeartRateReading

data class HeartRateDevice(
    val address: String,
    val name: String,
)

sealed interface HeartRateScanState {
    data object Idle : HeartRateScanState

    data class Searching(
        val devices: List<HeartRateDevice> = emptyList(),
    ) : HeartRateScanState

    data class Finished(
        val devices: List<HeartRateDevice>,
    ) : HeartRateScanState

    data class Failed(
        val message: String,
    ) : HeartRateScanState
}

sealed interface HeartRateState {
    data object Idle : HeartRateState

    data class Connecting(
        val device: HeartRateDevice,
    ) : HeartRateState

    data class Connected(
        val device: HeartRateDevice,
        val reading: HeartRateReading? = null,
        val history: List<HeartRateReading> = emptyList(),
    ) : HeartRateState

    data class Reconnecting(
        val device: HeartRateDevice,
    ) : HeartRateState

    data class Failed(
        val message: String,
    ) : HeartRateState
}

val HeartRateState.active: Boolean
    get() = this is HeartRateState.Connecting || this is HeartRateState.Connected || this is HeartRateState.Reconnecting
