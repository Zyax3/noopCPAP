package com.noop.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.FitnessCenter
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.noop.R
import com.noop.analytics.LiftMetrics
import com.noop.analytics.WorkoutSport
import com.noop.data.LiftMuscle
import com.noop.data.LiftProgramItemRow
import com.noop.data.LiftProgramRow
import com.noop.data.LiftSessionRow
import com.noop.data.LiftSetEntity
import com.noop.strength.Equipment
import com.noop.strength.ExerciseLibrary
import com.noop.strength.LiftStore
import com.noop.strength.StrengthPrefs
import com.noop.strength.WorkoutImport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Strength Trainer (noopCPAP fork, Android-only): workouts Claude designs (imported as a file or pasted
 * text), an interactive session that logs every set with weight and reps, a rest timer, live heart rate
 * and effort from the strap (the session runs as a NOOP "Strength" workout when the strap is connected),
 * history and bests, and a how-to for every exercise. Data lives in NOOP's existing Lift Log tables.
 */

private sealed class StrengthPage {
    object Hub : StrengthPage()
    data class Program(val id: String) : StrengthPage()
    data class Session(val id: String) : StrengthPage()
    data class Exercise(val name: String) : StrengthPage()
    object Library : StrengthPage()
    data class History(val session: LiftSessionRow) : StrengthPage()
}

/** Workouts-screen entry card; opens the trainer full-screen. */
@Composable
internal fun StrengthTrainerEntryCard(vm: AppViewModel) {
    var open by remember { mutableStateOf(false) }
    NoopCard(padding = Metrics.cardPadding, modifier = Modifier.clickable { open = true }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.FitnessCenter, contentDescription = null, tint = Palette.effortColor, modifier = Modifier.size(28.dp))
            Spacer(Modifier.width(Metrics.space12))
            Column(modifier = Modifier.weight(1f)) {
                Text(uiString(R.string.strength_title), style = NoopType.headline, color = Palette.textPrimary)
                Text(uiString(R.string.strength_entry_subtitle), style = NoopType.caption, color = Palette.textSecondary)
            }
        }
    }
    if (open) {
        Dialog(onDismissRequest = { open = false }, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = false)) {
            StrengthTrainerScreen(vm, onClose = { open = false })
        }
    }
}

@Composable
private fun StrengthTrainerScreen(vm: AppViewModel, onClose: () -> Unit) {
    val stack = remember { mutableStateListOf<StrengthPage>(StrengthPage.Hub) }
    val page = stack.last()
    fun push(p: StrengthPage) { stack.add(p) }
    fun pop() { if (stack.size > 1) stack.removeAt(stack.size - 1) else onClose() }
    fun home() { while (stack.size > 1) stack.removeAt(stack.size - 1) }
    BackHandler { pop() }

    Column(modifier = Modifier.fillMaxSize().background(Palette.surfaceBase).statusBarsPadding()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = Metrics.space4)) {
            IconButton(onClick = { pop() }) {
                Icon(
                    if (stack.size > 1) Icons.AutoMirrored.Filled.ArrowBack else Icons.Filled.Close,
                    contentDescription = uiString(R.string.strength_close), tint = Palette.textSecondary,
                )
            }
            Text(
                when (page) {
                    is StrengthPage.Hub -> uiString(R.string.strength_title)
                    is StrengthPage.Library -> uiString(R.string.strength_library)
                    is StrengthPage.Exercise -> page.name
                    is StrengthPage.History -> uiString(R.string.strength_session_history)
                    else -> ""
                },
                style = NoopType.title2, color = Palette.textPrimary,
            )
        }
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = Metrics.cardPadding, vertical = Metrics.space8),
            verticalArrangement = Arrangement.spacedBy(Metrics.gap),
        ) {
            when (page) {
                is StrengthPage.Hub -> HubPage(
                    onProgram = { push(StrengthPage.Program(it)) },
                    onResume = { push(StrengthPage.Session(it)) },
                    onLibrary = { push(StrengthPage.Library) },
                    onHistory = { push(StrengthPage.History(it)) },
                )
                is StrengthPage.Program -> ProgramPage(vm, page.id,
                    onExercise = { push(StrengthPage.Exercise(it)) },
                    onStarted = { push(StrengthPage.Session(it)) },
                    onDeleted = { pop() })
                is StrengthPage.Session -> SessionPage(vm, page.id,
                    onExercise = { push(StrengthPage.Exercise(it)) },
                    onDone = { home() })
                is StrengthPage.Exercise -> ExercisePage(page.name)
                is StrengthPage.Library -> LibraryPage(onExercise = { push(StrengthPage.Exercise(it)) })
                is StrengthPage.History -> HistoryPage(page.session, onExercise = { push(StrengthPage.Exercise(it)) }, onDeleted = { pop() })
            }
            Spacer(Modifier.height(Metrics.sectionGap))
        }
    }
}

