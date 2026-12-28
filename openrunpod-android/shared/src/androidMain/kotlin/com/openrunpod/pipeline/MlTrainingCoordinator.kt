package com.openrunpod.pipeline

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import androidx.work.await
import com.openrunpod.ui.MlTrainingMode
import com.openrunpod.ui.MlTrainingStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Observe the durable, unique WorkManager job independently of any screen. */
internal class MlTrainingCoordinator(context: Context, repository: MlModelRepository) {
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
                    WorkInfo.State.RUNNING -> MlTrainingStatus(true, message ?: "휴대폰에서 학습 준비 중",
                        progress = work.progress.getInt(MlTrainingWorker.PROGRESS, 0))
                    WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> MlTrainingStatus(true, "휴대폰 학습 대기 중")
                    WorkInfo.State.SUCCEEDED -> MlTrainingStatus(message = output ?: "재학습 완료 · 새 모델 적용됨", progress = 100)
                    WorkInfo.State.FAILED -> MlTrainingStatus(message = output ?: "재학습 실패", failed = true)
                    WorkInfo.State.CANCELLED -> MlTrainingStatus(message = "재학습 취소됨")
                }
            }
        }
    }

    fun start(mode: MlTrainingMode) {
        val old = mutableStatus.value
        if (old.busy || !mutableStatus.compareAndSet(old, MlTrainingStatus(true, "휴대폰 학습 대기 중"))) return
        val request = OneTimeWorkRequestBuilder<MlTrainingWorker>()
            .setInputData(workDataOf(MlTrainingWorker.MODE to mode.key))
            .build()
        scope.launch {
            try {
                manager.enqueueUniqueWork(MlTrainingWorker.WORK_NAME, ExistingWorkPolicy.KEEP, request).await()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                mutableStatus.value = MlTrainingStatus(message = "학습 시작 실패 · ${failure.message}", failed = true)
            }
        }
    }

    fun cancel() {
        manager.cancelUniqueWork(MlTrainingWorker.WORK_NAME)
    }
}
