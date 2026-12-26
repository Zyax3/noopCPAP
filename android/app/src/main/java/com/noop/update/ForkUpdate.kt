package com.noop.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.noop.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Self-update for the noopCPAP fork (Android-only). Every green CI build of the fork publishes a GitHub
 * release tagged `cpap-build-<N>` (N = the workflow's run number) with the signed APK attached; this
 * build knows its own N as [BuildConfig.CPAP_BUILD]. The app asks the fork's public releases API for the
 * latest release (at most every [CHECK_INTERVAL_MS], and on demand), offers newer builds in a dialog, and
 * on request downloads the APK and hands it to Android's package installer. Nothing about the user is
 * sent; the request is the same anonymous read a browser makes.
 */
object ForkUpdate {

    const val REPO = "Zyax3/noopCPAP"
    private const val LATEST = "https://api.github.com/repos/$REPO/releases/latest"
    const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000

    private const val PREFS = "noop_fork_update"
    private const val KEY_LAST_CHECK = "last_check"
    private const val KEY_SKIPPED = "skipped_build"

    data class Release(val build: Int, val title: String, val notes: String, val apkUrl: String?, val pageUrl: String)

    /** What an explicit check found. Unlike [checkIfDue] it tells "nothing newer" from "could not ask". */
    sealed interface Check {
        data object UpToDate : Check
        data object Failed : Check
        data class Available(val release: Release) : Check
    }

    /** This installation's build number (0 for a local build outside CI). */
    val currentBuild: Int get() = BuildConfig.CPAP_BUILD

    /** Human label for this installation, e.g. "Build 57 (12.1.0)". */
    val currentLabel: String get() =
        if (currentBuild > 0) "Build $currentBuild (${BuildConfig.VERSION_NAME.substringBefore("-cpap")})" else BuildConfig.VERSION_NAME

    /** The build number in a release tag, or null for a tag that is not one of the fork's. */
    fun buildOf(tag: String): Int? = Regex("^cpap-build-(\\d+)$").find(tag.trim())?.groupValues?.get(1)?.toIntOrNull()

    /** Parse the releases API answer. Pure, so it is unit-testable. */
    fun parse(json: String): Release? = runCatching {
        val o = JSONObject(json)
        val build = buildOf(o.getString("tag_name")) ?: return null
        val assets = o.optJSONArray("assets")
        val apk = assets?.let { a ->
            (0 until a.length()).map { a.getJSONObject(it) }
                .firstOrNull { it.optString("name").endsWith(".apk") }?.optString("browser_download_url")
        }
        Release(
            build = build,
            title = o.optString("name").ifBlank { "Build $build" },
            notes = UpdateCheck.cleanNotes(o.optString("body", "")),
            apkUrl = apk?.ifBlank { null },
            pageUrl = o.optString("html_url"),
        )
    }.getOrNull()

    /** The fork's latest release, or null when offline or the answer is unusable. */
    suspend fun latest(): Release? = withContext(Dispatchers.IO) {
        runCatching {
            val c = (URL(LATEST).openConnection() as HttpURLConnection).apply {
                connectTimeout = 12_000; readTimeout = 12_000
                setRequestProperty("Accept", "application/vnd.github+json")
            }
            try {
                if (c.responseCode != 200) null else parse(c.inputStream.bufferedReader().use { it.readText() })
            } finally {
                c.disconnect()
            }
        }.getOrNull()
    }

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * The newer release to offer, or null. Throttled to [CHECK_INTERVAL_MS] unless [force]; a build the
     * user chose to skip is not offered again by the automatic check (the manual one still shows it).
     */
    suspend fun checkIfDue(context: Context, force: Boolean = false, nowMs: Long = System.currentTimeMillis()): Release? {
        val p = prefs(context)
        if (!force && nowMs - p.getLong(KEY_LAST_CHECK, 0L) in 0 until CHECK_INTERVAL_MS) return null
        p.edit().putLong(KEY_LAST_CHECK, nowMs).apply()
        val r = latest() ?: return null
        if (r.build <= currentBuild) return null
        if (!force && r.build == p.getInt(KEY_SKIPPED, -1)) return null
        return r
    }

    /** Ask now, whatever the throttle and the skipped build say. Restarts the automatic check's interval. */
    suspend fun checkNow(context: Context, nowMs: Long = System.currentTimeMillis()): Check {
        prefs(context).edit().putLong(KEY_LAST_CHECK, nowMs).apply()
        return classify(latest(), currentBuild)
    }

    internal fun classify(latest: Release?, current: Int): Check = when {
        latest == null -> Check.Failed
        latest.build > current -> Check.Available(latest)
        else -> Check.UpToDate
    }

    fun skip(context: Context, build: Int) = prefs(context).edit().putInt(KEY_SKIPPED, build).apply()

    /** Whether Android lets NOOP start an install; if not, [installPermissionIntent] leads there. */
    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    fun installPermissionIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Download the release's APK into the app cache, reporting progress 0..1. Returns the file or null. */
    suspend fun download(context: Context, r: Release, progress: (Float) -> Unit): File? = withContext(Dispatchers.IO) {
        val url = r.apkUrl ?: return@withContext null
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, "noopCPAP-build-${r.build}.apk")
        runCatching {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000; readTimeout = 30_000; instanceFollowRedirects = true
            }
            try {
                if (c.responseCode !in 200..299) return@runCatching null
                val total = c.contentLengthLong.takeIf { it > 0 }
                c.inputStream.use { input ->
                    out.outputStream().use { o ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            o.write(buf, 0, n)
                            done += n
                            total?.let { progress((done.toFloat() / it).coerceIn(0f, 1f)) }
                        }
                    }
                }
                out
            } finally {
                c.disconnect()
            }
        }.getOrNull()?.takeIf { it.length() > 1_000_000 }
    }

    /** Hand the downloaded APK to Android's package installer. */
    fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}
