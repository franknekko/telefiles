package app.telefiles

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.delay

/**
 * Updates without a store: new versions are posted as APK into the public channel @telefiles_updates, with
 * "versionCode: N" in the caption. The app reads that channel (without joining it), offers a newer one,
 * downloads it and hands it to Android's installer – one tap to install, as Android requires for apps outside a store.
 */
object Updater {
    const val CHANNEL = "telefiles_updates"
    const val TITLE = "Telefiles Updates"
    data class Upd(val code: Long, val fileId: Long, val size: Long, val note: String)

    var available by mutableStateOf<Upd?>(null)
    var progress by mutableStateOf(-1f) // -1: not downloading
    var error by mutableStateOf<String?>(null)
    private var checked = false

    private fun own(ctx: Context) = PackageInfoCompat.getLongVersionCode(ctx.packageManager.getPackageInfo(ctx.packageName, 0))

    /** Looks for a newer version once per start; a version you said "Später" to stays quiet until the next one. */
    suspend fun check(ctx: Context, force: Boolean = false) {
        if (checked && !force) return
        checked = true
        val chat = TdClient.call(req("@type" to "searchPublicChat", "username" to CHANNEL))
        if (chat.type != "chat") return
        val id = chat.i("id")
        var msgs = emptyList<J>()
        for (n in 0 until 3) { // the first call on a channel you are not in often returns only a part
            msgs = TdClient.call(req("@type" to "getChatHistory", "chat_id" to id, "from_message_id" to 0, "offset" to 0, "limit" to 20, "only_local" to false)).a("messages")
            if (msgs.size > 1) break
            delay(400)
        }
        val best = msgs.mapNotNull { m ->
            val c = m.d("content") ?: return@mapNotNull null
            if (c.type != "messageDocument") return@mapNotNull null
            val doc = c.d("document") ?: return@mapNotNull null
            if (!(doc.s("file_name") ?: "").endsWith(".apk", true)) return@mapNotNull null
            val text = c.d("caption")?.s("text") ?: ""
            val code = Regex("""versionCode:\s*(\d+)""").find(text)?.groupValues?.get(1)?.toLongOrNull() ?: return@mapNotNull null
            val f = doc.d("document") ?: return@mapNotNull null
            Upd(code, f.i("id"), f.i("size"), text.lines().filterNot { it.contains("versionCode:") }.joinToString("\n").trim())
        }.maxByOrNull { it.code } ?: return
        val skipped = ctx.getSharedPreferences("update", Context.MODE_PRIVATE).getLong("skip", 0)
        if (best.code > own(ctx) && (force || best.code != skipped)) available = best
    }

    fun later(ctx: Context) {
        available?.let { ctx.getSharedPreferences("update", Context.MODE_PRIVATE).edit().putLong("skip", it.code).apply() }
        available = null
    }

    /** Downloads the APK (with progress) and opens Android's installer. */
    suspend fun install(ctx: Context) {
        val u = available ?: return
        error = null
        progress = 0f
        TdClient.send(req("@type" to "downloadFile", "file_id" to u.fileId, "priority" to 32, "offset" to 0, "limit" to 0, "synchronous" to false))
        while (true) {
            val f = TdClient.call(req("@type" to "getFile", "file_id" to u.fileId))
            val local = f.d("local")
            if (f.type != "file" || local == null) { error = "Download fehlgeschlagen."; progress = -1f; return }
            if (local.b("is_downloading_completed")) {
                progress = -1f
                available = null
                openFile(ctx, local.s("path") ?: return, "application/vnd.android.package-archive")
                return
            }
            if (!local.b("is_downloading_active") && local.i("downloaded_size") == 0L && progress > 0f) { error = "Download unterbrochen."; progress = -1f; return }
            progress = if (u.size > 0) local.i("downloaded_size").toFloat() / u.size else 0f
            delay(400)
        }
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
        title = { Text("Update verfügbar") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Eine neue Version von Telefiles ist da" + (if (u.size > 0) " (${u.size / 1_000_000} MB)." else "."))
                if (u.note.isNotBlank()) Text(u.note, style = MaterialTheme.typography.bodySmall)
                if (loading) LinearProgressIndicator(progress = { Updater.progress }, modifier = Modifier.fillMaxWidth())
                Updater.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { Button(onClick = { go = true }, enabled = !loading) { Text(if (loading) "Lädt …" else "Aktualisieren") } },
        dismissButton = { if (!loading) TextButton(onClick = { Updater.later(ctx) }) { Text("Später") } },
    )
}
