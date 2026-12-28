package com.openrunpod.data

data class IntervalsUploadReceipt(
    val athleteId: String,
    val uploadedAtMs: Long,
    val activityIds: List<String>,
) {
    companion object
}
