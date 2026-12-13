package com.noop.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.noop.R
import com.noop.update.ForkUpdate
import kotlinx.coroutines.launch
import java.io.File

/**
 * noopCPAP fork: "a new build is available" — what changed, then download and install in place, or later.
 * Android asks once for permission to install apps from NOOP; the dialog sends the user there if needed.
 */
@Composable
internal fun ForkUpdateDialog(release: ForkUpdate.Release, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var progress by remember { mutableFloatStateOf(0f) }
    var downloading by remember { mutableStateOf(false) }
    var apk by remember { mutableStateOf<File?>(null) }
    var failed by remember { mutableStateOf(false) }

    fun installOrAsk(file: File) {
        if (ForkUpdate.canInstall(context)) ForkUpdate.install(context, file)
        else context.startActivity(ForkUpdate.installPermissionIntent(context))
    }

    AlertDialog(
        onDismissRequest = { if (!downloading) onDismiss() },
        title = { Text(uiString(R.string.fork_update_title, release.build)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Metrics.space8)) {
                Text(uiString(R.string.fork_update_body, ForkUpdate.currentLabel, release.title), style = NoopType.body, color = Palette.textPrimary)
                if (release.notes.isNotBlank()) {
                    Column(modifier = Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState())) {
                        Text(release.notes, style = NoopType.caption, color = Palette.textSecondary)
                    }
                }
                when {
                    downloading -> {
                        Text(uiString(R.string.fork_update_downloading), style = NoopType.caption, color = Palette.textSecondary)
                        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                    }
                    apk != null && !ForkUpdate.canInstall(context) ->
                        Text(uiString(R.string.fork_update_permission), style = NoopType.caption, color = Palette.statusWarning)
                    failed -> Text(uiString(R.string.fork_update_failed), style = NoopType.caption, color = Palette.statusWarning)
                }
            }
        },
        confirmButton = {
            val file = apk
            TextButton(enabled = !downloading, onClick = {
                when {
                    file != null -> installOrAsk(file)
                    release.apkUrl == null || failed ->
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.pageUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    else -> {
                        downloading = true; failed = false
                        scope.launch {
                            val f = ForkUpdate.download(context, release) { progress = it }
                            downloading = false
                            if (f == null) failed = true else { apk = f; installOrAsk(f) }
                        }
                    }
                }
            }) {
                Text(uiString(when {
                    file != null -> R.string.fork_update_install
                    release.apkUrl == null || failed -> R.string.fork_update_open_page
                    else -> R.string.fork_update_update
                }))
            }
        },
        dismissButton = {
            if (!downloading) {
                TextButton(onClick = { ForkUpdate.skip(context, release.build); onDismiss() }) {
                    Text(uiString(R.string.fork_update_later))
                }
            }
        },
    )
}
