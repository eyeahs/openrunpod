package com.openrunpod.ui

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

@Composable
internal fun TipPopup(title: String, text: String, iconOnly: Boolean = false, icon: String = "ⓘ") {
    var open by rememberSaveable { mutableStateOf(false) }
    val description = Modifier.semantics { contentDescription = localized("$title 도움말", "$title help") }
    if (iconOnly) {
        IconButton(onClick = { open = true }, modifier = description) {
            Text(icon, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary)
        }
    } else {
        TextButton(onClick = { open = true }, modifier = description) { Text(localized("도움말", "Help")) }
    }

    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(title) },
            text = { Text(text, modifier = Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { open = false }) { Text(localized("닫기", "Close")) } },
        )
    }
}
