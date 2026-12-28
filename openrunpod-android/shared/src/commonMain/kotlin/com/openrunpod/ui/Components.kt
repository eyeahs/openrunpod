package com.openrunpod.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import com.openrunpod.platform.formatUs

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LabelAdjustment(
    title: String,
    value: String,
    largeStep: Double,
    smallStep: Double,
    onAdjust: (Double) -> Unit,
) {
    Column {
        Text("$title · $value", style = MaterialTheme.typography.titleSmall)
        FlowRow {
            listOf(-largeStep, -smallStep, smallStep, largeStep).forEach { step ->
                TextButton(onClick = { onAdjust(step) }) {
                    Text(formatUs("%+.1f", step))
                }
            }
        }
    }
}

internal fun pace(mps: Double): String {
    if (mps < 0.5) return ""
    val secPerKm = (1000 / mps).toInt()
    return formatUs("%d:%02d /km", secPerKm / 60, secPerKm % 60)
}
