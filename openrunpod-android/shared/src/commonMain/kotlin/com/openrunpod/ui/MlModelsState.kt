package com.openrunpod.ui

internal data class MlModelInfo(
    val speedBytes: Long,
    val gradeBytes: Long,
    val trainingWindows: Int,
    val source: String,
)

internal enum class MlTrainingMode(val key: String, val title: String) {
    Full("full", "완전 재학습"),
    Recent("recent", "최근 데이터 추가 학습"),
}

internal data class MlTrainingStatus(
    val busy: Boolean = false,
    val message: String = "",
    val failed: Boolean = false,
    val progress: Int = 0,
)
