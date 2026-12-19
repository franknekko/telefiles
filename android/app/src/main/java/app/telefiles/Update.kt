package app.telefiles

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Updates without a store: every Android version is a release "android-<versionCode>" with the APK on GitHub
 * (franknekko/telefiles). The app asks GitHub for the newest one, offers it if it is newer than itself,
 * downloads it and hands it to Android's installer – one tap to install, as Android requires for apps outside a store.
 */
object Updater {
    const val REPO = "franknekko/telefiles"
    /** The old Telegram update channel (no longer read): still kept out of the folder list. */
    const val TITLE = "Telefiles Updates"
    data class Upd(val code: Long, val url: String, val size: Long, val note: String)

    var available by mutableStateOf<Upd?>(null)
    var progress by mutableStateOf(-1f) // -1: not downloading
    var error by mutableStateOf<String?>(null)
    private var checked = false

    private fun own(ctx: Context) = PackageInfoCompat.getLongVersionCode(ctx.packageManager.getPackageInfo(ctx.packageName, 0))

    /** Looks for a newer version once per start; a version you said "Später" to stays quiet until the next one. */
    suspend fun check(ctx: Context, force: Boolean = false) {
        if (checked && !force) return
        checked = true
        val best = withContext(Dispatchers.IO) {
            val c = URL("https://api.github.com/repos/$REPO/releases?per_page=20").openConnection() as HttpURLConnection
            c.setRequestProperty("Accept", "application/vnd.github+json")
            c.connectTimeout = 15_000; c.readTimeout = 15_000
            try {
                if (c.responseCode != 200) return@withContext null
                val arr = JSONArray(c.inputStream.bufferedReader().readText())
                (0 until arr.length()).mapNotNull { i ->
                    val r = arr.getJSONObject(i)
                    if (r.optBoolean("draft") || r.optBoolean("prerelease")) return@mapNotNull null
                    val code = Regex("""^android-(\d+)$""").find(r.optString("tag_name"))?.groupValues?.get(1)?.toLongOrNull() ?: return@mapNotNull null
                    val assets = r.optJSONArray("assets") ?: return@mapNotNull null
                    val apk = (0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull { it.optString("name").endsWith(".apk", true) } ?: return@mapNotNull null
                    Upd(code, apk.optString("browser_download_url"), apk.optLong("size"), r.optString("body").trim())
                }.maxByOrNull { it.code }
            } finally { c.disconnect() }
        } ?: return
        val skipped = ctx.getSharedPreferences("update", Context.MODE_PRIVATE).getLong("skip", 0)
        if (best.code > own(ctx) && (force || best.code != skipped)) available = best
    }

    fun later(ctx: Context) {
        available?.let { ctx.getSharedPreferences("update", Context.MODE_PRIVATE).edit().putLong("skip", it.code).apply() }
        available = null
    }

    /** Downloads the APK from GitHub (with progress) and opens Android's installer. */
    suspend fun install(ctx: Context) {
        val u = available ?: return
        error = null
        progress = 0f
        val dir = File(ctx.cacheDir, "update").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val out = File(dir, "Telefiles-${u.code}.apk")
        val ok = withContext(Dispatchers.IO) {
            val c = URL(u.url).openConnection() as HttpURLConnection // GitHub redirects to its file server; followed automatically (both https)
            c.connectTimeout = 20_000; c.readTimeout = 30_000
            try {
                if (c.responseCode != 200) return@withContext false
                val total = c.contentLengthLong.takeIf { it > 0 } ?: u.size
                var done = 0L
                c.inputStream.use { inp -> out.outputStream().use { o ->
                    val buf = ByteArray(64 * 1024)
                    while (true) { val n = inp.read(buf); if (n < 0) break; o.write(buf, 0, n); done += n; if (total > 0) progress = done.toFloat() / total }
                } }
                total <= 0 || done == total
            } finally { c.disconnect() }
        }
        progress = -1f
        if (!ok) { out.delete(); error = tr("Download fehlgeschlagen. Bitte später nochmal versuchen."); return }
        available = null
        openFile(ctx, out.path, "application/vnd.android.package-archive")
    }
}

@Composable
fun UpdateDialog() {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { delay(4000); runCatching { Updater.check(ctx) } }
    val u = Updater.available ?: return
    var go by remember { mutableStateOf(false) }
    LaunchedEffect(go) { if (go) { runCatching { Updater.install(ctx) }.onFailure { Updater.error = it.message; Updater.progress = -1f }; go = false } }
    val loading = Updater.progress >= 0f
    AlertDialog(
        onDismissRequest = { if (!loading) Updater.later(ctx) },
        title = { Text(tr("Update verfügbar")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(tr("Eine neue Version von Telefiles ist da") + (if (u.size > 0) tr(" ({0} MB).", u.size / 1_000_000) else "."))
                if (u.note.isNotBlank()) Text(u.note, style = MaterialTheme.typography.bodySmall)
                if (loading) LinearProgressIndicator(progress = { Updater.progress }, modifier = Modifier.fillMaxWidth())
                Updater.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { Button(onClick = { go = true }, enabled = !loading) { Text(if (loading) tr("Lädt …") else tr("Aktualisieren")) } },
        dismissButton = { if (!loading) TextButton(onClick = { Updater.later(ctx) }) { Text(tr("Später")) } },
    )
}
