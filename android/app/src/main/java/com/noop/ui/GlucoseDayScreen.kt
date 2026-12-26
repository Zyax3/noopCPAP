package com.noop.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.noop.R
import com.noop.ai.AiCoach
import com.noop.analytics.CgmStats
import com.noop.analytics.MealResponse
import com.noop.analytics.MealStats
import com.noop.data.CgmStore
import com.noop.data.Meal
import com.noop.data.MealLog
import com.noop.ingest.CgmParsers.Reading
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlin.math.roundToInt

/** A meal with the glucose curve that followed it ([response] is null without enough readings). */
internal data class MealRow(val meal: Meal, val time: String, val response: MealResponse?)

/** A workout of the day. */
internal data class WorkoutLine(val time: String, val sport: String, val minutes: Int)

/** One day of glucose with its meals and workouts, ready to draw. */
internal data class GlucoseDay(
    val day: LocalDate,
    val summary: CgmStats.Summary?,
    val latest: Reading?,
    val chart: SeriesChart,
    val meals: List<MealRow>,
    val workouts: List<WorkoutLine>,
    /** Whether everything eaten that day is in the log. */
    val mealsComplete: Boolean = false,
)

private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

/** Read and score one day. Blocking database reads, so it switches to the IO dispatcher itself. */
internal suspend fun loadGlucoseDay(vm: AppViewModel, context: Context, day: LocalDate): GlucoseDay = withContext(Dispatchers.IO) {
    runCatching { MealLog.refresh(context, vm.repo) }
    val zone = ZoneId.systemDefault()
    val from = day.atStartOfDay(zone).toEpochSecond()
    val to = day.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1
    // Three more hours, so a late dinner still gets its full response.
    val readings = runCatching { CgmStore.get(context).range(from, to + 3 * 3600) }.getOrDefault(emptyList())
    val meals = MealLog.between(context, from, to + 3 * 3600)
    val workouts = runCatching { AiCoach(vm.repo, { vm.activeStrapId }).visibleWorkoutRows(from, to) }
        .getOrDefault(emptyList()).sortedBy { it.startTs }
    fun time(sec: Long) = Instant.ofEpochSecond(sec).atZone(zone).format(TIME)
    glucoseDay(day, from, to, readings, meals, ::time).copy(
        workouts = workouts.map { WorkoutLine(time(it.startTs), it.sport, ((it.endTs - it.startTs) / 60).toInt()) },
        mealsComplete = day in MealLog.contents(context).completeDays,
    ).let { d -> d.copy(chart = d.chart.copy(bands = workouts.map { SeriesBand(it.startTs, it.endTs) })) }
}

internal fun glucoseDay(
    day: LocalDate,
    fromSec: Long,
    toSec: Long,
    readings: List<Reading>,
    meals: List<Meal>,
    time: (Long) -> String,
): GlucoseDay {
    val today = readings.filter { it.epochSec <= toSec }
    val summary = CgmStats.summarize(today)
    val rows = meals.mapIndexedNotNull { i, meal ->
        if (meal.epochSec > toSec) return@mapIndexedNotNull null
        MealRow(meal, time(meal.epochSec), MealResponse.of(meal.epochSec, readings, meals.getOrNull(i + 1)?.epochSec))
    }
    return GlucoseDay(
        day = day,
        summary = summary,
        latest = today.lastOrNull(),
        chart = SeriesChart(
            points = today.map { ChartPoint(it.epochSec, it.mgdl) },
            fromSec = fromSec,
            toSec = toSec,
            yMin = minOf(50.0, (summary?.min ?: 50.0) - 5),
            yMax = maxOf(180.0, (summary?.max ?: 180.0) + 5),
            guides = listOf(CgmStats.LOW_MGDL, CgmStats.HIGH_MGDL),
            warnBelow = CgmStats.LOW_MGDL,
            maxGapSec = CgmStats.MAX_GAP_SEC,
            marks = rows.map { it.meal.epochSec },
        ),
        meals = rows,
        workouts = emptyList(),
    )
}

private var lastEntry: GlucoseDay? = null

