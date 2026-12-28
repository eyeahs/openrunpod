package com.openrunpod.ui

internal enum class MlModelSource(private val ko: String, private val en: String) {
    BuiltIn("앱 내장 모델", "Built-in model"),
    Computer("PC 학습 모델", "PC-trained model"),
    Phone("휴대폰 학습 모델", "Phone-trained model");

    val title get() = localized(ko, en)
}

internal data class MlModelInfo(
    val speedBytes: Long,
    val gradeBytes: Long,
    val trainingWindows: Int,
    val source: MlModelSource,
    val comparison: MlComparison? = null,
    val comparisonStatus: MlComparisonStatus = MlComparisonStatus.None,
)

internal enum class MlTrainingMode(val key: String, private val ko: String, private val en: String) {
    Full("full", "완전 재학습", "Full retraining"),
    Recent("recent", "최근 데이터 추가 학습", "Train on recent data");

    val title get() = localized(ko, en)
}

internal data class MlTrainingStatus(
    val busy: Boolean = false,
    val message: String = "",
    val failed: Boolean = false,
    val progress: Int = 0,
)

internal data class MlCondition(val speed: Float, val grade: Float, val windows: Int)

internal data class MlCoverage(
    val records: Int,
    val windows: Int,
    val excludedRecords: Int,
    val conditions: List<MlCondition>,
    val recentWindows: Int,
    val fullIssue: String?,
    val recentIssue: String?,
) {
    fun issue(mode: MlTrainingMode) = if (mode == MlTrainingMode.Full) fullIssue else recentIssue
}

internal enum class MlComparisonStatus { None, NoWindows, Failed, Ready }

internal data class MlComparison(
    val records: Int,
    val windows: Int,
    val beforeSpeed: Double,
    val afterSpeed: Double,
    val beforeGrade: Double,
    val afterGrade: Double,
)
