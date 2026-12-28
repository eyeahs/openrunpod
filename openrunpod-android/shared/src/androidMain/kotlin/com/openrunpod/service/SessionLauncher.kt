package com.openrunpod.service

/** Foreground work requested by the UI. The app wires these requests to Android services. */
sealed interface SessionCommand {
    data object Connect : SessionCommand

    data object ConnectUsb : SessionCommand

    data class ConnectHeartRate(
        val address: String,
    ) : SessionCommand
}

fun interface SessionLauncher {
    fun start(command: SessionCommand): Boolean
}
