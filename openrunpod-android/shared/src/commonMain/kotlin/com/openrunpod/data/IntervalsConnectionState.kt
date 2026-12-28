package com.openrunpod.data

sealed interface IntervalsConnectionState {
    data object Disconnected : IntervalsConnectionState

    data object Authorizing : IntervalsConnectionState

    data object Connecting : IntervalsConnectionState

    data class Connected(
        val athleteId: String,
        val athleteName: String,
        val canReadCalendar: Boolean = false,
    ) : IntervalsConnectionState

    data class Failed(
        val message: String,
    ) : IntervalsConnectionState
}
