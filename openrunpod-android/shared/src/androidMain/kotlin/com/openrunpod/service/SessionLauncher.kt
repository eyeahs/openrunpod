package com.openrunpod.service

/** 화면에서 요청하는 포그라운드 작업. Android 서비스 실행은 앱 조립 지점에서 연결한다. */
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
