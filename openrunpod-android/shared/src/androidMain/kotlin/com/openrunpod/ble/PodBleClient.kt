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
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.ParcelUuid
import com.openrunpod.protocol.PodProtocol
import com.openrunpod.protocol.StreamPacket
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

private val CCCD_UUID = UUID.fromString(PodProtocol.CCCD_UUID)
private val SERVICE_UUID = UUID.fromString(PodProtocol.SERVICE_UUID)
private val STREAM_UUID = UUID.fromString(PodProtocol.STREAM_UUID)
private val BATTERY_STATUS_UUID = UUID.fromString(PodProtocol.BATTERY_STATUS_UUID)

sealed class BleState(
    val text: String,
) {
    val connected: Boolean get() = this is Streaming
    val busy: Boolean get() =
        when (this) {
            Idle, is Failed, is Streaming -> false
            is Scanning, is SettingUp, is Reconnecting -> true
        }

    internal data object Idle : BleState(localized("연결 안 됨", "Disconnected"))

    internal class Failed(
        message: String,
    ) : BleState(message)

    internal class Scanning(
        val scanner: BluetoothLeScanner,
        val callback: ScanCallback,
    ) : BleState(localized("OpenRunPod 찾는 중…", "Searching for OpenRunPod…"))

    internal class Reconnecting(
        status: Int,
    ) : BleState(localized("연결 끊김 ($status), 재연결 중…", "Disconnected ($status), reconnecting…"))

    internal sealed class GattState(
        val gatt: BluetoothGatt,
        text: String,
    ) : BleState(text)

    internal sealed class SettingUp(
        gatt: BluetoothGatt,
        text: String,
    ) : GattState(gatt, text)

    internal class Connecting(
        gatt: BluetoothGatt,
    ) : SettingUp(gatt, localized("연결 중…", "Connecting…"))

    internal class NegotiatingMtu(
        gatt: BluetoothGatt,
    ) : SettingUp(gatt, localized("MTU 협상 중…", "Negotiating MTU…"))

    internal class DiscoveringServices(
        gatt: BluetoothGatt,
        val mtu: Int,
    ) : SettingUp(gatt, localized("서비스 탐색 중…", "Discovering services…"))

    internal class EnablingNotifications(
        gatt: BluetoothGatt,
        val mtu: Int,
    ) : SettingUp(gatt, localized("Notify 설정 중…", "Enabling notifications…"))

    internal class Streaming(
        gatt: BluetoothGatt,
        val mtu: Int,
    ) : GattState(gatt, localized("연결됨 (MTU $mtu)", "Connected (MTU $mtu)")) {
        val receivedSamples = AtomicLong()
    }
}

/**
 * Scan → connect → request MTU 247 → high priority and 2M PHY → discover services → enable notifications.
 * Reconnect automatically unless the user disconnected.
 * The Activity must request BLUETOOTH_SCAN and BLUETOOTH_CONNECT before calling.
 */
