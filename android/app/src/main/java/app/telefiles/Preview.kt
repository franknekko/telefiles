package app.telefiles

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.File
import androidx.compose.material.icons.filled.Edit
import java.util.zip.ZipFile

/** In-app previews of text-like and Office files: plain text / code / data files, Word (docx), Excel (xlsx), PowerPoint (pptx). */
object PreviewDoc {
    sealed interface Doc {
        class Text(val text: String, val mono: Boolean, val truncated: Boolean) : Doc
        class Sheet(val rows: List<List<String>>, val truncated: Boolean) : Doc
        class Slides(val slides: List<String>) : Doc
    }

    private val textExt = setOf("txt", "md", "markdown", "log", "csv", "tsv", "json", "xml", "yml", "yaml", "ini", "conf", "cfg", "toml", "properties", "html", "htm", "css", "js", "ts", "kt", "java", "py", "rb", "go", "rs", "c", "h", "cpp", "swift", "sh", "bat", "sql", "srt", "vtt", "tex", "rtf", "env", "gitignore")
    private val monoExt = setOf("json", "xml", "yml", "yaml", "ini", "conf", "cfg", "toml", "properties", "html", "htm", "css", "js", "ts", "kt", "java", "py", "rb", "go", "rs", "c", "h", "cpp", "swift", "sh", "bat", "sql", "csv", "tsv", "log", "env")
    const val MAX_BYTES = 25L * 1024 * 1024

    fun ext(item: Item) = (item.fileName ?: item.title).substringAfterLast('.', "").lowercase()

    /** "text", "docx", "xlsx", "pptx" or null when there is no in-app preview. */
    fun kindOf(item: Item): String? {
        if (item.isPost || item.mainFileId == null || item.size > MAX_BYTES) return null
        val e = ext(item)
        return when {
            e in textExt || item.mime?.startsWith("text/") == true -> "text"
            e == "docx" -> "docx"
            e == "xlsx" -> "xlsx"
            e == "pptx" -> "pptx"
            else -> null
        }
    }

    suspend fun load(item: Item, path: String): Doc? = withContext(Dispatchers.IO) {
        runCatching {
            when (kindOf(item)) {
                "text" -> {
                    val f = File(path); val cap = 2L * 1024 * 1024
                    val bytes = f.inputStream().use { it.readNBytes(cap.toInt()) }
                    val s = String(bytes, Charsets.UTF_8).removePrefix("﻿")
                    Doc.Text(s, ext(item) in monoExt, f.length() > cap)
                }
                "docx" -> Doc.Text(docx(path), false, false)
                "xlsx" -> xlsx(path)
                "pptx" -> Doc.Slides(pptx(path))
                else -> null
            }
        }.getOrNull()
    }

    private fun parser(zip: ZipFile, name: String): XmlPullParser? {
        val e = zip.getEntry(name) ?: return null
        val p = android.util.Xml.newPullParser(); p.setInput(zip.getInputStream(e), "UTF-8"); return p
    }

