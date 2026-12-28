package com.openrunpod.intervals.ui

import com.openrunpod.intervals.workoutDisplayName
import com.openrunpod.ui.localized
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.openrunpod.data.IntervalsCalendarEntry
import com.openrunpod.data.IntervalsRunResult
import com.openrunpod.data.IntervalsWeek
import com.openrunpod.platform.formatUs
import com.openrunpod.ui.distanceText
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/** The IntervalsGym weekly list's date sections, routine/result cards, and inline preview graphs. */
@Composable
internal fun WeeklyTrainingCalendar(
    week: IntervalsWeek,
    canRead: Boolean,
    saved: List<IntervalsRunResult>,
    onWeek: (Int?) -> Unit,
    onSelectRun: (String) -> Unit,
    onSelectResult: (String) -> Unit,
    header: @Composable () -> Unit,
) {
    val date = remember(week.from) { runCatching { LocalDate.parse(week.from) }.getOrNull() }
    val grouped = remember(week, saved) { week.trainingRows(saved).groupBy { it.entry.date } }
    var details by remember(week.from) { mutableStateOf<WeeklyTrainingRow?>(null) }
    val pager = rememberPagerState(initialPage = 1) { 3 }
    LaunchedEffect(pager.settledPage, canRead) {
        if (canRead && pager.settledPage != 1) {
            onWeek(pager.settledPage - 1)
            pager.scrollToPage(1)
        }
    }

    IntervalsGymTheme {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column {
                Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    header()
                }
                if (canRead && date != null) {
                    WeeklyHeader(date, onWeek)
                    if (week.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    week.error?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 6.dp), color = MaterialTheme.colorScheme.error) }
                    HorizontalPager(state = pager, modifier = Modifier.weight(1f)) { page ->
                        val weekStart = date.plusWeeks((page - 1).toLong())
                        val days = remember(weekStart) { List(7) { weekStart.plusDays(it.toLong()) } }
                        LazyColumn(
                            Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            items(days, key = { it.toString() }) { day ->
                                val rows = if (page == 1) grouped[day.toString()].orEmpty() else emptyList()
                                TrainingDaySection(day, rows) { row ->
                                    when {
                                        row.localResult != null -> onSelectResult(row.localResult.id)
                                        row.entry.planned && row.entry.isRun -> onSelectRun(row.entry.id)
                                        else -> details = row
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        details?.let { row ->
            AlertDialog(
                onDismissRequest = { details = null },
                title = { Text(workoutDisplayName(row.entry.name)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        TrainingMetrics(row.entry)
                        WeeklyWorkoutGraph(row.graphWorkout, 112.dp)
                        row.entry.description.takeIf(String::isNotBlank)?.let {
                            Text(it, maxLines = 5, overflow = TextOverflow.Ellipsis)
                        }
                    }
                },
                confirmButton = {
                    val plan = row.plan?.takeIf { it.isRun }
                    TextButton(onClick = {
                        details = null
                        if (plan != null) onSelectRun(plan.id)
                    }) { Text(if (plan == null) localized("닫기", "Close") else localized("계획 보기", "View plan")) }
                },
                dismissButton = {
                    if (row.plan?.isRun == true) TextButton(onClick = { details = null }) { Text(localized("닫기", "Close")) }
                },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WeeklyHeader(from: LocalDate, onWeek: (Int?) -> Unit) {
    var showDatePicker by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { onWeek(-1) }) {
            Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = localized("이전 주", "Previous week"))
        }
        Column(
            Modifier.weight(1f).clip(RoundedCornerShape(20.dp))
                .clickable { showDatePicker = true }.padding(horizontal = 4.dp, vertical = 2.dp),
        ) {
            Text(localized("주간 훈련", "Training week"), style = MaterialTheme.typography.titleLarge)
            Text("${weekDate(from)} – ${weekDate(from.plusDays(6))}",
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (LocalDate.now() !in from..from.plusDays(6)) {
            IconButton(onClick = { onWeek(null) }) { Icon(TrainingToday, contentDescription = localized("오늘로 이동", "Go to today")) }
        }
        IconButton(onClick = { onWeek(0) }) { Icon(Icons.Outlined.Refresh, contentDescription = localized("새로고침", "Refresh")) }
        IconButton(onClick = { onWeek(1) }) {
            Icon(Icons.AutoMirrored.Outlined.ArrowForward, contentDescription = localized("다음 주", "Next week"))
        }
    }
    if (showDatePicker) {
        val state = rememberDatePickerState(initialSelectedDateMillis = from.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli())
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(onClick = {
                    state.selectedDateMillis?.let {
                        val monday = Instant.ofEpochMilli(it).atOffset(ZoneOffset.UTC).toLocalDate()
                            .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                        onWeek(ChronoUnit.WEEKS.between(from, monday).toInt())
                    }
                    showDatePicker = false
                }) { Text(localized("이동", "Go")) }
            },
            dismissButton = { TextButton(onClick = { showDatePicker = false }) { Text(localized("취소", "Cancel")) } },
        ) { DatePicker(state) }
    }
}

@Composable
private fun TrainingDaySection(day: LocalDate, rows: List<WeeklyTrainingRow>, onSelect: (WeeklyTrainingRow) -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant).padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(weekDate(day), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(8.dp))
                Text(day.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.forLanguageTag(localized("ko", "en"))),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.weight(1f))
                Text(localized("${rows.size}개", "${rows.size}"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.62f)))
        }
        rows.forEach { row -> TrainingItemRow(row) { onSelect(row) } }
    }
}