// ── Hub ──────────────────────────────────────────────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HubPage(onProgram: (String) -> Unit, onResume: (String) -> Unit, onLibrary: () -> Unit, onHistory: (LiftSessionRow) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    var refresh by remember { mutableStateOf(0) }
    var programs by remember { mutableStateOf<List<Pair<LiftProgramRow, Int>>>(emptyList()) }
    var running by remember { mutableStateOf<LiftSessionRow?>(null) }
    var sessions by remember { mutableStateOf<List<LiftSessionRow>>(emptyList()) }
    var equipment by remember { mutableStateOf(StrengthPrefs.equipment(context)) }
    var pasteOpen by remember { mutableStateOf(false) }
    var pasteText by remember { mutableStateOf("") }

    LaunchedEffect(refresh) {
        withContext(Dispatchers.IO) {
            val store = LiftStore.of(context)
            programs = store.programs().map { it to store.items(it.id).size }
            running = store.runningSession()
            sessions = store.recentSessions(20)
        }
    }

    fun importText(text: String) {
        scope.launch {
            val out = withContext(Dispatchers.IO) { runCatching { WorkoutImport.import(context, text) }.getOrNull() }
            val msg = when {
                out == null || out.names.isEmpty() -> uiString(R.string.strength_import_failed) +
                    (out?.warnings?.firstOrNull()?.let { " $it" } ?: "")
                else -> uiString(R.string.strength_imported, out.names.joinToString(", ")) +
                    (if (out.warnings.isNotEmpty()) " " + out.warnings.joinToString(" ") else "")
            }
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            refresh++
        }
    }
    val fileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openInputStream(uri)?.use { String(it.readBytes(), Charsets.UTF_8) } }.getOrNull()
            }
            if (text != null) importText(text)
        }
    }

    running?.let { r ->
        NoopCard(padding = Metrics.cardPadding, tint = Palette.effortColor, modifier = Modifier.clickable { onResume(r.id) }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Overline(uiString(R.string.strength_running))
                    Text(r.programName ?: uiString(R.string.strength_free_session), style = NoopType.headline, color = Palette.textPrimary)
                }
                Icon(Icons.Filled.PlayArrow, contentDescription = null, tint = Palette.effortColor)
            }
        }
    }

    NoopCard(padding = Metrics.cardPadding) {
        Column(verticalArrangement = Arrangement.spacedBy(Metrics.space8)) {
            Overline(uiString(R.string.strength_new_workout))
            Text(uiString(R.string.strength_new_workout_hint), style = NoopType.caption, color = Palette.textSecondary)
            NoopButton(uiString(R.string.strength_paste), leadingIcon = Icons.Filled.ContentPaste, fullWidth = true) {
                pasteText = clipboard.getText()?.text.orEmpty()
                pasteOpen = true
            }
            NoopButton(uiString(R.string.strength_open_file), leadingIcon = Icons.Filled.FileUpload, kind = NoopButtonKind.Secondary, fullWidth = true) {
                fileLauncher.launch(arrayOf("*/*"))
            }
        }
    }

    NoopCard(padding = Metrics.cardPadding) {
        Column(verticalArrangement = Arrangement.spacedBy(Metrics.space8)) {
            Overline(uiString(R.string.strength_my_equipment))
            Text(uiString(R.string.strength_equipment_hint), style = NoopType.caption, color = Palette.textSecondary)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Metrics.space6), verticalArrangement = Arrangement.spacedBy(Metrics.space6)) {
                Equipment.values().filter { it != Equipment.BODYWEIGHT }.forEach { e ->
                    val on = e in equipment
                    Chip(e.label, on) {
                        equipment = if (on) equipment - e else equipment + e
                        StrengthPrefs.setEquipment(context, equipment)
                    }
                }
            }
        }
    }

    SectionHeader(uiString(R.string.strength_workouts))
    if (programs.isEmpty()) {
        Text(uiString(R.string.strength_no_workouts), style = NoopType.caption, color = Palette.textSecondary)
    }
    programs.forEach { (p, n) ->
        NoopCard(padding = Metrics.cardPadding, modifier = Modifier.clickable { onProgram(p.id) }) {
            Column {
                Text(p.name, style = NoopType.headline, color = Palette.textPrimary)
                Text(uiString(R.string.strength_exercise_count, n) + " · " + dateText(p.updatedAt), style = NoopType.caption, color = Palette.textSecondary)
            }
        }
    }

    NoopButton(uiString(R.string.strength_library), leadingIcon = Icons.AutoMirrored.Filled.MenuBook, kind = NoopButtonKind.Secondary, fullWidth = true) { onLibrary() }

    if (sessions.isNotEmpty()) {
        SectionHeader(uiString(R.string.strength_recent))
        sessions.forEach { s ->
            NoopCard(padding = Metrics.cardPadding, modifier = Modifier.clickable { onHistory(s) }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(s.programName ?: uiString(R.string.strength_free_session), style = NoopType.body, color = Palette.textPrimary)
                        Text(dateText(s.startTs) + " · " + durationText(s), style = NoopType.caption, color = Palette.textSecondary)
                    }
                    s.sessionRpe?.let { Text("RPE ${it.toInt()}", style = NoopType.captionNumber, color = Palette.textTertiary) }
                }
            }
        }
    }

    if (pasteOpen) {
        AlertDialog(
            onDismissRequest = { pasteOpen = false },
            title = { Text(uiString(R.string.strength_paste)) },
            text = {
                OutlinedTextField(
                    value = pasteText, onValueChange = { pasteText = it },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp, max = 320.dp),
                    placeholder = { Text(uiString(R.string.strength_paste_placeholder)) },
                )
            },
            confirmButton = { TextButton(onClick = { pasteOpen = false; importText(pasteText) }) { Text(uiString(R.string.strength_import)) } },
            dismissButton = { TextButton(onClick = { pasteOpen = false }) { Text(uiString(R.string.strength_cancel)) } },
        )
    }
}

