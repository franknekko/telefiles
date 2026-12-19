package app.telefiles

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile

/**
 * Files over Telegram's limit (2 GB, with Premium 4 GB), like on the Mac: a video can be made smaller (same length, lower
 * resolution / data rate), anything can be split into ZIP parts (the same split-ZIP format as the Mac: name.z01, name.z02 … name.zip,
 * sent together as one post).
 */
object BigFiles {
    class Ask(val name: String, val size: Long, val isVideo: Boolean, val answer: CompletableDeferred<Int>)
    var ask by mutableStateOf<Ask?>(null)
    /** "für alle weiteren": the answer for the rest of this run. */
    var forAll: Int? = null
    /** What is being made right now (shown in the uploads bar): label, 0…1. */
    var work by mutableStateOf<Pair<String, Float>?>(null)

    const val SHRINK = 0; const val ZIP = 1; const val SKIP = 2; const val DIRECT = 3

    fun isVideo(name: String) = name.substringAfterLast('.', "").lowercase() in setOf("mp4", "mov", "m4v", "mkv", "webm", "avi", "ts", "3gp")

    /** Asks once per file (or not at all when "für alle weiteren" was chosen). */
    suspend fun choose(name: String, size: Long): Int {
        forAll?.let { return it }
        val a = Ask(name, size, isVideo(name), CompletableDeferred())
        withContext(Dispatchers.Main) { ask = a }
        return a.answer.await()
    }

    // ---- making a video smaller (Media3 Transformer, the phone's own video encoder)
    suspend fun shrink(src: File): File? {
        val limit = Repo.maxFileSize * 92 / 100
        val r = android.media.MediaMetadataRetriever()
        val durMs = runCatching { r.setDataSource(src.path); r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() }.getOrNull() ?: 0L
        runCatching { r.release() }
        if (durMs <= 0) return null
        // the data rate that fits: everything × 8 / seconds, minus the sound
        val bps = ((limit * 8.0) / (durMs / 1000.0) - 160_000).toLong().coerceAtLeast(400_000)
        val height = when { bps >= 4_500_000 -> 1080; bps >= 2_000_000 -> 720; else -> 480 }
        val out = File(src.parentFile, src.nameWithoutExtension + ".mp4").let { if (it.path == src.path) File(src.parentFile, src.nameWithoutExtension + "-klein.mp4") else it }
        out.delete()
        val done = CompletableDeferred<Boolean>()
        val t = withContext(Dispatchers.Main) {
            val trans = androidx.media3.transformer.Transformer.Builder(Repo.app)
                .setVideoMimeType(androidx.media3.common.MimeTypes.VIDEO_H264)
                .setAudioMimeType(androidx.media3.common.MimeTypes.AUDIO_AAC)
                .setEncoderFactory(androidx.media3.transformer.DefaultEncoderFactory.Builder(Repo.app)
                    .setRequestedVideoEncoderSettings(androidx.media3.transformer.VideoEncoderSettings.Builder().setBitrate(bps.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()).build()).build())
                .addListener(object : androidx.media3.transformer.Transformer.Listener {
                    override fun onCompleted(composition: androidx.media3.transformer.Composition, exportResult: androidx.media3.transformer.ExportResult) { done.complete(true) }
                    override fun onError(composition: androidx.media3.transformer.Composition, exportResult: androidx.media3.transformer.ExportResult, exportException: androidx.media3.transformer.ExportException) { Repo.dlLog("Verkleinern: ${exportException.message}"); done.complete(false) }
                })
                .build()
            val item = androidx.media3.transformer.EditedMediaItem.Builder(androidx.media3.common.MediaItem.fromUri(android.net.Uri.fromFile(src)))
                .setEffects(androidx.media3.transformer.Effects(emptyList(), listOf(androidx.media3.effect.Presentation.createForHeight(height)))).build()
            trans.start(item, out.path)
            trans
        }
        val holder = androidx.media3.transformer.ProgressHolder()
        while (!done.isCompleted) {
            withContext(Dispatchers.Main) { if (t.getProgress(holder) == androidx.media3.transformer.Transformer.PROGRESS_STATE_AVAILABLE) work = tr("Verkleinere „{0}“ für Telegram … {1} %", src.name, holder.progress) to holder.progress / 100f }
            delay(500)
        }
        withContext(Dispatchers.Main) { work = null }
        return if (done.await() && out.length() in 1..Repo.maxFileSize) out else { out.delete(); null }
    }

