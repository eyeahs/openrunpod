package com.openrunpod.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.openrunpod.OpenRunPodApp
import com.openrunpod.ble.active
import com.openrunpod.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** 포드 연결과 실시간 처리를 화면 수명과 분리해 유지한다. 시작은 보이는 화면에서만 요청한다. */
class PodSessionService : Service() {
    private val graph get() = (application as OpenRunPodApp).graph
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val commands = Channel<Triple<Int, String?, String?>>(Channel.UNLIMITED)
    private var wakeLock: PowerManager.WakeLock? = null
    private var latestStartId = 0

    // 운동 시간은 정해져 있지 않다. 서비스 종료 시 해제하고 프로세스 종료 시에는 OS가 회수한다.
    @SuppressLint("WakelockTimeout")
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "포드 연결 및 기록", NotificationManager.IMPORTANCE_LOW),
        )
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification(
                    SessionNotificationContent(
                        "OpenRunPod",
                        "포드 작업 준비 중…",
                        "포드 작업 준비 중…",
                    ),
                ),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } catch (_: SecurityException) {
            // A cable can be detached between obtaining USB access and promoting the service.
            stopSelf()
            return
        }
        // 화면이 꺼져도 IMU 패킷 처리를 계속 실행한다.
        wakeLock =
            getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenRunPod:session")
                .apply { acquire() }

        scope.launch {
            for ((startId, action, address) in commands) {
                when (action) {
                    HEART_RATE_CONNECT -> {
                        if (address != null) graph.heartRate.connect(address)
                    }

                    CONNECT -> {
                        graph.connection.connectBle()
                    }

                    CONNECT_USB -> Unit // The USB client starts after permission is granted.

                }
                // 시작 명령이 끝난 뒤 관찰해, 초기 Idle을 작업 종료로 잘못 판단하지 않는다.
                monitor(startId)
            }
        }
    }

    private var monitorJob: kotlinx.coroutines.Job? = null

    private fun monitor(startId: Int) {
        monitorJob?.cancel()
        monitorJob =
            scope.launch {
                combine(graph.connection.status, graph.pipeline.state, graph.heartRate.state) { pod, live, heartRate ->
                    val working = live.workoutRawSession != null
                    if (!pod.active && !working && !heartRate.active) {
                        null
                    } else {
                        sessionNotificationContent(pod.connected, pod.text, live)
                    }
                }.distinctUntilChanged().conflate().collect { content ->
                    if (content == null) {
                        // 새 시작 요청이 도착했다면 이전 요청의 종료 판단을 적용하지 않는다.
                        if (startId == latestStartId) stopSelfResult(startId)
                    } else {
                        getSystemService(NotificationManager::class.java)
                            .notify(NOTIFICATION_ID, notification(content))
                        // 고속 IMU 스트림이 시스템 알림을 과도하게 갱신하지 않도록 최신 값만 초당 한 번 표시한다.
                        delay(1_000)
                    }
                }
            }
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        latestStartId = startId
        commands.trySend(Triple(startId, intent?.action, intent?.getStringExtra(HEART_RATE_ADDRESS)))
        // 프로세스가 강제 종료되면 메모리의 세션을 복원할 수 없으므로 새 기록을 자동 시작하지 않는다.
        return START_NOT_STICKY
    }

    private fun notification(content: SessionNotificationContent): Notification {
        val openApp =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        return NotificationCompat
            .Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(content.title)
            .setContentText(content.summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content.details))
            .setShowWhen(false)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    override fun onDestroy() {
        commands.close()
        scope.cancel()
        graph.connection.serviceStopped()
        graph.heartRate.release()
        wakeLock?.let { if (it.isHeld) it.release() }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CONNECT = "com.openrunpod.CONNECT"
        const val CONNECT_USB = "com.openrunpod.CONNECT_USB"
        const val HEART_RATE_CONNECT = "com.openrunpod.HEART_RATE_CONNECT"
        private const val HEART_RATE_ADDRESS = "heart_rate_address"
        private const val CHANNEL = "pod_session"
        private const val NOTIFICATION_ID = 1

        fun start(
            context: Context,
            action: String,
            heartRateAddress: String? = null,
            usbAuthorized: Boolean = false,
        ): Boolean {
            val bleAuthorized = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
            val authorized = when (action) {
                CONNECT, HEART_RATE_CONNECT -> bleAuthorized
                CONNECT_USB -> usbAuthorized
                else -> bleAuthorized || usbAuthorized
            }
            if (!authorized) return false
            return try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, PodSessionService::class.java).setAction(action).putExtra(HEART_RATE_ADDRESS, heartRateAddress),
                )
                true
            } catch (_: IllegalStateException) {
                false
            } catch (_: SecurityException) {
                false
            }
        }
    }
}