// ── Program ──────────────────────────────────────────────────────────────────────────────────

@Composable
private fun ProgramPage(vm: AppViewModel, id: String, onExercise: (String) -> Unit, onStarted: (String) -> Unit, onDeleted: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var program by remember { mutableStateOf<LiftProgramRow?>(null) }
    var items by remember { mutableStateOf<List<LiftProgramItemRow>>(emptyList()) }
    var confirmDelete by remember { mutableStateOf(false) }
    LaunchedEffect(id) {
        withContext(Dispatchers.IO) {
            val store = LiftStore.of(context)
            program = store.program(id); items = store.items(id)
        }
    }
    val p = program ?: return
    Text(p.name, style = NoopType.title2, color = Palette.textPrimary)
    p.note?.let { Text(it, style = NoopType.caption, color = Palette.textSecondary) }
    NoopButton(uiString(R.string.strength_start), leadingIcon = Icons.Filled.PlayArrow, fullWidth = true) {
        scope.launch { startSession(vm, context, p)?.let(onStarted) }
    }
    items.forEach { it ->
        NoopCard(padding = Metrics.cardPadding, modifier = Modifier.clickable { onExercise(it.exercise) }) {
            Column(verticalArrangement = Arrangement.spacedBy(Metrics.space2)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(it.exercise, style = NoopType.headline, color = Palette.textPrimary, modifier = Modifier.weight(1f))
                    Icon(Icons.AutoMirrored.Filled.MenuBook, contentDescription = uiString(R.string.strength_instructions), tint = Palette.textTertiary, modifier = Modifier.size(18.dp))
                }
                Text(targetText(it), style = NoopType.captionNumber, color = Palette.textSecondary)
                it.note?.let { n -> Text(n, style = NoopType.caption, color = Palette.textTertiary) }
            }
        }
    }
    NoopButton(uiString(R.string.strength_delete_workout), kind = NoopButtonKind.Tertiary, fullWidth = true) { confirmDelete = true }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(uiString(R.string.strength_delete_workout)) },
            text = { Text(uiString(R.string.strength_delete_workout_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    scope.launch { withContext(Dispatchers.IO) { LiftStore.of(context).archiveProgram(id) }; onDeleted() }
                }) { Text(uiString(R.string.strength_delete)) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(uiString(R.string.strength_cancel)) } },
        )
    }
}

/** Start a session; when the strap is connected it also runs as a live NOOP "Strength" workout. */
private suspend fun startSession(vm: AppViewModel, context: android.content.Context, program: LiftProgramRow?): String? {
    var startSec = System.currentTimeMillis() / 1000
    if (vm.ble.state.value.connected && vm.activeWorkout.value == null) {
        WorkoutSport.all.firstOrNull { it.name == LiftStore.SPORT }?.let { vm.startWorkout(it, gpsEnabled = false) }
        vm.activeWorkout.value?.let { startSec = it.startMs / 1000 }
    }
    return withContext(Dispatchers.IO) { runCatching { LiftStore.of(context).startSession(startSec, program).id }.getOrNull() }
}