    // ---- split ZIP (one stored entry, ZIP64, split like "zip -s": name.z01 … name.zip), readable by the Mac app, Finder, 7-Zip, …
    suspend fun splitZip(src: File): List<File> = withContext(Dispatchers.IO) {
        val partSize = Repo.maxFileSize / 10 * 9
        val dir = File(src.parentFile, "parts-" + System.nanoTime()).apply { mkdirs() }
        val name = src.name.toByteArray(Charsets.UTF_8)
        // pass 1: the checksum
        val crc = java.util.zip.CRC32()
        val buf = ByteArray(1 shl 20)
        src.inputStream().use { inp -> var n: Int; var done = 0L; while (inp.read(buf).also { n = it } > 0) { crc.update(buf, 0, n); done += n; work = tr("Prüfe „{0}“ …", src.name) to (done.toFloat() / src.length()) * 0.3f } }
        // pass 2: write, cutting into parts; a header never spans two parts
        val segs = ArrayList<File>()
        var out: RandomAccessFile? = null
        var pos = 0L
        fun open() { out?.close(); val f = File(dir, "seg${segs.size}"); segs += f; out = RandomAccessFile(f, "rw"); pos = 0 }
        fun room() = partSize - pos
        fun raw(b: ByteArray, off: Int = 0, len: Int = b.size) { out!!.write(b, off, len); pos += len }
        fun block(b: ByteArray) { if (room() < b.size) open(); raw(b) }
        fun le(vararg p: Pair<Long, Int>): ByteArray { val bb = java.nio.ByteBuffer.allocate(p.sumOf { it.second }).order(java.nio.ByteOrder.LITTLE_ENDIAN); for ((v, w) in p) when (w) { 2 -> bb.putShort(v.toShort()); 4 -> bb.putInt(v.toInt()); else -> bb.putLong(v) }; return bb.array() }
        val size = src.length()
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = src.lastModified() }
        val dosTime = ((cal.get(java.util.Calendar.HOUR_OF_DAY) shl 11) or (cal.get(java.util.Calendar.MINUTE) shl 5) or (cal.get(java.util.Calendar.SECOND) / 2)).toLong()
        val dosDate = (((cal.get(java.util.Calendar.YEAR) - 1980) shl 9) or ((cal.get(java.util.Calendar.MONTH) + 1) shl 5) or cal.get(java.util.Calendar.DAY_OF_MONTH)).toLong()
        open()
        raw(le(0x08074b50L to 4))                                   // split archive signature
        val lhDisk = 0L; val lhOff = pos
        block(le(0x04034b50L to 4, 45L to 2, 0x0800L to 2, 0L to 2, dosTime to 2, dosDate to 2, crc.value to 4, 0xFFFFFFFFL to 4, 0xFFFFFFFFL to 4, name.size.toLong() to 2, 20L to 2) + name + le(1L to 2, 16L to 2, size to 8, size to 8))
        src.inputStream().use { inp ->
            var n: Int; var done = 0L
            while (inp.read(buf).also { n = it } > 0) {
                var off = 0
                while (off < n) { if (room() <= 0) open(); val k = minOf((n - off).toLong(), room()).toInt(); raw(buf, off, k); off += k }
                done += n; work = tr("Teile „{0}“ in ZIP-Teile …", src.name) to 0.3f + (done.toFloat() / size) * 0.7f
            }
        }
        val cd = le(0x02014b50L to 4, 45L to 2, 45L to 2, 0x0800L to 2, 0L to 2, dosTime to 2, dosDate to 2, crc.value to 4, 0xFFFFFFFFL to 4, 0xFFFFFFFFL to 4,
            name.size.toLong() to 2, 32L to 2, 0L to 2, 0xFFFFL to 2, 0L to 2, 0L to 4, 0xFFFFFFFFL to 4) + name + le(1L to 2, 28L to 2, size to 8, size to 8, lhOff to 8, lhDisk to 4)
        if (room() < cd.size) open()
        val cdDisk = (segs.size - 1).toLong(); val cdOff = pos
        raw(cd)
        val z64 = le(0x06064b50L to 4, 44L to 8, 45L to 2, 45L to 2, 0L to 4, cdDisk to 4, 1L to 8, 1L to 8, cd.size.toLong() to 8, cdOff to 8)
        val tail = 56 + 20 + 22
        if (room() < tail) open()
        val last = (segs.size - 1).toLong()
        val z64Off = pos
        // the "this disk" fields are the last part's number
        val z64b = z64.copyOf(); java.nio.ByteBuffer.wrap(z64b).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(16, last.toInt())
        raw(z64b)
        raw(le(0x07064b50L to 4, last to 4, z64Off to 8, (last + 1) to 4))
        raw(le(0x06054b50L to 4, 0xFFFFL to 2, 0xFFFFL to 2, 0xFFFFL to 2, 0xFFFFL to 2, 0xFFFFFFFFL to 4, 0xFFFFFFFFL to 4, 0L to 2))
        out?.close()
        work = null
        // the names "zip -s" uses: name.z01, name.z02, …, and the last part name.zip
        segs.mapIndexed { i, f ->
            val t = File(dir, if (i == segs.lastIndex) "${src.name}.zip" else "${src.name}.z%02d".format(i + 1))
            f.renameTo(t); t
        }
    }
}

