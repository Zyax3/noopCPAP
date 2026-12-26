package com.noop.ui

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.noop.R
import com.noop.ai.AiCoach
import com.noop.analytics.BioAgeEngine
import com.noop.analytics.BioAgeEngine.Factor
import com.noop.analytics.BioAgeInputs
import com.noop.data.WhoopRepository
import com.noop.strength.LiftStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs

/** Everything the Biological Age screen shows, computed once off the main thread. */
internal data class BioAgeData(
    val long: BioAgeEngine.Result,
    val short: BioAgeEngine.Result?,
    val pace: Double?,
    val history: List<Pair<LocalDate, Double>>,
    val missing: List<Factor>,
)

/** Load and compute (noopCPAP fork). Null when fewer than [BioAgeEngine.MIN_FACTORS] habits have data. */
internal suspend fun loadBioAge(vm: AppViewModel, context: Context): BioAgeData? = withContext(Dispatchers.IO) {
    val profile = ProfileStore.from(context)
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val active = vm.activeStrapId
    val repo = vm.repo
    val historyWeeks = 26
    val from = today.minusDays((BioAgeEngine.LONG_WINDOW_DAYS + historyWeeks * 7).toLong())
    val fromSec = from.atStartOfDay(zone).toEpochSecond()
    val nowSec = System.currentTimeMillis() / 1000
    val fromKey = from.toString(); val toKey = "9999-12-31"

    val days = runCatching { repo.daysMerged(active) }.getOrDefault(emptyList())
    val sleeps = runCatching { repo.sleepSessionsMerged(active, fromSec, nowSec) }.getOrDefault(emptyList())
    val workouts = runCatching { AiCoach(repo, { active }).visibleWorkoutRows(fromSec, nowSec) }.getOrDefault(emptyList())
    val lifts = runCatching { LiftStore.of(context).sessionsBetween(fromSec, nowSec) }.getOrDefault(emptyList())
        .mapNotNull { s -> s.endTs?.let { s.startTs to it } }
    val ids = linkedSetOf(active, WhoopRepository.WHOOP_SOURCE)
    val consistency = HashMap<String, Double>()
    for (id in ids) runCatching { repo.metricSeries(id, "sleep_consistency", fromKey, toKey) }.getOrDefault(emptyList())
        .forEach { consistency.putIfAbsent(it.day, it.value) }
    val vo2 = runCatching { repo.metricSeriesComputedUnion(active, "vo2max_est", fromKey, toKey) }.getOrDefault(emptyList())
        .associate { it.day to it.value }
    val fat = HashMap<String, Double>()
    runCatching { repo.metricSeries("health-connect", "body_fat", fromKey, toKey) }.getOrDefault(emptyList())
        .forEach { fat[it.day] = it.value }
    for (id in ids) runCatching { repo.labMarkersByKey(id, "body_fat") }.getOrDefault(emptyList()).forEach { m ->
        val v = m.value ?: return@forEach
        fat[Instant.ofEpochSecond(m.takenAt).atZone(zone).toLocalDate().toString()] = v
    }

    val builder = BioAgeInputs(
        age = profile.age.toDouble(), sex = profile.sex, hrMax = profile.hrMax.toDouble(),
        daily = days, sleeps = sleeps, workouts = workouts, liftSessions = lifts,
        importedConsistency = consistency, vo2ByDay = vo2, bodyFatByDay = fat, zone = zone,
    )
    val longInputs = builder.inputs(today, BioAgeEngine.LONG_WINDOW_DAYS)
    val long = BioAgeEngine.compute(longInputs) ?: return@withContext null
    val short = BioAgeEngine.compute(builder.inputs(today, BioAgeEngine.SHORT_WINDOW_DAYS))
    val pace = short?.let { BioAgeEngine.paceOfAging(long.deltaYears, it.deltaYears) }
    val history = (historyWeeks downTo 0).mapNotNull { w ->
        val end = today.minusDays(w * 7L)
        BioAgeEngine.compute(builder.inputs(end, BioAgeEngine.LONG_WINDOW_DAYS))?.let { end to it.bioAge }
    }
    val present = long.contributions.map { it.factor }.toSet()
    BioAgeData(long, short, pace, history, Factor.values().filter { it !in present })
}

/**
 * The last result, kept while the app runs. The entry card sits in a lazy list and starts over whenever it
 * scrolls back into view; without this it re-read half a year of data and recomputed 27 windows each time.
 */
private object BioAgeCache {
    private const val MAX_AGE_MS = 15 * 60_000L
    var data: BioAgeData? = null
        private set
    private var storedAtMs = 0L

    fun isFresh() = data != null && System.currentTimeMillis() - storedAtMs < MAX_AGE_MS
    fun store(value: BioAgeData?) { data = value; storedAtMs = System.currentTimeMillis() }
}