/** Health-tab entry: today's curve and latest value; a tap opens the day view. Hidden without CGM data. */
@Composable
internal fun GlucoseEntryCard(vm: AppViewModel) {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    // Starts from the last result, so the card keeps its height when it scrolls back into the lazy list.
    val today by produceState(lastEntry?.takeIf { it.day == LocalDate.now() }, open) {
        if (withContext(Dispatchers.IO) { runCatching { CgmStore.get(context).isEmpty() }.getOrDefault(true) }) return@produceState
        value = loadGlucoseDay(vm, context, LocalDate.now()).also { lastEntry = it }
    }
    val d = today ?: return
    NoopCard(padding = Metrics.cardPadding, tint = Palette.metricPurple, modifier = Modifier.clickable { open = true }) {
        Column(verticalArrangement = Arrangement.spacedBy(Metrics.space12)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Overline(uiString(R.string.cgm_overline))
                    Text(uiString(R.string.glucose_day_title), style = NoopType.headline, color = Palette.textPrimary)
                }
                d.latest?.let { Text("${it.mgdl.roundToInt()} mg/dl", style = NoopType.chartValue, color = Palette.metricPurple) }
            }
            ThresholdSparkline(d.chart, line = Palette.metricPurple, mark = Palette.metricAmber)
            if (d.summary == null) Text(uiString(R.string.glucose_day_empty), style = NoopType.caption, color = Palette.textSecondary)
        }
    }
    if (open) {
        Dialog(onDismissRequest = { open = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            GlucoseDayScreen(vm, onClose = { open = false })
        }
    }
}

@Composable
private fun GlucoseDayScreen(vm: AppViewModel, onClose: () -> Unit) {
    val context = LocalContext.current
    var day by remember { mutableStateOf(LocalDate.now()) }
    val data by produceState<GlucoseDay?>(null, day) { value = loadGlucoseDay(vm, context, day) }
    LazyColumn(
        modifier = Modifier.fillMaxSize().background(Palette.surfaceBase).statusBarsPadding(),
        contentPadding = PaddingValues(horizontal = Metrics.cardPadding, vertical = Metrics.space12),
        verticalArrangement = Arrangement.spacedBy(Metrics.gap),
    ) {
        item(key = "title") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(uiString(R.string.glucose_day_title), style = NoopType.title2, color = Palette.textPrimary, modifier = Modifier.weight(1f))
                IconButton(onClick = onClose) {
                    Icon(Icons.Filled.Close, contentDescription = uiString(R.string.strength_close), tint = Palette.textSecondary)
                }
            }
        }
        item(key = "day") { DaySwitcher(day, onChange = { day = it }) }
        val d = data ?: return@LazyColumn
        item(key = "chart") { DayChartCard(d) }
        item(key = "meals") { SectionHeader(uiString(R.string.glucose_meals)) }
        nutrients(MealStats.total(d.meals.map { it.meal }))?.let { sum ->
            item(key = "sum") {
                Column {
                    Text(uiString(R.string.glucose_day_sum, sum), style = NoopType.caption, color = Palette.textPrimary)
                    if (!d.mealsComplete) {
                        Text(uiString(R.string.glucose_day_incomplete), style = NoopType.footnote, color = Palette.textTertiary)
                    }
                }
            }
        }
        if (d.meals.isEmpty()) {
            item(key = "no-meals") {
                Text(uiString(R.string.glucose_no_meals, MealLog.FILE_NAME), style = NoopType.caption, color = Palette.textSecondary)
            }
        }
        items(d.meals, key = { "meal-${it.meal.epochSec}-${it.meal.title}" }) { MealCard(it) }
        if (d.workouts.isNotEmpty()) {
            item(key = "workouts") { WorkoutsCard(d.workouts) }
        }
    }
}

@Composable
private fun DaySwitcher(day: LocalDate, onChange: (LocalDate) -> Unit) {
    val format = remember { DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { onChange(day.minusDays(1)) }) {
            Icon(Icons.Filled.ChevronLeft, contentDescription = uiString(R.string.glucose_previous_day), tint = Palette.textSecondary)
        }
        Text(day.format(format), style = NoopType.headline, color = Palette.textPrimary, modifier = Modifier.weight(1f))
        val canGoForward = day.isBefore(LocalDate.now())
        IconButton(onClick = { onChange(day.plusDays(1)) }, enabled = canGoForward) {
            Icon(
                Icons.Filled.ChevronRight,
                contentDescription = uiString(R.string.glucose_next_day),
                tint = if (canGoForward) Palette.textSecondary else Palette.hairline,
            )
        }
    }
}