// ── Session ──────────────────────────────────────────────────────────────────────────────────

private class SetDraft(val setIndex: Int, weight: String, reps: String, doneId: String?) {
    var weight by mutableStateOf(weight)
    var reps by mutableStateOf(reps)
    var doneId by mutableStateOf(doneId)
}

private class ExerciseDraft(
    val name: String,
    val item: LiftProgramItemRow?,
    val primary: LiftMuscle?,
    val secondary: List<LiftMuscle>,
    val last: List<LiftSetEntity>,
    val sets: SnapshotStateList<SetDraft>,
)

@Composable
private fun SessionPage(vm: AppViewModel, sessionId: String, onExercise: (String) -> Unit, onDone: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val view = LocalView.current
    DisposableEffect(Unit) { view.keepScreenOn = true; onDispose { view.keepScreenOn = false } }

    var session by remember { mutableStateOf<LiftSessionRow?>(null) }
    val drafts = remember { mutableStateListOf<ExerciseDraft>() }
    var loggedCount by remember { mutableStateOf(0) }
    var lastSetEnd by remember { mutableStateOf<Long?>(null) }
    var restEndMs by remember { mutableLongStateOf(0L) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var finishOpen by remember { mutableStateOf(false) }
    var discardOpen by remember { mutableStateOf(false) }
    var addOpen by remember { mutableStateOf(false) }
    val live by vm.ble.state.collectAsState()
    val active by vm.activeWorkout.collectAsState()

    LaunchedEffect(sessionId) {
        withContext(Dispatchers.IO) {
            val store = LiftStore.of(context)
            val s = store.runningSession()?.takeIf { it.id == sessionId } ?: return@withContext
            val items = s.programId?.let { store.items(it) }.orEmpty()
            val logged = store.sets(sessionId)
            val names = (items.map { it.exercise } + logged.map { it.exercise }).distinct()
            val built = names.map { name ->
                val item = items.firstOrNull { it.exercise == name }
                val lib = ExerciseLibrary.find(name)
                val stored = store.exerciseMuscles(name)
                val last = store.lastPerformance(name, s.startTs)
                val done = logged.filter { it.exercise == name }.sortedBy { it.setIndex }
                val planned = maxOf(item?.targetSets ?: 3, done.size)
                val list = mutableStateListOf<SetDraft>()
                for (i in 1..planned) {
                    val d = done.firstOrNull { it.setIndex == i }
                    val prev = last.firstOrNull { it.setIndex == i } ?: last.lastOrNull()
                    val w = d?.weightKg ?: item?.targetWeightKg ?: prev?.weightKg
                    val r = d?.reps ?: prev?.reps ?: item?.targetRepsHigh ?: item?.targetRepsLow
                    list += SetDraft(i, w?.let(::kg) ?: "", r?.toString() ?: "", d?.id)
                }
                ExerciseDraft(name, item, stored?.first ?: lib?.primary, stored?.second ?: lib?.secondary.orEmpty(), last, list)
            }
            session = s
            drafts.clear(); drafts.addAll(built)
            loggedCount = logged.size
            lastSetEnd = logged.mapNotNull { it.endTs }.maxOrNull()
        }
    }
    LaunchedEffect(Unit) {
        var buzzed = false
        while (true) {
            delay(1000)
            now = System.currentTimeMillis()
            if (restEndMs > 0 && now >= restEndMs && !buzzed) {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress); buzzed = true
            }
            if (restEndMs > now) buzzed = false
        }
    }
    val s = session
    if (s == null) {
        Text(uiString(R.string.strength_session_missing), style = NoopType.caption, color = Palette.textSecondary)
        return
    }

    fun toggle(ex: ExerciseDraft, d: SetDraft) {
        scope.launch {
            val store = LiftStore.of(context)
            val doneId = d.doneId
            if (doneId != null) {
                withContext(Dispatchers.IO) { store.deleteSet(doneId) }
                d.doneId = null; loggedCount--
                return@launch
            }
            val endSec = System.currentTimeMillis() / 1000
            val row = LiftSetEntity(
                id = LiftStore.newId(), deviceId = LiftStore.DEVICE, sessionId = s.id, ord = loggedCount,
                exercise = ex.name, primaryMuscle = ex.primary?.name, secondaryMuscles = LiftMuscle.encodeList(ex.secondary, ex.primary),
                setIndex = d.setIndex, weightKg = d.weight.replace(',', '.').toDoubleOrNull(), reps = d.reps.trim().toIntOrNull(),
                startTs = lastSetEnd, endTs = endSec, restSec = ex.item?.restSec,
            )
            withContext(Dispatchers.IO) { store.insertSet(row) }
            d.doneId = row.id; loggedCount++; lastSetEnd = endSec
            restEndMs = System.currentTimeMillis() + (ex.item?.restSec ?: 90) * 1000L
        }
    }

    // Header: elapsed time, live heart rate and effort, rest timer.
    NoopCard(padding = Metrics.cardPadding, tint = Palette.effortColor) {
        Column(verticalArrangement = Arrangement.spacedBy(Metrics.space6)) {
            Text(s.programName ?: uiString(R.string.strength_free_session), style = NoopType.headline, color = Palette.textPrimary)
            Row {
                Stat(uiString(R.string.strength_time), clock((now / 1000 - s.startTs).coerceAtLeast(0)), Modifier.weight(1f))
                Stat(uiString(R.string.strength_hr), live.heartRate?.let { "$it" } ?: "—", Modifier.weight(1f))
                Stat(uiString(R.string.strength_effort), active?.takeIf { it.sport.name == LiftStore.SPORT }?.let { String.format(Locale.GERMANY, "%.1f", it.liveStrain) } ?: "—", Modifier.weight(1f))
                Stat(uiString(R.string.strength_sets_done), "$loggedCount", Modifier.weight(1f))
            }
            val restLeft = ((restEndMs - now) / 1000).toInt()
            if (restEndMs > 0 && restLeft > -5) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (restLeft > 0) uiString(R.string.strength_rest, clock(restLeft.toLong())) else uiString(R.string.strength_rest_over),
                        style = NoopType.bodyNumber, color = if (restLeft > 0) Palette.textPrimary else Palette.statusPositive,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { restEndMs += 15_000 }) { Text("+15 s") }
                    TextButton(onClick = { restEndMs = 0 }) { Text(uiString(R.string.strength_skip)) }
                }
            }
            if (!live.connected) Text(uiString(R.string.strength_no_strap), style = NoopType.footnote, color = Palette.textTertiary)
        }
    }

    drafts.forEach { ex ->
        NoopCard(padding = Metrics.cardPadding) {
            Column(verticalArrangement = Arrangement.spacedBy(Metrics.space6)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(ex.name, style = NoopType.headline, color = Palette.textPrimary, modifier = Modifier.weight(1f))
                    IconButton(onClick = { onExercise(ex.name) }) {
                        Icon(Icons.AutoMirrored.Filled.MenuBook, contentDescription = uiString(R.string.strength_instructions), tint = Palette.accent)
                    }
                }
                ex.item?.let { Text(targetText(it), style = NoopType.captionNumber, color = Palette.textSecondary) }
                if (ex.last.isNotEmpty()) {
                    Text(uiString(R.string.strength_last_time, setsSummary(ex.last)), style = NoopType.caption, color = Palette.textTertiary)
                }
                ex.sets.forEach { d ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Metrics.space8)) {
                        Text("${d.setIndex}", style = NoopType.bodyNumber, color = Palette.textSecondary, modifier = Modifier.width(20.dp))
                        OutlinedTextField(
                            value = d.weight, onValueChange = { d.weight = it }, singleLine = true, enabled = d.doneId == null,
                            label = { Text("kg") }, modifier = Modifier.weight(1f),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        )
                        OutlinedTextField(
                            value = d.reps, onValueChange = { d.reps = it }, singleLine = true, enabled = d.doneId == null,
                            label = { Text(uiString(R.string.strength_reps)) }, modifier = Modifier.weight(1f),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        )
                        IconButton(onClick = { toggle(ex, d) }) {
                            Icon(
                                if (d.doneId != null) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked,
                                contentDescription = uiString(R.string.strength_set_done),
                                tint = if (d.doneId != null) Palette.statusPositive else Palette.textTertiary,
                                modifier = Modifier.size(30.dp),
                            )
                        }
                    }
                }
                TextButton(onClick = {
                    val prev = ex.sets.lastOrNull()
                    ex.sets += SetDraft(ex.sets.size + 1, prev?.weight ?: "", prev?.reps ?: "", null)
                }) { Text(uiString(R.string.strength_add_set)) }
            }
        }
    }
    NoopButton(uiString(R.string.strength_add_exercise), leadingIcon = Icons.Filled.Add, kind = NoopButtonKind.Secondary, fullWidth = true) { addOpen = true }
    NoopButton(uiString(R.string.strength_finish), fullWidth = true) { finishOpen = true }
    NoopButton(uiString(R.string.strength_discard), kind = NoopButtonKind.Tertiary, fullWidth = true) { discardOpen = true }

    if (addOpen) {
        ExercisePickerDialog(onDismiss = { addOpen = false }) { lib ->
            addOpen = false
            if (drafts.none { it.name == lib.name }) {
                drafts += ExerciseDraft(lib.name, null, lib.primary, lib.secondary, emptyList(),
                    mutableStateListOf(SetDraft(1, "", "", null), SetDraft(2, "", "", null), SetDraft(3, "", "", null)))
            }
        }
    }
    if (finishOpen) {
        var rpe by remember { mutableStateOf<Int?>(null) }
        AlertDialog(
            onDismissRequest = { finishOpen = false },
            title = { Text(uiString(R.string.strength_finish)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Metrics.space8)) {
                    Text(uiString(R.string.strength_rpe_question), style = NoopType.body, color = Palette.textPrimary)
                    Row(horizontalArrangement = Arrangement.spacedBy(Metrics.space4)) {
                        (5..10).forEach { v -> Chip("$v", rpe == v) { rpe = if (rpe == v) null else v } }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    finishOpen = false
                    scope.launch {
                        withContext(Dispatchers.IO) { LiftStore.of(context).finishSession(s.id, System.currentTimeMillis() / 1000, rpe?.toDouble()) }
                        if (vm.activeWorkout.value?.sport?.name == LiftStore.SPORT) vm.endWorkout()
                        Toast.makeText(context, uiString(R.string.strength_saved, loggedCount), Toast.LENGTH_LONG).show()
                        onDone()
                    }
                }) { Text(uiString(R.string.strength_save)) }
            },
            dismissButton = { TextButton(onClick = { finishOpen = false }) { Text(uiString(R.string.strength_cancel)) } },
        )
    }
    if (discardOpen) {
        AlertDialog(
            onDismissRequest = { discardOpen = false },
            title = { Text(uiString(R.string.strength_discard)) },
            text = { Text(uiString(R.string.strength_discard_body)) },
            confirmButton = {
                TextButton(onClick = {
                    discardOpen = false
                    scope.launch {
                        withContext(Dispatchers.IO) { LiftStore.of(context).deleteSession(s.id) }
                        if (vm.activeWorkout.value?.sport?.name == LiftStore.SPORT) vm.discardWorkout()
                        onDone()
                    }
                }) { Text(uiString(R.string.strength_delete)) }
            },
            dismissButton = { TextButton(onClick = { discardOpen = false }) { Text(uiString(R.string.strength_cancel)) } },
        )
    }
}

