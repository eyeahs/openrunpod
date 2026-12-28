package com.openrunpod.pipeline

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.openrunpod.OpenRunPodApp
import com.openrunpod.ui.MainActivity
import com.openrunpod.ui.MlTrainingMode
import com.openrunpod.ui.localized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

/** User-started local training, with foreground notification and WorkManager wake lock. */
class MlTrainingWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    private val graph get() = (applicationContext as OpenRunPodApp).graph

    override suspend fun getForegroundInfo() = foreground(localized("휴대폰에서 ML 학습 준비 중", "Preparing on-device ML training"), 0)

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        var staged: File? = null
        var candidate: MambaE23Model? = null
        try {
            setForeground(getForegroundInfo())
            val mode = MlTrainingMode.entries.first { it.key == inputData.getString(MODE) }
            check(graph.pipeline.canChangeMlModel()) { localized("진행 중인 운동이나 학습을 종료한 뒤 시작하세요.", "Finish your workout or training session first.") }
            val repository = graph.mlModels
            val stage = File(applicationContext.cacheDir, "phone-ml-$id")
            // A process restarted by WorkManager begins from a clean staging directory.
            check(!stage.exists() || stage.deleteRecursively()) { localized("이전 임시 학습 파일을 정리하지 못했습니다.", "Could not clean up previous training files.") }
            check(stage.mkdir()) { localized("학습 임시 폴더를 만들 수 없습니다.", "Could not create the training directory.") }
            staged = stage
            val active = repository.current()
            PhoneMlTrainer(applicationContext, graph.sessions).train(mode, active, stage, ::report)
            val prepared = repository.prepareLocal(stage)
            val verified = prepared.load()
            candidate = verified
            while (true) {
                currentCoroutineContext().ensureActive()
                // The pointer and live model must be committed together, even if cancellation
                // arrives between the pointer write and transfer of ownership to the pipeline.
                val applied = withContext(NonCancellable) {
                    graph.pipeline.installMlModel(verified) {
                        check(WorkoutBlockExclusions.fingerprint(graph.sessions.root) ==
                            prepared.manifest.optString("training_exclusion_fingerprint")) {
                            localized("학습 제외 설정이 변경되었습니다. 다시 학습하세요.", "Training exclusions changed. Train again.")
                        }
                        repository.activate(prepared, active)
                    }.also {
                        if (it) candidate = null
                    }
                }
                if (applied) break
                report(localized("운동 종료 후 새 모델을 적용합니다.", "The new model will be applied after your workout."), 99)
                delay(1_000)
            }
            Result.success(workDataOf(MESSAGE to localized("${mode.title} 완료 · 휴대폰 학습 모델 적용됨", "${mode.title} complete · Phone-trained model applied")))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.e("MlTrainingWorker", "Local training failed", failure)
            val detail = failure.message ?: localized("학습 기록을 확인하세요.", "Check your training records.")
            Result.failure(workDataOf(MESSAGE to localized("재학습 실패 · $detail", "Retraining failed · $detail").take(1000)))
        } finally {
            runCatching { candidate?.close() }
            staged?.deleteRecursively()
        }
    }

    private suspend fun report(message: String, percent: Int) {
        setProgress(workDataOf(MESSAGE to message, PROGRESS to percent))
        setForeground(foreground(message, percent))
    }

    private fun foreground(message: String, percent: Int): ForegroundInfo {
        val notifications = applicationContext.getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, localized("ML 재학습", "ML retraining"), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(applicationContext, NOTIFICATION_ID,
            Intent(applicationContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(localized("OpenRunPod · ML 재학습", "OpenRunPod · ML retraining"))
            .setContentText(message)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, percent, percent == 0)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, localized("취소", "Cancel"),
                WorkManager.getInstance(applicationContext).createCancelPendingIntent(id))
            .build()
        return if (Build.VERSION.SDK_INT >= 34) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else ForegroundInfo(NOTIFICATION_ID, notification)
    }

    companion object {
        internal const val WORK_NAME = "openrunpod-phone-ml-training"
        internal const val MODE = "mode"
        internal const val MESSAGE = "message"
        internal const val PROGRESS = "progress"
        private const val CHANNEL = "phone-ml-training"
        private const val NOTIFICATION_ID = 3207
    }
}
