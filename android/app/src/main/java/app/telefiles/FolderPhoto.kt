package app.telefiles

import android.graphics.*
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File

/**
 * The profile picture of a folder in Telegram: the same paper folder as in Telefiles, in the folder's colour.
 * Set only where you may change the channel's info and where there is no picture of your own yet
 * (a picture set by hand is never replaced); hidden folders are left alone.
 */
object FolderPhoto {
    private val prefs get() = Repo.app.getSharedPreferences("telefiles", android.content.Context.MODE_PRIVATE)
    private fun lerp(a: Int, b: Int, t: Float): Int = Color.rgb(
        (Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt(), (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt(), (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt())

    /** The folder as a square picture (640 px) on a light paper background. */
    fun render(color: Int, file: File): File {
        val s = 640
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val w = s.toFloat(); val h = s.toFloat()
        c.drawColor(Color.rgb(247, 244, 236))
        // the folder fills the middle of the picture
        c.save(); c.translate(w * 0.1f, h * 0.1f); c.scale(0.8f, 0.8f)
        val l = w * 0.06f; val r = w * 0.94f; val top = h * 0.2f; val bot = h * 0.82f; val fTop = top + h * 0.2f
        val dark = lerp(color, Color.BLACK, 0.28f); val light = lerp(color, Color.WHITE, 0.22f)
        val back = Path().apply {
            moveTo(l, top + h * 0.08f); lineTo(l, top + h * 0.02f)
            quadTo(l, top - h * 0.04f, l + w * 0.07f, top - h * 0.04f)
            lineTo(w * 0.4f, top - h * 0.04f); lineTo(w * 0.48f, top + h * 0.06f); lineTo(r - w * 0.07f, top + h * 0.06f)
            quadTo(r, top + h * 0.06f, r, top + h * 0.13f); val rr = w * 0.09f; lineTo(r, bot - rr); quadTo(r, bot, r - rr, bot); lineTo(l + rr, bot); quadTo(l, bot, l, bot - rr); close()
        }
        val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = Color.argb(70, 0, 0, 0); maskFilter = BlurMaskFilter(w * 0.07f, BlurMaskFilter.Blur.NORMAL) }
        c.save(); c.translate(0f, h * 0.06f); c.drawPath(back, shadow); c.restore()
        c.drawPath(back, Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = LinearGradient(0f, top, 0f, bot, lerp(dark, Color.WHITE, 0.05f), dark, Shader.TileMode.CLAMP) })
        val plate = RectF(l, fTop, r, bot)
        c.drawRoundRect(plate, w * 0.09f, w * 0.09f, Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = LinearGradient(0f, fTop, 0f, bot, light, color, Shader.TileMode.CLAMP) })
        c.drawRoundRect(RectF(l + w * 0.03f, fTop + h * 0.012f, r - w * 0.03f, fTop + h * 0.024f), h * 0.01f, h * 0.01f, Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = Color.argb(90, 255, 255, 255) })
        c.restore()
        file.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return file
    }

    private fun canChangeInfo(g: J): Boolean {
        val st = g.d("status") ?: return false
        return st.type == "chatMemberStatusCreator" || (st.type == "chatMemberStatusAdministrator" && st.d("rights")?.b("can_change_info") == true)
    }

    private var running = false
    /** All folders (or just [only]): sets the picture where it is missing, or where Telefiles set it before and the colour has changed since. */
    fun sync(only: Long? = null) {
        if (running || !prefs.getBoolean("folder_photos", true)) return
        running = true
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val done = runCatching { JSONObject(prefs.getString("folder_photo_done", "{}")!!) }.getOrDefault(JSONObject())
                for (f in kotlinx.coroutines.withContext(Dispatchers.Main) { Repo.folders.toList() }) {
                    if (only != null && f.id != only) continue
                    if (kotlinx.coroutines.withContext(Dispatchers.Main) { f.isSaved || Repo.trashChatId() == f.id || Direct.hiddenHere(f.id) }) continue
                    val chat = kotlinx.coroutines.withContext(Dispatchers.Main) { Repo.chats[f.id] } ?: continue
                    val sg = chat.d("type")?.i("supergroup_id")?.takeIf { it != 0L } ?: continue
                    val col = folderColor(f.id).toArgb()
                    val sig = "v1:$col"
                    val mine = done.optString(f.id.toString())
                    val hasPhoto = chat.d("photo") != null
                    if (mine == sig) continue
                    if (hasPhoto && mine.isEmpty()) continue            // a picture of your own stays
                    val g = TdClient.call(req("@type" to "getSupergroup", "supergroup_id" to sg))
                    if (g.type == "error" || !canChangeInfo(g)) continue
                    val file = render(col, File(Repo.app.cacheDir, "folder-photo-${f.id}.png"))
                    val r = TdClient.call(req("@type" to "setChatPhoto", "chat_id" to f.id,
                        "photo" to req("@type" to "inputChatPhotoStatic", "photo" to req("@type" to "inputFileLocal", "path" to file.path))))
                    file.delete()
                    if (r.type == "error") { Repo.dlLog("Ordner-Bild: „${f.title}“ nicht gesetzt: ${r.s("message")}"); if ((r.s("message") ?: "").contains("Too Many Requests")) return@launch }          // Telegram says: stop for a while – the next start goes on
                    else { done.put(f.id.toString(), sig); prefs.edit().putString("folder_photo_done", done.toString()).apply(); Repo.dlLog("Ordner-Bild: „${f.title}“ gesetzt") }
                    delay(30_000)         // Telegram limits how fast pictures may be changed: one every 30 s, in the background
                }
            } finally { running = false }
        }
    }
}