@Composable
private fun TrainingItemRow(row: WeeklyTrainingRow, onClick: () -> Unit) {
    val entry = row.entry
    val graphWorkout = row.graphWorkout
    val graphSport = graphWorkout.graphSportType()
    val hasGraph = graphWorkout.steps.isNotEmpty() &&
        (graphSport == TrainingSportType.RUNNING || graphSport == TrainingSportType.CYCLING)
    Card(
        Modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (entry.planned || row.plan != null) TrainingIndicator(MaterialTheme.colorScheme.primary) {
                    Icon(TrainingSchedule, localized("예정 운동", "Planned workout"), Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                }
                if (!entry.planned) {
                    if (row.plan != null) Spacer(Modifier.width(4.dp))
                    TrainingIndicator(MaterialTheme.colorScheme.primary) { ResultCheckIcon() }
                }
                Spacer(Modifier.width(6.dp))
                TrainingSportIndicator(entry.graphSportType())
                Spacer(Modifier.width(8.dp))
                Text(workoutDisplayName(entry.name), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(10.dp))
            TrainingMetrics(entry)
            if (hasGraph) {
                WeeklyWorkoutGraph(graphWorkout, 112.dp, topPadding = 10.dp)
            } else {
                entry.description.takeIf(String::isNotBlank)?.let {
                    Text(it, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            row.localResult?.let { result ->
                Text(
                    if (result.uploaded) localized("로컬 러닝 기록 저장됨 · Intervals.icu 업로드됨", "Run saved and uploaded to Intervals.icu") else localized("로컬 러닝 기록 저장됨", "Run saved"),
                    Modifier.padding(top = 10.dp), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
internal fun WeeklyWorkoutGraph(entry: IntervalsCalendarEntry, height: Dp, topPadding: Dp = 0.dp) {
    val blocks = remember(entry) { entry.workoutGraphBlocks() }
    if (blocks.isEmpty()) return
    val sport = entry.graphSportType()
    RoutineWorkoutGraphCanvas(
        blocks = blocks,
        totalSeconds = (entry.durationMs?.div(1000)?.toInt() ?: blocks.last().endSecond).coerceAtLeast(blocks.last().endSecond),
        modifier = Modifier.padding(top = topPadding),
        height = height,
        sportType = sport,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrainingMetrics(entry: IntervalsCalendarEntry) {
    val metrics = listOfNotNull(
        entry.time.takeIf(String::isNotBlank)?.let { TrainingToday to it },
        entry.durationMs?.let { TrainingSchedule to formatDuration((it / 1000).toInt()) },
        entry.distanceM?.takeIf { it > 0.0 }?.let { TrainingRoute to distanceText(it) },
        entry.weightLiftedKg?.let { TrainingFitnessCenter to formatUs("%.1f kg", it) },
        entry.trainingLoad?.let { TrainingSpeed to "Load $it" },
    )
    if (metrics.isEmpty()) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        metrics.forEach { (icon, text) -> MetricChip(icon, text) }
    }
}

@Composable
private fun MetricChip(icon: ImageVector, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(15.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(4.dp))
        Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun TrainingIndicator(color: Color, content: @Composable () -> Unit) {
    Box(
        Modifier.size(24.dp).clip(RoundedCornerShape(999.dp)).background(color.copy(alpha = 0.14f)),
        contentAlignment = Alignment.Center,
    ) { content() }
}

@Composable
private fun TrainingSportIndicator(sport: TrainingSportType) {
    val colors = MaterialTheme.colorScheme
    val (icon, tint) = when (sport) {
        TrainingSportType.RUNNING -> TrainingDirectionsRun to colors.tertiary
        TrainingSportType.CYCLING -> TrainingDirectionsBike to colors.secondary
        TrainingSportType.STRENGTH -> TrainingFitnessCenter to colors.primary
        TrainingSportType.OTHER -> TrainingRoute to colors.onSurfaceVariant
    }
    TrainingIndicator(tint) { Icon(icon, null, Modifier.size(16.dp), tint = tint) }
}

@Composable
private fun ResultCheckIcon() {
    val color = MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(16.dp).semantics { contentDescription = localized("완료 활동", "Completed activity") }) {
        val strokeWidth = size.minDimension * 0.11f
        drawCircle(color.copy(alpha = 0.18f), radius = size.minDimension / 2)
        drawCircle(color, radius = size.minDimension / 2 - strokeWidth / 2, style = Stroke(strokeWidth))
        val joint = Offset(size.width * 0.44f, size.height * 0.69f)
        drawLine(color, Offset(size.width * 0.28f, size.height * 0.53f), joint, strokeWidth * 1.35f, StrokeCap.Round)
        drawLine(color, joint, Offset(size.width * 0.74f, size.height * 0.34f), strokeWidth * 1.35f, StrokeCap.Round)
    }
}

private fun weekDate(day: LocalDate) = localized(
    "${day.monthValue}월 ${day.dayOfMonth}일",
    day.format(java.time.format.DateTimeFormatter.ofPattern("MMM d", java.util.Locale.ENGLISH)),
)
