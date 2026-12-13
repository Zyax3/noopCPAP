package com.noop.strength

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import com.noop.R
import com.noop.ui.MainActivity
import kotlin.concurrent.thread

/**
 * Receives a workout from Android's share sheet or "open with" (noopCPAP fork): a workout file or the
 * text of Claude's answer, shared from the Claude app. Imports it into the Strength Trainer, says so in a
 * toast and opens NOOP. No UI of its own.
 */
class WorkoutShareActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val intent = intent
        val app = applicationContext
        thread(name = "noop-workout-import") {
            val text = runCatching { readText(intent) }.getOrNull()
            val outcome = text?.let { runCatching { WorkoutImport.import(app, it) }.getOrNull() }
            runOnUiThread {
                val msg = if (outcome == null || outcome.names.isEmpty()) {
                    getString(R.string.strength_import_failed) + (outcome?.warnings?.firstOrNull()?.let { " $it" } ?: "")
                } else {
                    getString(R.string.strength_imported, outcome.names.joinToString(", "))
                }
                Toast.makeText(app, msg, Toast.LENGTH_LONG).show()
                startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
                finish()
            }
        }
    }

    private fun readText(intent: Intent): String? {
        intent.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotBlank() }?.let { return it }
        @Suppress("DEPRECATION")
        val uri: Uri? = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM) ?: intent.data
        return uri?.let { u -> contentResolver.openInputStream(u)?.use { s -> String(s.readBytes(), Charsets.UTF_8) } }
    }
}