@Composable
private fun ExercisePickerDialog(onDismiss: () -> Unit, onPick: (com.noop.strength.LibraryExercise) -> Unit) {
    var query by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(uiString(R.string.strength_add_exercise)) },
        text = {
            Column {
                OutlinedTextField(value = query, onValueChange = { query = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text(uiString(R.string.strength_search)) })
                Column(modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                    ExerciseLibrary.all.filter { query.isBlank() || it.name.contains(query, true) || it.aliases.any { a -> a.contains(query, true) } }
                        .forEach { e ->
                            Text(e.name, style = NoopType.body, color = Palette.textPrimary,
                                modifier = Modifier.fillMaxWidth().clickable { onPick(e) }.padding(vertical = 10.dp))
                        }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(uiString(R.string.strength_cancel)) } },
    )
}

// ── Exercise how-to ──────────────────────────────────────────────────────────────────────────

@Composable
private fun ExercisePage(name: String) {
    val context = LocalContext.current
    val lib = remember(name) { ExerciseLibrary.find(name) }
    val custom = remember(name) { StrengthPrefs.customInstructions(context, name) }
    var history by remember { mutableStateOf<List<LiftSetEntity>>(emptyList()) }
    LaunchedEffect(name) { history = withContext(Dispatchers.IO) { runCatching { LiftStore.of(context).history(name) }.getOrDefault(emptyList()) } }

    if (lib != null) {
        Text(lib.equipment.joinToString(" · ") { it.label }, style = NoopType.caption, color = Palette.textSecondary)
        Text(
            uiString(R.string.strength_muscles, muscleName(lib.primary), lib.secondary.joinToString(", ") { muscleName(it) }.ifEmpty { "—" }),
            style = NoopType.caption, color = Palette.textSecondary,
        )
    }
    val steps = lib?.steps ?: custom
    if (steps.isEmpty()) {
        Text(uiString(R.string.strength_no_instructions), style = NoopType.caption, color = Palette.textSecondary)
    } else {
        NoopCard(padding = Metrics.cardPadding) {
            Column(verticalArrangement = Arrangement.spacedBy(Metrics.space8)) {
                Overline(uiString(R.string.strength_how_to))
                steps.forEachIndexed { i, t -> Text("${i + 1}. $t", style = NoopType.body, color = Palette.textPrimary) }
            }
        }
    }
    if (lib != null) {
        NoopCard(padding = Metrics.cardPadding) {
            Column(verticalArrangement = Arrangement.spacedBy(Metrics.space6)) {
                Overline(uiString(R.string.strength_cues))
                lib.cues.forEach { Text("• $it", style = NoopType.body, color = Palette.textPrimary) }
                Overline(uiString(R.string.strength_mistakes), modifier = Modifier.padding(top = Metrics.space6))
                lib.mistakes.forEach { Text("• $it", style = NoopType.body, color = Palette.textSecondary) }
            }
        }
    }
    if (history.isNotEmpty()) {
        val best = history.mapNotNull { LiftMetrics.estimatedOneRepMaxKg(it.weightKg, it.reps)?.let { e -> e to it } }.maxByOrNull { it.first }
        val heaviest = history.mapNotNull { it.weightKg }.maxOrNull()
        NoopCard(padding = Metrics.cardPadding) {
            Column(verticalArrangement = Arrangement.spacedBy(Metrics.space4)) {
                Overline(uiString(R.string.strength_your_bests))
                best?.let { (e, set) ->
                    Text(uiString(R.string.strength_e1rm, kg(e), "${kg(set.weightKg ?: 0.0)} kg × ${set.reps}"), style = NoopType.body, color = Palette.textPrimary)
                }
                heaviest?.let { Text(uiString(R.string.strength_heaviest, kg(it)), style = NoopType.body, color = Palette.textPrimary) }
                Text(uiString(R.string.strength_sets_logged, history.size), style = NoopType.caption, color = Palette.textSecondary)
            }
        }
    }
}