@Composable
private fun DayChartCard(d: GlucoseDay) {
    NoopCard(padding = Metrics.cardPadding, tint = Palette.metricPurple) {
        Column(verticalArrangement = Arrangement.spacedBy(Metrics.space8)) {
            val s = d.summary
            if (s == null) {
                Text(uiString(R.string.glucose_day_empty), style = NoopType.caption, color = Palette.textSecondary)
                return@Column
            }
            ThresholdSparkline(d.chart, line = Palette.metricPurple, mark = Palette.metricAmber, height = 180.dp)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                for (label in listOf("00", "06", "12", "18", "24")) {
                    Text(label, style = NoopType.captionNumber, color = Palette.textTertiary)
                }
            }
            Text(uiString(R.string.glucose_legend), style = NoopType.footnote, color = Palette.textTertiary)
            FigureRow(
                uiString(R.string.cgm_mean) to "${s.mean.roundToInt()}",
                uiString(R.string.cgm_range) to "${s.min.roundToInt()}–${s.max.roundToInt()}",
                uiString(R.string.cgm_in_range) to "${s.tirPct.roundToInt()} %",
            )
        }
    }
}

@Composable
private fun MealCard(row: MealRow) {
    val meal = row.meal
    NoopCard(padding = Metrics.cardPadding) {
        Column(verticalArrangement = Arrangement.spacedBy(Metrics.space8)) {
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(Metrics.space12)) {
                Text(row.time, style = NoopType.captionNumber, color = Palette.metricAmber)
                Column(modifier = Modifier.weight(1f)) {
                    Text(meal.title, style = NoopType.headline, color = Palette.textPrimary)
                    meal.details?.let { Text(it, style = NoopType.caption, color = Palette.textSecondary) }
                    nutrients(meal)?.let { Text(uiString(R.string.glucose_estimated, it), style = NoopType.caption, color = Palette.textSecondary) }
                }
            }
            val r = row.response
            if (r == null) {
                Text(uiString(R.string.glucose_no_response), style = NoopType.caption, color = Palette.textTertiary)
            } else {
                FigureRow(
                    uiString(R.string.glucose_before) to (r.before?.let { "${it.roundToInt()}" } ?: "—"),
                    uiString(R.string.glucose_peak) to uiString(R.string.glucose_peak_value, r.peak.roundToInt(), r.minutesToPeak),
                    uiString(R.string.glucose_after_2h) to (r.after2h?.let { "${it.roundToInt()}" } ?: "—"),
                    uiString(R.string.glucose_low_after) to "${r.lowAfter.roundToInt()}",
                )
                if (r.secondMealWithin2h) {
                    Text(uiString(R.string.glucose_second_meal), style = NoopType.footnote, color = Palette.textTertiary)
                }
            }
            meal.note?.let { Text(it, style = NoopType.footnote, color = Palette.textTertiary) }
        }
    }
}

@Composable
private fun WorkoutsCard(workouts: List<WorkoutLine>) {
    NoopCard(padding = Metrics.cardPadding, tint = Palette.effortColor) {
        Column(verticalArrangement = Arrangement.spacedBy(Metrics.space4)) {
            Overline(uiString(R.string.glucose_workouts))
            for (w in workouts) {
                Text("${w.time}  ${w.sport} · ${w.minutes} min", style = NoopType.caption, color = Palette.textPrimary)
            }
        }
    }
}

/** Equal-width label-over-value columns, shared by the fork's glucose cards. */
@Composable
internal fun FigureRow(vararg figures: Pair<String, String>) {
    Row(modifier = Modifier.fillMaxWidth()) {
        for ((label, value) in figures) {
            Column(modifier = Modifier.weight(1f)) {
                Overline(label, color = Palette.textTertiary)
                Text(value, style = NoopType.captionNumber, color = Palette.textPrimary)
            }
        }
    }
}

private fun nutrients(meal: Meal?): String? {
    if (meal == null) return null
    val parts = listOfNotNull(
        meal.carbsG?.let { uiString(R.string.glucose_carbs, it.roundToInt()) },
        meal.proteinG?.let { uiString(R.string.glucose_protein, it.roundToInt()) },
        meal.fatG?.let { uiString(R.string.glucose_fat, it.roundToInt()) },
        meal.kcal?.let { uiString(R.string.glucose_kcal, it.roundToInt()) },
    )
    return if (parts.isEmpty()) null else parts.joinToString(" · ")
}
