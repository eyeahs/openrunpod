package com.openrunpod.usb

import com.openrunpod.ui.localized

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.Closeable
import java.io.IOException

/** CDC ACM on the XIAO nRF52840 Sense's native USB interface. */
internal class UsbCdcPort private constructor(
    private val connection: UsbDeviceConnection,
    private val control: UsbInterface,
    private val data: UsbInterface,
    private val input: UsbEndpoint,
    private val output: UsbEndpoint,
) : Closeable {
    fun read(buffer: ByteArray): Int = connection.bulkTransfer(input, buffer, buffer.size, READ_TIMEOUT_MS)

    fun write(bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val written = connection.bulkTransfer(output, bytes, offset, bytes.size - offset, CONTROL_TIMEOUT_MS)
            if (written <= 0) throw IOException(localized("USB 전송이 중단됐습니다.", "USB transfer interrupted."))
            offset += written
        }
    }

    private fun setLineState(value: Int) = connection.controlTransfer(
        CDC_INTERFACE_OUT, SET_CONTROL_LINE_STATE, value, control.id, null, 0, CONTROL_TIMEOUT_MS,
    )

    override fun close() {
        try {
            setLineState(0)
            connection.releaseInterface(data)
            connection.releaseInterface(control)
        } finally {
            connection.close()
        }
    }

    companion object {
        private const val CDC_INTERFACE_OUT = 0x21
        private const val SET_LINE_CODING = 0x20
        private const val SET_CONTROL_LINE_STATE = 0x22
        private const val DTR_AND_RTS = 3
        private const val CONTROL_TIMEOUT_MS = 500
        private const val READ_TIMEOUT_MS = 150
        private const val XIAO_VENDOR = 0x2886
        private const val XIAO_SENSE_PRODUCT = 0x8045
        private val lineCoding115200 = byteArrayOf(0x00, 0xC2.toByte(), 0x01, 0x00, 0, 0, 8)

        fun isPod(device: UsbDevice) = device.vendorId == XIAO_VENDOR && device.productId == XIAO_SENSE_PRODUCT

        fun open(manager: UsbManager, device: UsbDevice): UsbCdcPort {
            val interfaces = (0 until device.interfaceCount).map(device::getInterface)
            val control = interfaces.firstOrNull {
                it.interfaceClass == UsbConstants.USB_CLASS_COMM && it.interfaceSubclass == 2
            } ?: throw IOException(localized("포드의 USB 시리얼 인터페이스를 찾지 못했습니다.", "Pod USB serial interface not found."))
            val data = interfaces.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA }
                ?: throw IOException(localized("포드의 USB 데이터 인터페이스를 찾지 못했습니다.", "Pod USB data interface not found."))
            val input = data.bulkEndpoint(UsbConstants.USB_DIR_IN)
            val output = data.bulkEndpoint(UsbConstants.USB_DIR_OUT)
            val connection = manager.openDevice(device) ?: throw IOException(localized("포드의 USB 포트를 열지 못했습니다.", "Could not open the pod USB port."))
            try {
                if (!connection.claimInterface(control, true) || !connection.claimInterface(data, true)) {
                    throw IOException(localized("포드의 USB 포트를 사용할 수 없습니다.", "Pod USB port unavailable."))
                }
                val port = UsbCdcPort(connection, control, data, input, output)
                val configured = connection.controlTransfer(
                    CDC_INTERFACE_OUT, SET_LINE_CODING, 0, control.id, lineCoding115200, lineCoding115200.size, CONTROL_TIMEOUT_MS,
                )
                if (configured != lineCoding115200.size || port.setLineState(DTR_AND_RTS) < 0) {
                    throw IOException(localized("포드의 USB 시리얼을 설정하지 못했습니다.", "Could not configure USB serial."))
                }
                return port
            } catch (failure: Exception) {
                connection.close()
                throw failure
            }
        }

        private fun UsbInterface.bulkEndpoint(direction: Int): UsbEndpoint =
            (0 until endpointCount).asSequence().map(::getEndpoint).firstOrNull {
                it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == direction
            } ?: throw IOException(localized("포드의 USB 데이터 채널을 찾지 못했습니다.", "Pod USB data channel not found."))
    }
}