    private fun docx(path: String): String = ZipFile(path).use { zip ->
        val p = parser(zip, "word/document.xml") ?: return@use ""
        val out = StringBuilder(); var inT = false
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            when (ev) {
                XmlPullParser.START_TAG -> when (p.name) { "t" -> inT = true; "tab" -> out.append('\t'); "br", "cr" -> out.append('\n') }
                XmlPullParser.END_TAG -> when (p.name) { "t" -> inT = false; "p" -> out.append('\n'); "tc" -> out.append('\t') }
                XmlPullParser.TEXT -> if (inT) out.append(p.text)
            }
            ev = p.next()
        }
        out.toString().replace(Regex("\n{3,}"), "\n\n").trim()
    }

    private fun colIndex(ref: String): Int { var n = 0; for (ch in ref) { if (ch in 'A'..'Z') n = n * 26 + (ch - 'A' + 1) else break }; return n - 1 }

    private fun xlsx(path: String): Doc.Sheet = ZipFile(path).use { zip ->
        val shared = ArrayList<String>()
        parser(zip, "xl/sharedStrings.xml")?.let { p ->
            val sb = StringBuilder(); var inT = false; var ev = p.eventType
            while (ev != XmlPullParser.END_DOCUMENT) {
                when (ev) {
                    XmlPullParser.START_TAG -> if (p.name == "si") sb.setLength(0) else if (p.name == "t") inT = true
                    XmlPullParser.END_TAG -> if (p.name == "t") inT = false else if (p.name == "si") shared.add(sb.toString())
                    XmlPullParser.TEXT -> if (inT) sb.append(p.text)
                }
                ev = p.next()
            }
        }
        val sheetName = zip.entries().asSequence().map { it.name }.filter { it.startsWith("xl/worksheets/sheet") && it.endsWith(".xml") }.sortedBy { it.length * 1000 + it.hashCode() % 1000 }.minByOrNull { it.filter { c -> c.isDigit() }.toIntOrNull() ?: 99 } ?: return@use Doc.Sheet(emptyList(), false)
        val p = parser(zip, sheetName) ?: return@use Doc.Sheet(emptyList(), false)
        val rows = ArrayList<List<String>>(); var cur = ArrayList<String>()
        var type = ""; var ref = ""; var inV = false; var inT = false; val v = StringBuilder(); var truncated = false
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT && !truncated) {
            when (ev) {
                XmlPullParser.START_TAG -> when (p.name) {
                    "row" -> cur = ArrayList()
                    "c" -> { type = p.getAttributeValue(null, "t") ?: ""; ref = p.getAttributeValue(null, "r") ?: ""; v.setLength(0) }
                    "v" -> inV = true
                    "t" -> inT = true
                }
                XmlPullParser.END_TAG -> when (p.name) {
                    "v" -> inV = false
                    "t" -> inT = false
                    "c" -> {
                        val idx = colIndex(ref).coerceIn(0, 60)
                        while (cur.size < idx) cur.add("")
                        val raw = v.toString()
                        cur.add(if (type == "s") shared.getOrNull(raw.toIntOrNull() ?: -1) ?: "" else raw)
                    }
                    "row" -> { rows.add(cur); if (rows.size >= 500) truncated = true }
                }
                XmlPullParser.TEXT -> if (inV || inT) v.append(p.text)
            }
            ev = p.next()
        }
        Doc.Sheet(rows, truncated)
    }

    private fun pptx(path: String): List<String> = ZipFile(path).use { zip ->
        val names = zip.entries().asSequence().map { it.name }.filter { Regex("ppt/slides/slide\\d+\\.xml").matches(it) }.sortedBy { it.filter { c -> c.isDigit() }.toInt() }.toList()
        names.map { n ->
            val p = parser(zip, n) ?: return@map ""
            val out = StringBuilder(); var inT = false; var ev = p.eventType
            while (ev != XmlPullParser.END_DOCUMENT) {
                when (ev) {
                    XmlPullParser.START_TAG -> if (p.name == "t") inT = true
                    XmlPullParser.END_TAG -> if (p.name == "t") inT = false else if (p.name == "p") out.append('\n')
                    XmlPullParser.TEXT -> if (inT) out.append(p.text)
                }
                ev = p.next()
            }
            out.toString().trim()
        }
    }
}

