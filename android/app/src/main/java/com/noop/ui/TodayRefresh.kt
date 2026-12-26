package com.noop.ui

import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.noop.R
import com.noop.ble.LiveState
import com.noop.update.ForkUpdate
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Refresh on Today (noopCPAP fork, Android-only): pulling the screen down or tapping the refresh disc
 * re-reads Health Connect, exchanges files with the [com.noop.data.SyncFolder], looks for a newer build and
 * checks Bluetooth. [AppViewModel.refreshToday] runs it; this file holds its results and the card that
 * reports them.
 *
 * It never scans for or connects to a strap: a strap may be left unconnected on purpose, and the Bluetooth
 * disc beside the refresh disc is the control for that.
 */
data class TodayRefreshState(
    val running: Boolean = true,
    /** Null while the step is still running. */
    val health: HealthRefresh? = null,
    val folder: FolderRefresh? = null,
    val update: ForkUpdate.Check? = null,
    val bluetooth: BluetoothCheck? = null,
    val finishedAtMs: Long? = null,
) {
    /** Something the user can act on, so the card stays until it is closed. */
    val needsAttention: Boolean
        get() = health?.status?.isProblem == true || folder?.isProblem == true ||
            (update != null && update != ForkUpdate.Check.UpToDate) || bluetooth?.isProblem == true
}

enum class HealthStatus(val isProblem: Boolean) {
    DONE(false),
    UNAVAILABLE(true),
    NO_ACCESS(true),
    FAILED(true),
    /** Not finished within the time the refresh waits; the read goes on in the background. */
    STILL_READING(false),
}

/** [latestGlucoseSec] is the newest stored reading after the sync, whether or not this sync brought it. */
data class HealthRefresh(val status: HealthStatus, val latestGlucoseSec: Long? = null)

/** One pass over the sync folder. NOOP sees only the files, not whether the sync app is moving them. */
data class FolderRefresh(
    val chosen: Boolean,
    val exported: Boolean = false,
    /** When the meal log in the folder was last changed; null when there is none. */
    val mealLogMs: Long? = null,
    val mealLogReadable: Boolean = true,
) {
    val isProblem: Boolean get() = !chosen || !exported || !mealLogReadable
}

enum class BluetoothCheck(val isProblem: Boolean) {
    UNSUPPORTED(true),
    OFF(true),
    NO_PERMISSION(true),
    /** Ready, nothing connected. A normal state, not a fault. */
    ON_NO_STRAP(false),
    /** Connected, but the strap cannot hand over history yet. */
    CONNECTED(false),
    SYNC_RUNNING(false),
    /** Connected and ready: the refresh asks for a sync. */
    SYNC_READY(false),
}

/**
 * One outcome for the Health Connect reads: [vitals] covers glucose and blood pressure, [general] the
 * auto-sync import, null when it is off or was not due. Missing access to one of them is no fault as long
 * as the other could be read.
 */
internal fun mergeHealthStatus(vitals: HealthStatus, general: HealthStatus?): HealthStatus {
    val both = listOfNotNull(vitals, general)
    return listOf(HealthStatus.UNAVAILABLE, HealthStatus.FAILED, HealthStatus.DONE).firstOrNull { it in both }
        ?: HealthStatus.NO_ACCESS
}

internal fun bluetoothCheck(
    supported: Boolean,
    enabled: Boolean,
    permitted: Boolean,
    connected: Boolean,
    bonded: Boolean,
    backfilling: Boolean,
    historyReady: Boolean,
): BluetoothCheck = when {
    !supported -> BluetoothCheck.UNSUPPORTED
    !enabled -> BluetoothCheck.OFF
    !permitted -> BluetoothCheck.NO_PERMISSION
    !connected -> BluetoothCheck.ON_NO_STRAP
    backfilling -> BluetoothCheck.SYNC_RUNNING
    todayPullToSyncEnabled(connected, bonded, backfilling, historyReady) -> BluetoothCheck.SYNC_READY
    else -> BluetoothCheck.CONNECTED
}

internal fun bluetoothCheck(context: Context, live: LiveState): BluetoothCheck {
    val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    return bluetoothCheck(
        supported = adapter != null && context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE),
        enabled = adapter?.isEnabled == true,
        permitted = blePermissions().all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        },
        connected = live.connected,
        bonded = live.bonded,
        backfilling = live.backfilling,
        historyReady = live.historyReady,
    )
}

/** Clock time, led by the date when it is not [today]. */
internal fun refreshTimeLabel(epochMs: Long, today: LocalDate, zone: ZoneId, is24h: Boolean): String {
    val at = Instant.ofEpochMilli(epochMs).atZone(zone)
    val time = at.format(DateTimeFormatter.ofPattern(if (is24h) "HH:mm" else "h:mm a"))
    return if (at.toLocalDate() == today) time else at.format(DateTimeFormatter.ofPattern("d MMM")) + ", " + time
}