// ── Library ──────────────────────────────────────────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LibraryPage(onExercise: (String) -> Unit) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var onlyMine by remember { mutableStateOf(false) }
    val mine = remember { StrengthPrefs.equipment(context) }
    OutlinedTextField(value = query, onValueChange = { query = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        label = { Text(uiString(R.string.strength_search)) })
    if (mine.isNotEmpty()) Chip(uiString(R.string.strength_only_my_equipment), onlyMine) { onlyMine = !onlyMine }
    val base = if (onlyMine) ExerciseLibrary.doableWith(mine) else ExerciseLibrary.all
    base.filter { query.isBlank() || it.name.contains(query, true) || it.aliases.any { a -> a.contains(query, true) } }
        .groupBy { it.primary.region }
        .forEach { (region, list) ->
            Overline(regionName(region), modifier = Modifier.padding(top = Metrics.space6))
            list.forEach { e ->
                NoopCard(padding = Metrics.space12, modifier = Modifier.clickable { onExercise(e.name) }) {
                    Column {
                        Text(e.name, style = NoopType.body, color = Palette.textPrimary)
                        Text(e.equipment.joinToString(" · ") { it.label } + " · " + muscleName(e.primary), style = NoopType.caption, color = Palette.textSecondary)
                    }
                }
            }
        }
}

