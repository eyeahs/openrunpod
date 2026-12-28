package com.openrunpod.ble

import com.openrunpod.ui.localized

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import com.openrunpod.algo.HeartRateHistory
import com.openrunpod.algo.HeartRateReading
import com.openrunpod.protocol.HeartRateMeasurement
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/** Use a separate GATT connection for the heart rate monitor selected from the scan results. */
@SuppressLint("MissingPermission")
class HeartRateClient(
    private val context: Context,
    private val onReading: (HeartRateReading) -> Unit,
) {
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val mutableState = MutableStateFlow<HeartRateState>(HeartRateState.Idle)
    val state = mutableState.asStateFlow()
    private val mutableScan = MutableStateFlow<HeartRateScanState>(HeartRateScanState.Idle)
    val scan = mutableScan.asStateFlow()
    private val devices = linkedMapOf<String, HeartRateDevice>()
    private val history = HeartRateHistory()
    private var scanCallback: ScanCallback? = null
    private var gatt: BluetoothGatt? = null
    private var selected: HeartRateDevice? = null
    private var retries = 0

    fun startScan() =
        onMain {
            stopScanNow()
            devices.clear()
            val scanner =
                try {
                    manager?.adapter?.bluetoothLeScanner
                } catch (_: SecurityException) {
                    scanFailure(localized("블루투스 권한을 확인하세요.", "Check Bluetooth permissions."))
                    return@onMain
                }
            if (scanner == null) {
                mutableScan.value = HeartRateScanState.Failed(localized("블루투스를 켜세요.", "Turn on Bluetooth."))
                return@onMain
            }
            val callback =
                object : ScanCallback() {
                    override fun onScanResult(
                        callbackType: Int,
                        result: ScanResult,
                    ) = onMain {
                        if (scanCallback !== this) return@onMain
                        runCatching {
                            val device =
                                HeartRateDevice(
                                    result.device.address,
                                    result.scanRecord?.deviceName ?: result.device.name ?: localized("심박계", "Heart rate monitor"),
                                )
                            devices[device.address] = device
                            mutableScan.value = HeartRateScanState.Searching(devices.values.toList())
                        }.onFailure { scanFailure(localized("블루투스 권한을 확인하세요.", "Check Bluetooth permissions.")) }
                    }

                    override fun onScanFailed(errorCode: Int) =
                        onMain {
                            if (scanCallback === this) scanFailure(localized("검색 실패 ($errorCode)", "Scan failed ($errorCode)"))
                        }
                }
            try {
                scanCallback = callback
                mutableScan.value = HeartRateScanState.Searching()
                scanner.startScan(
                    listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()),
                    ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                    callback,
                )
                main.postDelayed(scanTimeout, 15_000)
            } catch (_: SecurityException) {
                scanFailure(localized("블루투스 권한을 확인하세요.", "Check Bluetooth permissions."))
            } catch (_: IllegalStateException) {
                scanFailure(localized("블루투스 검색을 시작하지 못했습니다.", "Could not start Bluetooth scan."))
            }
        }

    fun stopScan() = onMain { stopScanNow() }

    private val scanTimeout = Runnable { stopScanNow() }

    private fun stopScanNow() {
        main.removeCallbacks(scanTimeout)
        scanCallback?.let { runCatching { manager?.adapter?.bluetoothLeScanner?.stopScan(it) } }
        scanCallback = null
        if (mutableScan.value is HeartRateScanState.Searching) mutableScan.value = HeartRateScanState.Finished(devices.values.toList())
    }

    private fun scanFailure(message: String) {
        stopScanNow()
        mutableScan.value = HeartRateScanState.Failed(message)
    }

    fun connect(address: String) =
        onMain {
            stopScanNow()
            closeGatt()
            history.clear()
            retries = 0
            try {
                val device = manager?.adapter?.getRemoteDevice(address)
                if (device == null) {
                    fail(localized("심박계를 찾을 수 없습니다.", "Heart rate monitor not found."))
                    return@onMain
                }
                selected = devices[address] ?: HeartRateDevice(address, device.name ?: localized("심박계", "Heart rate monitor"))
                openGatt(device)
            } catch (_: IllegalArgumentException) {
                fail(localized("심박계 주소가 올바르지 않습니다.", "Invalid heart rate monitor address."))
            } catch (_: SecurityException) {
                fail(localized("블루투스 권한을 확인하세요.", "Check Bluetooth permissions."))
            }
        }

    fun disconnect() =
        onMain {
            releaseNow()
            mutableState.value = HeartRateState.Idle
        }

    /** Keep the failure reason visible after the service stops. */
    fun release() =
        onMain {
            releaseNow()
            if (mutableState.value !is HeartRateState.Failed) mutableState.value = HeartRateState.Idle
        }

    private fun releaseNow() {
        stopScanNow()
        selected = null
        closeGatt()
        publishGap()
        history.clear()
    }

    private fun openGatt(device: BluetoothDevice) {
        val target = selected ?: return
        try {
            mutableState.value = HeartRateState.Connecting(target)
            gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, main)
            if (gatt == null) {
                fail(localized("심박계 연결을 시작하지 못했습니다.", "Could not connect to the heart rate monitor."))
                return
            }
            main.postDelayed(setupTimeout, 20_000)
        } catch (_: SecurityException) {
            fail(localized("블루투스 권한을 확인하세요.", "Check Bluetooth permissions."))
        }
    }

    private val setupTimeout =
        Runnable {
            if (mutableState.value is HeartRateState.Connecting) fail(localized("심박계 연결 시간 초과. 다시 연결하세요.", "Heart rate monitor connection timed out. Reconnect to try again."))
        }
    private val reconnect =
        Runnable {
            val target = selected
            if (target != null && mutableState.value is HeartRateState.Reconnecting) {
                try {
                    val device = manager?.adapter?.getRemoteDevice(target.address)
                    if (device != null) openGatt(device) else fail(localized("블루투스를 켜세요.", "Turn on Bluetooth."))
                } catch (_: SecurityException) {
                    fail(localized("블루투스 권한을 확인하세요.", "Check Bluetooth permissions."))
                }
            }
        }

    private fun closeGatt() {
        main.removeCallbacks(setupTimeout)
        main.removeCallbacks(reconnect)
        val previous = gatt
        gatt = null
        runCatching { previous?.disconnect() }
        runCatching { previous?.close() }
    }

    private fun publishGap() {
        val reading = HeartRateReading(System.currentTimeMillis(), SystemClock.elapsedRealtime(), null)
        history.add(reading)
        onReading(reading)
    }

    private fun fail(message: String) {
        closeGatt()
        mutableState.value = HeartRateState.Failed(message)
        publishGap()
    }

    private fun reconnectOrFail(status: Int) {
        val target = selected
        closeGatt()
        publishGap()
        if (target != null && retries++ < 3) {
            mutableState.value = HeartRateState.Reconnecting(target)
            main.postDelayed(reconnect, 2_000)
        } else {
            fail(localized("심박계 연결 끊김 ($status). 다시 연결하세요.", "Heart rate monitor disconnected ($status). Reconnect to try again."))
        }
    }

    private val callback =
        object : BluetoothGattCallback() {
            override fun onConnectionStateChange(
                g: BluetoothGatt,
                status: Int,
                newState: Int,
            ) {
                if (gatt !== g) return
                if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    reconnectOrFail(status)
                } else if (newState == BluetoothProfile.STATE_CONNECTED) {
                    try {
                        if (!g.discoverServices()) fail(localized("심박계 서비스 검색 실패", "Heart rate service discovery failed."))
                    } catch (_: SecurityException) {
                        fail(localized("블루투스 권한을 확인하세요.", "Check Bluetooth permissions."))
                    }
                }
            }

            override fun onServicesDiscovered(
                g: BluetoothGatt,
                status: Int,
            ) {
                if (gatt !== g) return
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    fail(localized("심박계 서비스 검색 실패 ($status)", "Heart rate service discovery failed ($status)."))
                    return
                }
                try {
                    val characteristic = g.getService(SERVICE_UUID)?.getCharacteristic(MEASUREMENT_UUID)
                    val descriptor = characteristic?.getDescriptor(CCCD_UUID)
                    if (characteristic == null || descriptor == null || !g.setCharacteristicNotification(characteristic, true)) {
                        fail(localized("표준 BLE 심박 서비스를 찾을 수 없습니다.", "Standard BLE heart rate service not found."))
                        return
                    }
                    val bytes = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    val accepted =
                        if (Build.VERSION.SDK_INT >= 33) {
                            g.writeDescriptor(descriptor, bytes) == BluetoothStatusCodes.SUCCESS
                        } else {
                            @Suppress("DEPRECATION")
                            (descriptor.setValue(bytes) && g.writeDescriptor(descriptor))
                        }
                    if (!accepted) fail(localized("심박 알림 설정 실패", "Could not enable heart rate notifications."))
                } catch (_: SecurityException) {
                    fail(localized("블루투스 권한을 확인하세요.", "Check Bluetooth permissions."))
                }
            }

            override fun onDescriptorWrite(
                g: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int,
            ) {
                if (gatt !== g || descriptor.uuid != CCCD_UUID || descriptor.characteristic.uuid != MEASUREMENT_UUID) return
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    fail(localized("심박 알림 설정 실패 ($status)", "Could not enable heart rate notifications ($status)."))
                    return
                }
                main.removeCallbacks(setupTimeout)
                retries = 0
                selected?.let { mutableState.value = HeartRateState.Connected(it, history = history.snapshot) }
            }

            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
            ) {
                receive(g, characteristic, value)
            }

            @Deprecated("Deprecated in Java")
            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
            ) {
                if (Build.VERSION.SDK_INT < 33) {
                    @Suppress("DEPRECATION")
                    receive(g, characteristic, characteristic.value ?: return)
                }
            }
        }

    private fun receive(
        g: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
    ) {
        if (gatt !== g || characteristic.uuid != MEASUREMENT_UUID) return
        val connected = mutableState.value as? HeartRateState.Connected ?: return
        val measurement = HeartRateMeasurement.parse(value) ?: return
        val reading =
            HeartRateReading(
                System.currentTimeMillis(),
                SystemClock.elapsedRealtime(),
                measurement.bpm.takeIf { it > 0 && measurement.sensorContact != false },
                measurement.sensorContact,
            )
        history.add(reading)
        mutableState.value = connected.copy(reading = reading, history = history.snapshot)
        onReading(reading)
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == main.looper) block() else main.post(block)
    }

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb")
        val MEASUREMENT_UUID: UUID = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