/** Compact Health-screen entry: the number and its pace; a tap opens the full screen. */
@Composable
internal fun BioAgeEntryCard(vm: AppViewModel) {
    val context = LocalContext.current
    var data by remember { mutableStateOf(BioAgeCache.data) }
    var loaded by remember { mutableStateOf(data != null) }
    var open by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!BioAgeCache.isFresh()) data = runCatching { loadBioAge(vm, context) }.getOrNull().also(BioAgeCache::store)
        loaded = true
    }
    NoopCard(padding = Metrics.cardPadding, modifier = Modifier.clickable(enabled = data != null) { open = true }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Overline(uiString(R.string.bio_overline))
                Text(uiString(R.string.bio_title), style = NoopType.headline, color = Palette.textPrimary)
                val d = data
                Text(
                    when {
                        d != null -> deltaText(d.long.deltaYears, d.long.age)
                        loaded -> uiString(R.string.bio_not_enough)
                        else -> "…"
                    },
                    style = NoopType.caption, color = Palette.textSecondary,
                )
            }
            data?.let { d ->
                Column(horizontalAlignment = Alignment.End) {
                    Text(fmt1(d.long.bioAge), style = NoopType.tileValue, color = Palette.textPrimary)
                    d.pace?.let { Text(uiString(R.string.bio_pace_value, fmt1(it)), style = NoopType.captionNumber, color = paceColor(it)) }
                }
            }
        }
    }
    val d = data
    if (open && d != null) {
        Dialog(onDismissRequest = { open = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            BioAgeScreen(d, onClose = { open = false })
        }
    }
}

@Composable
private fun BioAgeScreen(d: BioAgeData, onClose: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().background(Palette.surfaceBase).statusBarsPadding()
            .verticalScroll(rememberScrollState()).padding(horizontal = Metrics.cardPadding, vertical = Metrics.space12),
        verticalArrangement = Arrangement.spacedBy(Metrics.gap),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(uiString(R.string.bio_title), style = NoopType.title2, color = Palette.textPrimary, modifier = Modifier.weight(1f))
            IconButton(onClick = onClose) { Icon(Icons.Filled.Close, contentDescription = uiString(R.string.strength_close), tint = Palette.textSecondary) }
        }

        NoopCard(padding = Metrics.cardPadding) {
            Column(verticalArrangement = Arrangement.spacedBy(Metrics.space8)) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Column(modifier = Modifier.weight(1f)) {
                        Overline(uiString(R.string.bio_overline))
                        Text(fmt1(d.long.bioAge), style = NoopType.number(44f), color = Palette.textPrimary)
                        Text(deltaText(d.long.deltaYears, d.long.age), style = NoopType.caption,
                            color = if (d.long.deltaYears <= 0) Palette.statusPositive else Palette.statusWarning)
                    }
                    d.pace?.let { p ->
                        Column(horizontalAlignment = Alignment.End) {
                            Overline(uiString(R.string.bio_pace), color = Palette.textTertiary)
                            Text("${fmt1(p)}x", style = NoopType.number(28f), color = paceColor(p))
                            Text(paceLabel(p), style = NoopType.caption, color = paceColor(p))
                        }
                    }
                }
                if (d.history.size >= 2) BioAgeChart(d.history, d.long.age)
                Text(uiString(R.string.bio_windows), style = NoopType.footnote, color = Palette.textTertiary)
            }
        }

        SectionHeader(uiString(R.string.bio_factors), overline = uiString(R.string.bio_factors_overline))
        d.long.contributions.sortedByDescending { abs(it.years) }.forEach { c ->
            val short = d.short?.contributions?.firstOrNull { it.factor == c.factor }
            FactorRow(c, short)
        }
        if (d.missing.isNotEmpty()) {
            NoopCard(padding = Metrics.cardPadding) {
                Column(verticalArrangement = Arrangement.spacedBy(Metrics.space4)) {
                    Overline(uiString(R.string.bio_missing))
                    d.missing.forEach { f ->
                        Text("• ${factorName(f)}: ${missingHint(f)}", style = NoopType.caption, color = Palette.textSecondary)
                    }
                }
            }
        }
        Text(uiString(R.string.bio_disclaimer), style = NoopType.footnote, color = Palette.textTertiary)
        Spacer(Modifier.height(Metrics.sectionGap))
    }
}

@Composable
private fun FactorRow(c: BioAgeEngine.Contribution, short: BioAgeEngine.Contribution?) {
    NoopCard(padding = Metrics.cardPadding) {
        Column(verticalArrangement = Arrangement.spacedBy(Metrics.space4)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(factorName(c.factor), style = NoopType.headline, color = Palette.textPrimary, modifier = Modifier.weight(1f))
                val y = c.years
                Text(
                    (if (y > 0) "+" else if (y < 0) "−" else "±") + uiString(R.string.bio_years_short, fmt1(abs(y))),
                    style = NoopType.bodyNumber,
                    color = when { y > 0.05 -> Palette.statusWarning; y < -0.05 -> Palette.statusPositive; else -> Palette.textSecondary },
                )
            }
            Text(
                uiString(R.string.bio_value_target, formatValue(c.factor, c.value), formatTarget(c.factor, c.target)),
                style = NoopType.caption, color = Palette.textSecondary,
            )
            short?.let {
                Text(uiString(R.string.bio_last30, formatValue(it.factor, it.value)), style = NoopType.caption, color = Palette.textTertiary)
            }
            Text(factorTip(c.factor), style = NoopType.footnote, color = Palette.textTertiary)
        }
    }
}