/** The question for a too big file: make the video smaller, split into ZIP parts, or skip – optionally for all further ones. */
@Composable
fun BigFileDialog() {
    val a = BigFiles.ask ?: return
    var all by remember(a) { mutableStateOf(false) }
    fun answer(c: Int) { if (all) BigFiles.forAll = c; BigFiles.ask = null; a.answer.complete(c) }
    GlassAlertDialog(onDismissRequest = { answer(BigFiles.SKIP) },
        title = { Text(tr("„{0}“ ist größer als {1} GB", a.name, if (Repo.isPremium) "4" else "2")) },
        text = {
            Column {
                Text(android.text.format.Formatter.formatShortFileSize(Repo.app, a.size) + tr(" – Telegram erlaubt {0} höchstens {1} GB pro Datei.", if (Repo.isPremium) tr("mit deinem Premium") else tr("ohne Premium"), if (Repo.isPremium) "4" else "2"))
                Spacer(Modifier.height(8.dp))
                if (a.isVideo) Text(tr("Das Video kann verkleinert werden (gleiche Länge, etwas geringere Auflösung oder Datenrate), bis es passt. Das Original bleibt auf dem Handy."), style = MaterialTheme.typography.bodySmall)
                Text(tr("Oder die Datei wird in mehrere ZIP-Teile geteilt, die zusammen als ein Post gesendet werden (wie auf dem Mac)."), style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(6.dp))
                Text(tr("Oder „Nur direkt senden“: in voller Größe, ohne Grenze – aber nicht in Telegram gespeichert. Sie geht nur direkt an deine anderen Geräte und, in geteilten Ordnern und Chats mit Direktsenden, an die Geräte der anderen, die jetzt verbunden sind oder sich in den nächsten 30 Minuten verbinden. Im Ordner erscheint ein Hinweis."),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) { Checkbox(all, { all = it }); Text(tr("Für alle weiteren zu großen Dateien so machen"), style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                if (a.isVideo) TextButton({ answer(BigFiles.SHRINK) }) { Text(tr("Video verkleinern")) }
                TextButton({ answer(BigFiles.ZIP) }) { Text(tr("In ZIP-Teile teilen")) }
                TextButton({ answer(BigFiles.DIRECT) }) { Text(tr("Nur direkt senden")) }
            }
        },
        dismissButton = { TextButton({ answer(BigFiles.SKIP) }) { Text(tr("Überspringen")) } })
}
