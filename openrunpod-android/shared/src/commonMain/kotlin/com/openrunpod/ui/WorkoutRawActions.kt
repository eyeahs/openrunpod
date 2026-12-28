package com.openrunpod.ui

import androidx.compose.runtime.Composable
import com.openrunpod.data.SessionSummary

@Composable
internal expect fun WorkoutRawActions(vm: MainViewModel, session: SessionSummary, disabled: Boolean)