@Composable
private fun BioAgeChart(points: List<Pair<LocalDate, Double>>, age: Double) {
    val line = Palette.accent
    val guide = Palette.textTertiary
    Canvas(modifier = Modifier.fillMaxWidth().height(90.dp)) {
        val lo = minOf(points.minOf { it.second }, age) - 1
        val hi = maxOf(points.maxOf { it.second }, age) + 1
        fun x(i: Int) = i.toFloat() / (points.size - 1) * size.width
        fun y(v: Double) = (size.height * (1 - (v - lo) / (hi - lo))).toFloat()
        drawLine(guide, Offset(0f, y(age)), Offset(size.width, y(age)), strokeWidth = 1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f)))
        val path = Path()
        points.forEachIndexed { i, (_, v) -> if (i == 0) path.moveTo(x(i), y(v)) else path.lineTo(x(i), y(v)) }
        drawPath(path, line, style = Stroke(width = 2.dp.toPx()))
        drawCircle(line, radius = 3.dp.toPx(), center = Offset(x(points.size - 1), y(points.last().second)))
    }
}

// ── Formatting ───────────────────────────────────────────────────────────────────────────────

private fun fmt1(v: Double) = String.format(Locale.GERMANY, "%.1f", v)
private fun fmt0(v: Double) = String.format(Locale.GERMANY, "%,.0f", v)

@Composable
private fun deltaText(delta: Double, age: Double): String = when {
    abs(delta) < 0.25 -> uiString(R.string.bio_same_age, age.toInt())
    delta < 0 -> uiString(R.string.bio_younger, fmt1(-delta), age.toInt())
    else -> uiString(R.string.bio_older, fmt1(delta), age.toInt())
}

@Composable
private fun paceColor(p: Double): Color = when {
    p > 1.05 -> Palette.statusWarning
    p < 0.95 -> Palette.statusPositive
    else -> Palette.textSecondary
}

@Composable
private fun paceLabel(p: Double): String = when {
    p > 1.05 -> uiString(R.string.bio_pace_fast)
    p < 0.0 -> uiString(R.string.bio_pace_reversing)
    p < 0.95 -> uiString(R.string.bio_pace_slow)
    else -> uiString(R.string.bio_pace_steady)
}

@Composable
private fun factorName(f: Factor): String = uiString(when (f) {
    Factor.SLEEP -> R.string.bio_f_sleep
    Factor.CONSISTENCY -> R.string.bio_f_consistency
    Factor.STEPS -> R.string.bio_f_steps
    Factor.ZONE13 -> R.string.bio_f_zone13
    Factor.ZONE45 -> R.string.bio_f_zone45
    Factor.STRENGTH -> R.string.bio_f_strength
    Factor.VO2MAX -> R.string.bio_f_vo2
    Factor.RHR -> R.string.bio_f_rhr
    Factor.LEAN -> R.string.bio_f_lean
})

@Composable
private fun factorTip(f: Factor): String = uiString(when (f) {
    Factor.SLEEP -> R.string.bio_t_sleep
    Factor.CONSISTENCY -> R.string.bio_t_consistency
    Factor.STEPS -> R.string.bio_t_steps
    Factor.ZONE13 -> R.string.bio_t_zone13
    Factor.ZONE45 -> R.string.bio_t_zone45
    Factor.STRENGTH -> R.string.bio_t_strength
    Factor.VO2MAX -> R.string.bio_t_vo2
    Factor.RHR -> R.string.bio_t_rhr
    Factor.LEAN -> R.string.bio_t_lean
})

@Composable
private fun missingHint(f: Factor): String = uiString(when (f) {
    Factor.LEAN -> R.string.bio_m_lean
    Factor.VO2MAX -> R.string.bio_m_vo2
    else -> R.string.bio_m_generic
})

private fun formatValue(f: Factor, v: Double): String = when (f) {
    Factor.SLEEP -> "${fmt1(v)} h"
    Factor.CONSISTENCY, Factor.LEAN -> "${fmt0(v)} %"
    Factor.STEPS -> fmt0(v)
    Factor.ZONE13, Factor.ZONE45, Factor.STRENGTH -> "${fmt0(v)} min/Wo"
    Factor.VO2MAX -> "${fmt1(v)} ml/kg/min"
    Factor.RHR -> "${fmt0(v)} bpm"
}

private fun formatTarget(f: Factor, t: Double): String = when (f) {
    Factor.RHR -> "≤ ${formatValue(f, t)}"
    else -> "≥ ${formatValue(f, t)}"
}
