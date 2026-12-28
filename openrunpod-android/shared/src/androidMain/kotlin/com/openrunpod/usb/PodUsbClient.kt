package com.openrunpod.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.openrunpod.ble.PodConnectionStatus
import com.openrunpod.protocol.PodUsbFrames
import com.openrunpod.protocol.StreamPacket
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class PodUsbClient(
    private val context: Context,
    private val onPacket: (ByteArray) -> Unit,
    private val onLinkReset: () -> Unit,
) {
    private val manager = context.getSystemService(UsbManager::class.java)
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val idle = PodConnectionStatus(text = "연결 안 됨")
    private val mutableStatus = MutableStateFlow(idle)
    val status = mutableStatus.asStateFlow()
    private var session: Job? = null
    private var authorizedDevice: UsbDevice? = null

    fun hasPermission(): Boolean = authorizedDevice?.let(manager::hasPermission) == true

    fun connect(startService: () -> Boolean) {
        if (session?.isActive == true || mutableStatus.value.busy || mutableStatus.value.connected) return
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)) {
            mutableStatus.value = idle.copy(text = "이 휴대폰은 USB 호스트 연결을 지원하지 않습니다.")
            return
        }
        val pods = manager.deviceList.values.filter(UsbCdcPort::isPod)
        val device = pods.singleOrNull()
        if (device == null) {
            val message = if (pods.isEmpty()) "USB 포드를 찾지 못했습니다. 데이터 케이블과 OTG를 확인하세요."
            else "USB 포드가 여러 대 연결되어 있습니다. 한 대만 연결하세요."
            mutableStatus.value = idle.copy(text = message)
            return
        }
        mutableStatus.value = idle.copy(busy = true, text = "USB 접근 권한 확인 중…")
        session = scope.launch {
            var endStatus = idle
            try {
                if (!requestPermission(device)) throw IOException("USB 접근이 허용되지 않았습니다. 케이블을 확인하고 다시 연결하세요.")
                authorizedDevice = device
                mutableStatus.value = idle.copy(busy = true, text = "USB 포드 응답 대기 중…")
                if (!startService()) throw IOException("USB 작업을 시작하지 못했습니다. 앱 화면에서 다시 연결하세요.")
                withContext(Dispatchers.IO) { readStream(device) }
            } catch (failure: IOException) {
                endStatus = idle.copy(text = failure.message ?: "USB 통신 오류")
            } catch (_: SecurityException) {
                endStatus = idle.copy(text = "USB 접근이 중단됐습니다. USB 포드를 다시 연결하세요.")
            } finally {
                authorizedDevice = null
                if (mutableStatus.value.connected) onLinkReset()
                mutableStatus.value = endStatus
            }
        }
    }

    fun disconnect() {
        session?.cancel()
    }

    fun serviceStopped() {
        if (authorizedDevice != null) disconnect()
    }

    private suspend fun requestPermission(device: UsbDevice): Boolean {
        if (manager.hasPermission(device)) return true
        val result = CompletableDeferred<Boolean>()
        val action = "${context.packageName}.USB_PERMISSION"
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == action) result.complete(manager.hasPermission(device))
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        val callback = PendingIntent.getBroadcast(
            context, device.deviceId, Intent(action).setPackage(context.packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
        )
        try {
            manager.requestPermission(device, callback)
            return withTimeoutOrNull(60_000) { result.await() } == true
        } finally {
            callback.cancel()
            context.unregisterReceiver(receiver)
        }
    }

    private suspend fun readStream(device: UsbDevice) {
        val reader = PodUsbFrames.Reader()
        val buffer = ByteArray(4096)
        val packets = ArrayList<ByteArray>()
        val start = PodUsbFrames.encode(PodUsbFrames.START)
        val context = kotlin.coroutines.coroutineContext
        var receivedPacket = false
        var lastPacketAt = SystemClock.elapsedRealtime()
        var lastStartAt = lastPacketAt - KEEPALIVE_MS
        UsbCdcPort.open(manager, device).use { port ->
            try {
                while (true) {
                    context.ensureActive()
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastStartAt >= KEEPALIVE_MS) {
                        port.write(start)
                        lastStartAt = now
                    }
                    val count = port.read(buffer)
                    context.ensureActive()
                    if (count > 0) {
                        packets.clear()
                        reader.push(buffer, count) { type, payload ->
                            when (type) {
                                PodUsbFrames.BUSY -> throw IOException("포드가 BLE로 사용 중입니다. 연결을 해제하고 다시 시도하세요.")
                                PodUsbFrames.IMU_MISSING -> throw IOException("USB 포드의 IMU를 읽을 수 없습니다.")
                                PodUsbFrames.STREAM -> if ((StreamPacket.parse(payload)?.sampleCount ?: 0) > 0) packets.add(payload)
                            }
                        }
                        if (packets.isNotEmpty()) {
                            lastPacketAt = SystemClock.elapsedRealtime()
                            if (!receivedPacket) {
                                withContext(Dispatchers.Main.immediate) {
                                    mutableStatus.value = PodConnectionStatus(
                                        connected = true, text = "USB 연결됨",
                                    )
                                }
                                receivedPacket = true
                            }
                            for (packet in packets) {
                                context.ensureActive()
                                onPacket(packet)
                            }
                        }
                    } else if (!manager.deviceList.containsKey(device.deviceName)) {
                        throw IOException("USB 케이블 연결이 끊겼습니다.")
                    }
                    val timeout = if (receivedPacket) STREAM_TIMEOUT_MS else CONNECT_TIMEOUT_MS
                    if (SystemClock.elapsedRealtime() - lastPacketAt >= timeout) {
                        val message = if (receivedPacket) "USB IMU 수신이 중단됐습니다. 포드를 다시 연결하세요."
                        else "USB 포드가 응답하지 않습니다. 포드 펌웨어를 확인하세요."
                        throw IOException(message)
                    }
                }
            } finally {
                runCatching { port.write(PodUsbFrames.encode(PodUsbFrames.STOP)) }
            }
        }
    }

    private companion object {
        const val KEEPALIVE_MS = 800L
        const val CONNECT_TIMEOUT_MS = 3_000L
        const val STREAM_TIMEOUT_MS = 6_000L
    }
}