/** noopCPAP fork: the tappable twin of pulling Today down. Greyed out while a refresh runs. */
@Composable
internal fun RefreshDisc(running: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .size(HeaderClusterControl)
            .liquidPress(interaction)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = if (running) 0.08f else 0.16f))
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = !running,
                onClick = onClick,
            )
            .semantics { contentDescription = uiString(R.string.fork_refresh_action) },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Filled.Refresh,
            contentDescription = null,
            tint = Color.White.copy(alpha = if (running) 0.45f else 1f),
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
internal fun TodayRefreshCard(state: TodayRefreshState, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val is24h = ClockPrefs.uses24Hour(context)
    fun time(ms: Long) = refreshTimeLabel(ms, LocalDate.now(), ZoneId.systemDefault(), is24h)
    var offered by remember { mutableStateOf<ForkUpdate.Release?>(null) }

    NoopCard {
        Column(verticalArrangement = Arrangement.spacedBy(Metrics.space8)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    state.finishedAtMs?.let { uiString(R.string.fork_refresh_done, time(it)) }
                        ?: uiString(R.string.fork_refresh_running),
                    style = NoopType.headline,
                    color = Palette.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                if (!state.running) {
                    IconButton(onClick = onDismiss, modifier = Modifier.size(Metrics.iconButton)) {
                        Icon(
                            Icons.Filled.Close,
                            contentDescription = uiString(R.string.l10n_today_screen_close_bbfa773e),
                            tint = Palette.textTertiary,
                            modifier = Modifier.size(Metrics.iconSmall),
                        )
                    }
                }
            }
            RefreshRow(
                uiString(R.string.fork_refresh_health),
                state.health?.let { healthText(it, ::time) },
                problem = state.health?.status?.isProblem == true,
            )
            RefreshRow(
                uiString(R.string.fork_refresh_folder),
                state.folder?.let { folderText(it, ::time) },
                problem = state.folder?.isProblem == true,
            )
            val available = (state.update as? ForkUpdate.Check.Available)?.release
            RefreshRow(
                uiString(R.string.fork_refresh_update),
                state.update?.let { updateText(it) },
                problem = state.update == ForkUpdate.Check.Failed,
                info = available != null,
                action = available?.let { release ->
                    {
                        TextButton(onClick = { offered = release }) {
                            Text(uiString(R.string.fork_refresh_update_show))
                        }
                    }
                },
            )
            RefreshRow(
                uiString(R.string.fork_refresh_bluetooth),
                state.bluetooth?.let { bluetoothText(it) },
                problem = state.bluetooth?.isProblem == true,
            )
        }
    }
    offered?.let { ForkUpdateDialog(it, onDismiss = { offered = null }) }
}

/** One step: its icon is a spinner until [detail] is known. */
@Composable
private fun RefreshRow(
    title: String,
    detail: String?,
    problem: Boolean,
    info: Boolean = false,
    action: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Metrics.space8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(modifier = Modifier.size(Metrics.iconSmall), contentAlignment = Alignment.Center) {
            if (detail == null) {
                CircularProgressIndicator(
                    color = Palette.accent,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(Metrics.iconSmall),
                )
            } else {
                Icon(
                    when {
                        problem -> Icons.Filled.Warning
                        info -> Icons.Filled.Info
                        else -> Icons.Filled.Check
                    },
                    contentDescription = null,
                    tint = when {
                        problem -> Palette.statusWarning
                        info -> Palette.accent
                        else -> Palette.statusPositive
                    },
                )
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = NoopType.subhead, color = Palette.textPrimary)
            detail?.let { Text(it, style = NoopType.footnote, color = Palette.textSecondary) }
        }
        action?.invoke()
    }
}

private fun healthText(r: HealthRefresh, time: (Long) -> String): String {
    val outcome = when (r.status) {
        HealthStatus.DONE -> null
        HealthStatus.UNAVAILABLE -> uiString(R.string.fork_refresh_health_unavailable)
        HealthStatus.NO_ACCESS -> uiString(R.string.fork_refresh_health_no_access)
        HealthStatus.FAILED -> uiString(R.string.fork_refresh_health_failed)
        HealthStatus.STILL_READING -> uiString(R.string.fork_refresh_health_still_reading)
    }
    val glucose = r.latestGlucoseSec?.let { uiString(R.string.fork_refresh_health_glucose, time(it * 1000)) }
    return listOfNotNull(outcome, glucose).joinToString(" ")
        .ifEmpty { uiString(R.string.fork_refresh_health_done) }
}

private fun folderText(r: FolderRefresh, time: (Long) -> String): String {
    if (!r.chosen) return uiString(R.string.fork_refresh_folder_none)
    val export = uiString(
        if (r.exported) R.string.fork_refresh_folder_exported else R.string.fork_refresh_folder_export_failed,
    )
    val meals = when {
        !r.mealLogReadable -> uiString(R.string.fork_refresh_folder_meals_unreadable)
        r.mealLogMs != null -> uiString(R.string.fork_refresh_folder_meals, time(r.mealLogMs))
        else -> uiString(R.string.fork_refresh_folder_no_meals)
    }
    return "$export $meals"
}

private fun updateText(c: ForkUpdate.Check): String = when (c) {
    ForkUpdate.Check.UpToDate -> uiString(R.string.fork_refresh_update_current, ForkUpdate.currentLabel)
    ForkUpdate.Check.Failed -> uiString(R.string.fork_refresh_update_failed)
    is ForkUpdate.Check.Available -> uiString(R.string.fork_update_title, c.release.build)
}

private fun bluetoothText(c: BluetoothCheck): String = uiString(
    when (c) {
        BluetoothCheck.UNSUPPORTED -> R.string.fork_refresh_bluetooth_unsupported
        BluetoothCheck.OFF -> R.string.fork_refresh_bluetooth_off
        BluetoothCheck.NO_PERMISSION -> R.string.fork_refresh_bluetooth_no_permission
        BluetoothCheck.ON_NO_STRAP -> R.string.fork_refresh_bluetooth_no_strap
        BluetoothCheck.CONNECTED -> R.string.fork_refresh_bluetooth_connected
        BluetoothCheck.SYNC_RUNNING -> R.string.fork_refresh_bluetooth_sync_running
        BluetoothCheck.SYNC_READY -> R.string.fork_refresh_bluetooth_sync_started
    },
)