// ── History ──────────────────────────────────────────────────────────────────────────────────

@Composable
private fun HistoryPage(session: LiftSessionRow, onExercise: (String) -> Unit, onDeleted: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var sets by remember { mutableStateOf<List<LiftSetEntity>>(emptyList()) }
    var confirm by remember { mutableStateOf(false) }
    LaunchedEffect(session.id) { sets = withContext(Dispatchers.IO) { LiftStore.of(context).sets(session.id) } }
    Text(session.programName ?: uiString(R.string.strength_free_session), style = NoopType.title2, color = Palette.textPrimary)
    Text(dateText(session.startTs) + " · " + durationText(session), style = NoopType.caption, color = Palette.textSecondary)
    LiftMetrics.volumeLoadKg(sets.map { LiftMetrics.Row(it.ord, it.exercise, it.isWarmup, it.weightKg, it.reps, it.rpe, LiftMuscle.fromRaw(it.primaryMuscle), LiftMuscle.decodeList(it.secondaryMuscles)) })?.let {
        Text(uiString(R.string.strength_volume, kg(it)), style = NoopType.bodyNumber, color = Palette.textPrimary)
    }
    sets.groupBy { it.exercise }.forEach { (name, list) ->
        NoopCard(padding = Metrics.cardPadding, modifier = Modifier.clickable { onExercise(name) }) {
            Column {
                Text(name, style = NoopType.headline, color = Palette.textPrimary)
                Text(setsSummary(list), style = NoopType.captionNumber, color = Palette.textSecondary)
            }
        }
    }
    NoopButton(uiString(R.string.strength_delete_session), kind = NoopButtonKind.Tertiary, fullWidth = true) { confirm = true }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(uiString(R.string.strength_delete_session)) },
            text = { Text(uiString(R.string.strength_delete_session_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    scope.launch { withContext(Dispatchers.IO) { LiftStore.of(context).deleteSession(session.id) }; onDeleted() }
                }) { Text(uiString(R.string.strength_delete)) }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(uiString(R.string.strength_cancel)) } },
        )
    }
}