/** The preview itself: a sheet of "paper" with the text, a grid for spreadsheets, one card per slide. */
@Composable
fun DocPage(item: Item) {
    var loaded by remember(item.id) { mutableStateOf(false) }
    var editing by remember(item.id) { mutableStateOf(false) }
    val doc by produceState<PreviewDoc.Doc?>(null, item.id) {
        val p = item.mainFileId?.let { Repo.path(it) }
        value = if (p != null) PreviewDoc.load(item, p) else null
        loaded = true
    }
    val paper = Color(0xFFFAF7F0); val ink = Color(0xFF26231E)
    Box(Modifier.fillMaxSize().statusBarsPadding().padding(top = 64.dp), contentAlignment = Alignment.Center) {
        when (val d = doc) {
            null -> if (!loaded) CircularProgressIndicator(color = Color.White) else Text(tr("Diese Datei lässt sich nicht als Vorschau anzeigen."), color = Color.White.copy(alpha = 0.8f), modifier = Modifier.padding(32.dp))
            is PreviewDoc.Doc.Text -> if (editing) CoEditor(item, d.text, d.mono) { editing = false }
            else Box(Modifier.fillMaxSize()) {
            Surface(Modifier.fillMaxSize().padding(horizontal = 10.dp).padding(bottom = 10.dp).navigationBarsPadding(), shape = RoundedCornerShape(14.dp), color = paper, shadowElevation = 6.dp) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 16.dp)) {
                    SelectionContainer { Text(d.text.ifBlank { tr("(leer)") }, color = ink, fontFamily = if (d.mono) FontFamily.Monospace else FontFamily.Default, fontSize = if (d.mono) 13.sp else 16.sp, lineHeight = if (d.mono) 19.sp else 25.sp) }
                    if (d.truncated) Text(tr("… Anzeige nach 2 MB gekürzt"), color = ink.copy(alpha = 0.55f), modifier = Modifier.padding(top = 12.dp), fontSize = 12.sp)
                }
            }
            // write in it – together with everyone who has it open right now
            if (!d.truncated && PreviewDoc.ext(item) in setOf("txt", "md", "markdown", "csv", "tsv", "json", "xml", "yml", "yaml", "ini", "html", "htm", "css", "js", "ts", "py", "sh", "srt", "vtt", "tex", "log"))
                androidx.compose.material3.SmallFloatingActionButton({ editing = true }, Modifier.align(Alignment.BottomEnd).padding(end = 22.dp, bottom = 26.dp).navigationBarsPadding()) {
                    androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Filled.Edit, tr("Gemeinsam bearbeiten"))
                }
            }
            is PreviewDoc.Doc.Sheet -> Surface(Modifier.fillMaxSize().padding(horizontal = 10.dp).padding(bottom = 10.dp).navigationBarsPadding(), shape = RoundedCornerShape(14.dp), color = paper, shadowElevation = 6.dp) {
                val hs = rememberScrollState()
                if (d.rows.isEmpty()) Text(tr("Die Tabelle ist leer."), color = ink, modifier = Modifier.padding(18.dp))
                else LazyColumn(Modifier.horizontalScroll(hs)) {
                    itemsIndexed(d.rows) { i, r ->
                        Row(Modifier.background(if (i == 0) Color(0xFFEDE7D8) else if (i % 2 == 0) Color(0xFFF3EFE4) else Color.Transparent)) {
                            r.forEach { c -> Text(c, color = ink, fontSize = 13.sp, maxLines = 2, modifier = Modifier.width(130.dp).padding(horizontal = 8.dp, vertical = 7.dp)) }
                        }
                    }
                    if (d.truncated) item { Text(tr("… nur die ersten 500 Zeilen"), color = ink.copy(alpha = 0.55f), modifier = Modifier.padding(12.dp), fontSize = 12.sp) }
                }
            }
            is PreviewDoc.Doc.Slides -> LazyColumn(Modifier.fillMaxSize().padding(horizontal = 10.dp), verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
                itemsIndexed(d.slides) { i, s ->
                    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), color = paper, shadowElevation = 6.dp) {
                        Column(Modifier.padding(18.dp)) {
                            Text(tr("Folie {0}", i + 1), color = ink.copy(alpha = 0.5f), fontSize = 12.sp)
                            Spacer(Modifier.height(6.dp))
                            SelectionContainer { Text(s.ifBlank { tr("(keine Texte)") }, color = ink, fontSize = 16.sp, lineHeight = 24.sp) }
                        }
                    }
                }
            }
        }
    }
}
