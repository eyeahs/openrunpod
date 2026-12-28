package com.openrunpod.pipeline

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import androidx.work.await
import com.openrunpod.data.SessionStore
import com.openrunpod.ui.MlTrainingMode
import com.openrunpod.ui.localized
import com.openrunpod.ui.MlTrainingStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Observe the durable, unique WorkManager job independently of any screen. */
internal class MlTrainingCoordinator(private val context: Context, private val repository: MlModelRepository) {
    private val manager = WorkManager.getInstance(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutableStatus = MutableStateFlow(MlTrainingStatus())
    val status = mutableStatus.asStateFlow()
    val info = repository.info

    init {
        scope.launch {
            manager.getWorkInfosForUniqueWorkFlow(MlTrainingWorker.WORK_NAME).collect { jobs ->
                val work = jobs.firstOrNull { !it.state.isFinished } ?: jobs.firstOrNull() ?: return@collect
                val message = work.progress.getString(MlTrainingWorker.MESSAGE)
                val output = work.outputData.getString(MlTrainingWorker.MESSAGE)
                mutableStatus.value = when (work.state) {
                    WorkInfo.State.RUNNING -> MlTrainingStatus(true, message ?: localized("휴대폰에서 학습 준비 중", "Preparing on-device training"),
                        progress = work.progress.getInt(MlTrainingWorker.PROGRESS, 0))
                    WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> MlTrainingStatus(true, localized("휴대폰 학습 대기 중", "Waiting for on-device training"))
                    WorkInfo.State.SUCCEEDED -> MlTrainingStatus(message = output ?: localized("재학습 완료 · 새 모델 적용됨", "Retraining complete · New model applied"), progress = 100)
                    WorkInfo.State.FAILED -> MlTrainingStatus(message = output ?: localized("재학습 실패", "Retraining failed"), failed = true)
                    WorkInfo.State.CANCELLED -> MlTrainingStatus(message = localized("재학습 취소됨", "Retraining canceled"))
                }
            }
        }
    }

    suspend fun inspect(sessions: SessionStore) = PhoneMlTrainer(context, sessions).inspect(repository)

    fun start(mode: MlTrainingMode) {
        val old = mutableStatus.value
        if (old.busy || !mutableStatus.compareAndSet(old, MlTrainingStatus(true, localized("휴대폰 학습 대기 중", "Waiting for on-device training")))) return
        val request = OneTimeWorkRequestBuilder<MlTrainingWorker>()
            .setInputData(workDataOf(MlTrainingWorker.MODE to mode.key))
            .build()
        scope.launch {
            try {
                manager.enqueueUniqueWork(MlTrainingWorker.WORK_NAME, ExistingWorkPolicy.KEEP, request).await()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                mutableStatus.value = MlTrainingStatus(message = localized("학습 시작 실패 · ${failure.message}", "Could not start training · ${failure.message}"), failed = true)
            }
        }
    }

    fun cancel() {
        manager.cancelUniqueWork(MlTrainingWorker.WORK_NAME)
    }
}
