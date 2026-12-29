@file:Suppress("ktlint:standard:function-naming")

package com.openrunpod.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openrunpod.data.IntervalsConnectionState

@Composable
internal fun IntervalsConnectionSection(
    vm: MainViewModel,
    busy: Boolean,
    needsCalendar: Boolean = false,
) {
    val state by vm.intervalsConnection.collectAsStateWithLifecycle()
    val uriHandler = LocalUriHandler.current
    val supportsOAuth = vm.intervalsSupportsOAuth
    var showApiKeyDialog by remember { mutableStateOf(false) }
    val connected = state as? IntervalsConnectionState.Connected
    val needsPermission = needsCalendar && connected?.canReadCalendar == false
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Intervals.icu", style = MaterialTheme.typography.titleMedium)
                    Text(
                        when (val current = state) {
                            is IntervalsConnectionState.Connected ->
                                if (needsPermission) localized("주간 운동을 보려면 캘린더 읽기 권한을 허용하세요.", "Enable calendar access to view weekly workouts.")
                                else localized("${current.athleteName.ifBlank { current.athleteId }} 연결됨", "Connected as ${current.athleteName.ifBlank { current.athleteId }}")
                            IntervalsConnectionState.Authorizing -> localized("브라우저에서 로그인을 완료하세요.", "Complete sign-in in your browser.")
                            IntervalsConnectionState.Connecting -> localized("연결 확인 중…", "Checking connection…")
                            is IntervalsConnectionState.Failed -> current.message
                            else -> localized("연결 안 됨", "Disconnected")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (state is IntervalsConnectionState.Failed) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (connected != null && !needsPermission) {
                    TextButton(onClick = vm::disconnectIntervals, enabled = !busy) { Text(localized("연결 해제", "Disconnect")) }
                } else {
                    OutlinedButton(onClick = {
                        if (!supportsOAuth) showApiKeyDialog = true
                        else vm.intervalsAuthorizationUrl()?.let { url ->
                            runCatching { uriHandler.openUri(url) }
                                .onFailure { vm.intervalsLoginFailedToOpen() }
                        }
                    }, enabled = !busy && state !is IntervalsConnectionState.Connecting) {
                        Text(
                            when {
                                !supportsOAuth -> localized("API 키로 연결", "Use API key")
                                state is IntervalsConnectionState.Authorizing || needsPermission -> localized("다시 연결", "Reconnect")
                                else -> localized("로그인", "Sign in")
                            },
                        )
                    }
                }
                TipPopup(
                    title = localized("Intervals.icu 연결", "Connect Intervals.icu"),
                    text = (if (needsCalendar) localized("연결하면 주간 운동을 조회하고 러닝 기록을 업로드할 수 있습니다. ", "Connect to see weekly workouts and upload runs. ") else localized("연결하면 저장한 FIT 기록을 바로 업로드할 수 있습니다. ", "Connect to upload saved FIT files. ")) +
                        if (supportsOAuth) localized("로그인 뒤 앱 선택 화면이 나오면 OpenRunPod를 선택하세요.", "Select OpenRunPod if prompted after signing in.")
                        else localized("Developer Settings에서 Athlete ID와 API Key를 확인하세요.", "Find your Athlete ID and API key in Developer Settings."),
                )
            }
        }
    }
    if (showApiKeyDialog) {
        var athleteId by remember { mutableStateOf("") }
        var apiKey by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showApiKeyDialog = false },
            title = { Text(localized("Intervals.icu API Key 연결", "Connect with API key")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(localized("Developer Settings에 표시된 Athlete ID와 API Key를 입력하세요.", "Enter the Athlete ID and API key from Developer Settings."))
                    OutlinedTextField(
                        athleteId, { athleteId = it },
                        label = { Text("Athlete ID") },
                        placeholder = { Text("i12345") },
                        singleLine = true,
                    )
                    OutlinedTextField(
                        apiKey, { apiKey = it },
                        label = { Text("API Key") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = athleteId.isNotBlank() && apiKey.isNotBlank(),
                    onClick = {
                        vm.connectIntervalsWithApiKey(athleteId, apiKey)
                        showApiKeyDialog = false
                    },
                ) { Text(localized("연결", "Connect")) }
            },
            dismissButton = { TextButton(onClick = { showApiKeyDialog = false }) { Text(localized("취소", "Cancel")) } },
        )
    }
}
