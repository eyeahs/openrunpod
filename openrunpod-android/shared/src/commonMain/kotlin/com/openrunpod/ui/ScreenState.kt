package com.openrunpod.ui

import com.openrunpod.data.SessionSummary

sealed interface SessionOperation {
    data object Idle : SessionOperation
    data object Retraining : SessionOperation

    data class Replaying(
        val id: String,
    ) : SessionOperation

    data class Deleting(
        val id: String,
    ) : SessionOperation

    data class Renaming(
        val id: String,
    ) : SessionOperation

    data class Uploading(
        val id: String,
    ) : SessionOperation

    data class Exporting(
        val id: String,
    ) : SessionOperation

    data class Completed(
        val message: String,
    ) : SessionOperation

    data class Failed(
        val message: String,
    ) : SessionOperation
}

data class SessionsState(
    val items: List<SessionSummary> = emptyList(),
    val operation: SessionOperation = SessionOperation.Idle,
    val loaded: Boolean = false,
)