// ── Small pieces ─────────────────────────────────────────────────────────────────────────────

@Composable
private fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(Metrics.cornerPill)
    Text(
        label,
        style = NoopType.caption,
        color = if (selected) Palette.surfaceBase else Palette.textPrimary,
        modifier = Modifier.clip(shape)
            .background(if (selected) Palette.accent else Palette.surfaceRaised)
            .border(1.dp, Palette.hairline, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = Metrics.space12, vertical = Metrics.space6),
    )
}

@Composable
private fun Stat(label: String, value: String, modifier: Modifier) {
    Column(modifier = modifier) {
        Overline(label, color = Palette.textTertiary)
        Text(value, style = NoopType.bodyNumber, color = Palette.textPrimary)
    }
}

private fun kg(v: Double): String =
    if (v == Math.floor(v)) v.toLong().toString() else String.format(Locale.GERMANY, "%.1f", v)

private fun clock(sec: Long): String = if (sec >= 3600) String.format(Locale.US, "%d:%02d:%02d", sec / 3600, sec % 3600 / 60, sec % 60)
else String.format(Locale.US, "%d:%02d", sec / 60, sec % 60)

private fun dateText(sec: Long): String = SimpleDateFormat("dd.MM.yyyy", Locale.GERMANY).format(Date(sec * 1000))

private fun durationText(s: LiftSessionRow): String =
    s.endTs?.let { "${((it - s.startTs) / 60).coerceAtLeast(0)} min" } ?: uiString(R.string.strength_running)

private fun targetText(it: LiftProgramItemRow): String {
    val reps = when {
        it.targetRepsLow != null && it.targetRepsHigh != null && it.targetRepsLow != it.targetRepsHigh -> "${it.targetRepsLow}–${it.targetRepsHigh}"
        else -> (it.targetRepsHigh ?: it.targetRepsLow)?.toString()
    }
    return listOfNotNull(
        listOfNotNull(it.targetSets?.toString(), reps).joinToString(" × ").ifEmpty { null },
        it.targetWeightKg?.let { w -> "${kg(w)} kg" },
        it.targetRpe?.let { r -> "RPE ${kg(r)}" },
        it.restSec?.let { r -> uiString(R.string.strength_rest_target, r) },
    ).joinToString(" · ")
}

private fun setsSummary(sets: List<LiftSetEntity>): String =
    sets.sortedBy { it.setIndex }.joinToString(", ") { s ->
        listOfNotNull(s.weightKg?.let { "${kg(it)} kg" }, s.reps?.let { "× $it" }).joinToString(" ").ifEmpty { "✓" }
    }

private fun regionName(r: LiftMuscle.Region): String = when (r) {
    LiftMuscle.Region.push -> uiString(R.string.strength_region_push)
    LiftMuscle.Region.pull -> uiString(R.string.strength_region_pull)
    LiftMuscle.Region.legs -> uiString(R.string.strength_region_legs)
    LiftMuscle.Region.trunk -> uiString(R.string.strength_region_trunk)
}

/** German muscle names (the fork's library is German). */
internal fun muscleName(m: LiftMuscle): String = when (m) {
    LiftMuscle.chest -> "Brust"
    LiftMuscle.frontDelts -> "vordere Schulter"
    LiftMuscle.sideDelts -> "seitliche Schulter"
    LiftMuscle.rearDelts -> "hintere Schulter"
    LiftMuscle.triceps -> "Trizeps"
    LiftMuscle.lats -> "Latissimus"
    LiftMuscle.upperBack -> "oberer Rücken"
    LiftMuscle.traps -> "Trapez"
    LiftMuscle.biceps -> "Bizeps"
    LiftMuscle.forearms -> "Unterarme"
    LiftMuscle.quads -> "Oberschenkel vorn"
    LiftMuscle.hamstrings -> "Oberschenkel hinten"
    LiftMuscle.glutes -> "Po"
    LiftMuscle.adductors -> "Adduktoren"
    LiftMuscle.abductors -> "Abduktoren"
    LiftMuscle.calves -> "Waden"
    LiftMuscle.abs -> "Bauch"
    LiftMuscle.obliques -> "seitlicher Bauch"
    LiftMuscle.lowerBack -> "unterer Rücken"
    LiftMuscle.neck -> "Nacken"
}
