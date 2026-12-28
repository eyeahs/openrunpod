package com.openrunpod.ble

import com.openrunpod.usb.PodUsbClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/** A single IMU stream feeds the pipeline, whichever transport the user selects. */
internal class PodConnection(private val ble: PodBleClient, private val usb: PodUsbClient) {
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val usbSelected = MutableStateFlow(false)
    val status = combine(usbSelected, ble.status, usb.status) { useUsb, bleStatus, usbStatus ->
        if (useUsb) usbStatus else bleStatus
    }.stateIn(scope, SharingStarted.Eagerly, ble.status.value)

    fun connectBle() {
        if (usb.status.value.active) return
        usbSelected.value = false
        ble.connect()
    }

    fun connectUsb(startService: () -> Boolean) {
        if (ble.status.value.active) return
        usbSelected.value = true
        usb.connect(startService)
    }

    fun disconnect() {
        if (usbSelected.value) usb.disconnect() else ble.disconnect()
    }

    fun serviceStopped() {
        ble.disconnect()
        usb.serviceStopped()
    }

    fun hasUsbPermission() = usb.hasPermission()
}