@SuppressLint("MissingPermission")
class PodBleClient(
    private val context: Context,
    private val onPacket: (ByteArray) -> Unit,
    private val onLinkReset: () -> Unit,
) {
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow<BleState>(BleState.Idle)
    private val mutableStatus = MutableStateFlow(PodConnectionStatus(isBle = true))
    internal val status = mutableStatus.asStateFlow()
    val state: StateFlow<BleState> = _state.asStateFlow()

    private var receiveWindowStartedMs = 0L
    private val pollReceiveRate = object : Runnable {
        override fun run() {
            val current = _state.value as? BleState.Streaming ?: return
            val now = SystemClock.elapsedRealtime()
            val elapsedMs = now - receiveWindowStartedMs
            val samples = current.receivedSamples.getAndSet(0)
            receiveWindowStartedMs = now
            mutableStatus.value = mutableStatus.value.copy(bleSamplesPerSecond = samples * 1000.0 / elapsedMs)
            main.postDelayed(this, 2_000)
        }
    }

    private val pollBattery = object : Runnable {
        override fun run() {
            val current = _state.value as? BleState.Streaming ?: return
            val gatt = current.gatt
            val characteristic = gatt.getService(SERVICE_UUID)?.getCharacteristic(BATTERY_STATUS_UUID) ?: return
            runCatching { gatt.readCharacteristic(characteristic) }
            main.postDelayed(this, 5_000)
        }
    }

    private fun onBatteryRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, bytes: ByteArray, status: Int) {
        if (characteristic.uuid != BATTERY_STATUS_UUID || status != BluetoothGatt.GATT_SUCCESS) return
        val battery = PodBatteryStatus.decode(bytes) ?: return
        main.post {
            val current = _state.value as? BleState.Streaming
            if (current?.gatt === gatt) mutableStatus.value = mutableStatus.value.copy(battery = battery)
        }
    }

    fun connect() {
        val action =
            Runnable {
                when (_state.value) {
                    BleState.Idle, is BleState.Failed, is BleState.Reconnecting -> startScan()
                    else -> Unit
                }
            }
        if (Looper.myLooper() == main.looper) action.run() else main.post(action)
    }

    fun disconnect() {
        main.post { transition(BleState.Idle) }
    }

    private fun startScan() {
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        val callback =
            object : ScanCallback() {
                override fun onScanResult(
                    callbackType: Int,
                    result: ScanResult,
                ) {
                    main.post {
                        if ((_state.value as? BleState.Scanning)?.callback === this) openGatt(result.device)
                    }
                }

                override fun onScanFailed(errorCode: Int) {
                    main.post {
                        if ((_state.value as? BleState.Scanning)?.callback === this) fail(localized("스캔 실패 ($errorCode)", "Scan failed ($errorCode)"))
                    }
                }
            }
        try {
            val scanner = manager?.adapter?.bluetoothLeScanner
            if (scanner == null) {
                fail(localized("블루투스가 꺼져 있음", "Bluetooth is off"))
                return
            }
            transition(BleState.Scanning(scanner, callback))
            scanner.startScan(listOf(filter), settings, callback)
            main.postDelayed(scanTimeout, 15_000)
        } catch (_: SecurityException) {
            fail(localized("블루투스 권한을 확인하세요", "Check Bluetooth permissions"))
        } catch (_: IllegalStateException) {
            fail(localized("블루투스 스캔을 시작하지 못함", "Could not start Bluetooth scan"))
        }
    }

    private fun fail(message: String) {
        transition(BleState.Failed(message))
    }

    private val scanTimeout =
        Runnable {
            if (_state.value is BleState.Scanning) fail(localized("기기를 찾지 못함 (전원/거리 확인)", "No device found. Check power and proximity."))
        }
    private val setupTimeout =
        Runnable {
            if (_state.value is BleState.SettingUp) fail(localized("연결 설정 시간 초과. 다시 연결하세요", "Connection timed out. Reconnect to try again."))
        }
    private val reconnect =
        Runnable {
            if (_state.value is BleState.Reconnecting) startScan()
        }

    private fun openGatt(device: BluetoothDevice) {
        try {
            val gatt =
                device.connectGatt(
                    context,
                    false,
                    gattCallback,
                    BluetoothDevice.TRANSPORT_LE,
                    BluetoothDevice.PHY_LE_1M_MASK,
                    main,
                )
            if (gatt == null) {
                fail(localized("연결을 시작하지 못함", "Could not start connection"))
                return
            }
            transition(BleState.Connecting(gatt))
            main.postDelayed(setupTimeout, 20_000)
        } catch (_: SecurityException) {
            fail(localized("블루투스 권한을 확인하세요", "Check Bluetooth permissions"))
        }
    }

    /** Update state on the main thread and release timers and handles as each stage ends. */
    private fun transition(next: BleState) {
        val previous = _state.value
        _state.value = next
        mutableStatus.value = when (next) {
            BleState.Idle -> PodConnectionStatus(isBle = true)
            is BleState.Streaming -> PodConnectionStatus(connected = true, isBle = true, mtu = next.mtu)
            else -> PodConnectionStatus(busy = next.busy, message = next.text, isBle = true)
        }
        if (previous is BleState.Streaming) {
            main.removeCallbacks(pollBattery)
            main.removeCallbacks(pollReceiveRate)
        }
        if (next is BleState.Streaming) {
            receiveWindowStartedMs = SystemClock.elapsedRealtime()
            main.postDelayed(pollReceiveRate, 2_000)
            main.post(pollBattery)
        }
        if (previous is BleState.SettingUp && next !is BleState.SettingUp) {
            main.removeCallbacks(setupTimeout)
        }
        when (previous) {
            is BleState.Scanning -> {
                main.removeCallbacks(scanTimeout)
                runCatching { previous.scanner.stopScan(previous.callback) }
            }

            is BleState.Reconnecting -> {
                main.removeCallbacks(reconnect)
            }

            is BleState.GattState -> {
                if (previous.gatt !== (next as? BleState.GattState)?.gatt) {
                    runCatching { previous.gatt.disconnect() }
                    runCatching { previous.gatt.close() }
                    onLinkReset()
                }
            }

            else -> {
                Unit
            }
        }
    }

    private inline fun <reified S : BleState.GattState> withGatt(
        g: BluetoothGatt,
        action: (S) -> Unit,
    ) {
        val current = _state.value
        if (current !is S || current.gatt !== g) return
        try {
            action(current)
        } catch (_: SecurityException) {
            fail(localized("블루투스 권한을 확인하세요", "Check Bluetooth permissions"))
        }
    }

    private val gattCallback =
        object : BluetoothGattCallback() {
            override fun onConnectionStateChange(
                g: BluetoothGatt,
                status: Int,
                newState: Int,
            ) = withGatt<BleState.GattState>(g) { current ->
                when {
                    newState == BluetoothProfile.STATE_DISCONNECTED && current is BleState.Streaming -> {
                        transition(BleState.Reconnecting(status))
                        main.postDelayed(reconnect, 1000)
                    }

                    status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED -> {
                        fail(localized("연결 실패 ($status)", "Connection failed ($status)"))
                    }

                    newState == BluetoothProfile.STATE_CONNECTED && current is BleState.Connecting -> {
                        transition(BleState.NegotiatingMtu(g))
                        if (!g.requestMtu(247)) fail(localized("MTU 협상을 시작하지 못함", "Could not start MTU negotiation"))
                    }
                }
            }

            override fun onMtuChanged(
                g: BluetoothGatt,
                mtu: Int,
                status: Int,
            ) = withGatt<BleState.NegotiatingMtu>(g) {
                // Allow three bytes for ATT overhead, the packet header and at least one IMU sample.
                val minimumMtu = 3 + PodProtocol.HEADER_LEN + PodProtocol.SAMPLE_LEN
                if (status != BluetoothGatt.GATT_SUCCESS || mtu < minimumMtu) {
                    fail(localized("MTU 협상 실패 ($status, MTU $mtu)", "MTU negotiation failed ($status, MTU $mtu)"))
                    return@withGatt
                }
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                g.setPreferredPhy(
                    BluetoothDevice.PHY_LE_2M_MASK,
                    BluetoothDevice.PHY_LE_2M_MASK,
                    BluetoothDevice.PHY_OPTION_NO_PREFERRED,
                )
                transition(BleState.DiscoveringServices(g, mtu))
                if (!g.discoverServices()) fail(localized("서비스 탐색을 시작하지 못함", "Could not start service discovery"))
            }

            override fun onServicesDiscovered(
                g: BluetoothGatt,
                status: Int,
            ) = withGatt<BleState.DiscoveringServices>(g) { current ->
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    fail(localized("서비스 탐색 실패 ($status)", "Service discovery failed ($status)"))
                    return@withGatt
                }
                val chr = g.getService(SERVICE_UUID)?.getCharacteristic(STREAM_UUID)
                val cccd = chr?.getDescriptor(CCCD_UUID)
                if (chr == null || cccd == null) {
                    fail(localized("OpenRunPod 서비스를 찾지 못함", "OpenRunPod service not found"))
                    return@withGatt
                }
                if (!g.setCharacteristicNotification(chr, true)) {
                    fail(localized("Notify 등록 실패", "Notification registration failed"))
                    return@withGatt
                }
                val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                transition(BleState.EnablingNotifications(g, current.mtu))
                val accepted =
                    if (Build.VERSION.SDK_INT >= 33) {
                        g.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        (cccd.setValue(value) && g.writeDescriptor(cccd))
                    }
                if (!accepted) fail(localized("Notify 설정을 시작하지 못함", "Could not start notification setup"))
            }

            override fun onDescriptorWrite(
                g: BluetoothGatt,
                d: BluetoothGattDescriptor,
                status: Int,
            ) = withGatt<BleState.EnablingNotifications>(g) { current ->
                if (d.uuid != CCCD_UUID || d.characteristic.uuid != STREAM_UUID) return@withGatt
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    transition(BleState.Streaming(g, current.mtu))
                } else {
                    fail(localized("Notify 설정 실패 ($status)", "Notification setup failed ($status)"))
                }
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int,
            ) = onBatteryRead(gatt, characteristic, value, status)

            @Deprecated("Deprecated in Java")
            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                if (Build.VERSION.SDK_INT < 33) {
                    @Suppress("DEPRECATION")
                    val value = characteristic.value ?: return
                    onBatteryRead(gatt, characteristic, value, status)
                }
            }

            // Android 13+
            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                c: BluetoothGattCharacteristic,
                value: ByteArray,
            ) {
                handlePacket(g, c, value)
            }

            // Android 12 and earlier
            @Deprecated("Deprecated in Java")
            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                c: BluetoothGattCharacteristic,
            ) {
                if (Build.VERSION.SDK_INT < 33) {
                    @Suppress("DEPRECATION")
                    handlePacket(g, c, c.value ?: return)
                }
            }
        }

    private fun handlePacket(
        g: BluetoothGatt,
        c: BluetoothGattCharacteristic,
        value: ByteArray,
    ) {
        val current = _state.value
        // Forward notifications even while waiting for the CCCD write to complete.
        if (current !is BleState.GattState || current.gatt !== g || c.uuid != STREAM_UUID) return
        if (current is BleState.Streaming) {
            current.receivedSamples.addAndGet(StreamPacket.sampleCountIn(value).toLong())
        }
        if (current is BleState.EnablingNotifications || current is BleState.Streaming) onPacket(value)
    }
}
