package app.telefiles

import android.graphics.Color
import android.graphics.Typeface
import android.text.Editable
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.QuoteSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import android.text.style.URLSpan
import android.widget.EditText

/** Spoiler text is shown with a grey background. */
class SpoilerSpan : BackgroundColorSpan(0x66888888)

/** Conversion between Android spans and Telegram's formatted text (entities use UTF-16 offsets, like Spannable). */
object RichText {
    fun toSpannable(f: J?): SpannableStringBuilder {
        val sb = SpannableStringBuilder(f?.s("text") ?: "")
        for (e in f?.a("entities") ?: emptyList()) {
            val start = e.i("offset").toInt(); val end = start + e.i("length").toInt()
            if (start < 0 || end > sb.length || end <= start) continue
            val span: Any = when (e.d("type")?.type) {
                "textEntityTypeBold" -> StyleSpan(Typeface.BOLD)
                "textEntityTypeItalic" -> StyleSpan(Typeface.ITALIC)
                "textEntityTypeUnderline" -> UnderlineSpan()
                "textEntityTypeStrikethrough" -> StrikethroughSpan()
                "textEntityTypeCode", "textEntityTypePre", "textEntityTypePreCode" -> TypefaceSpan("monospace")
                "textEntityTypeSpoiler" -> SpoilerSpan()
                "textEntityTypeBlockQuote", "textEntityTypeExpandableBlockQuote" -> QuoteSpan(0xFF888888.toInt())
                "textEntityTypeTextUrl" -> URLSpan(e.d("type")?.s("url") ?: "")
                else -> continue
            }
            sb.setSpan(span, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sb
    }

    fun formatted(e: Spanned, from: Int = 0, to: Int = e.length): J {
        val text = e.subSequence(from, to)
        val sub = SpannableStringBuilder(text)
        val out = ArrayList<J>()
        fun add(start: Int, end: Int, type: J) {
            if (end > start) out.add(req("@type" to "textEntity", "offset" to start, "length" to end - start, "type" to type))
        }
        for (span in sub.getSpans(0, sub.length, Any::class.java)) {
            val s = sub.getSpanStart(span); val en = sub.getSpanEnd(span)
            when (span) {
                is StyleSpan -> {
                    if (span.style and Typeface.BOLD != 0) add(s, en, req("@type" to "textEntityTypeBold"))
                    if (span.style and Typeface.ITALIC != 0) add(s, en, req("@type" to "textEntityTypeItalic"))
                }
                is UnderlineSpan -> add(s, en, req("@type" to "textEntityTypeUnderline"))
                is StrikethroughSpan -> add(s, en, req("@type" to "textEntityTypeStrikethrough"))
                is SpoilerSpan -> add(s, en, req("@type" to "textEntityTypeSpoiler"))
                is TypefaceSpan -> if (span.family == "monospace") add(s, en, req("@type" to "textEntityTypeCode"))
                is QuoteSpan -> add(s, en, req("@type" to "textEntityTypeBlockQuote"))
                is URLSpan -> if (span.url.isNotEmpty()) add(s, en, req("@type" to "textEntityTypeTextUrl", "url" to span.url))
            }
        }
        out.sortBy { it.i("offset") }
        return req("@type" to "formattedText", "text" to text.toString(), "entities" to out)
    }
}

/** Gives the Compose toolbar access to the EditText that holds the document. */
class RichController {
    var edit: EditText? = null

    fun formatted(): J = edit?.text?.let { RichText.formatted(it) } ?: req("@type" to "formattedText", "text" to "", "entities" to emptyList<J>())

    /** Selected range, or the whole text when nothing is selected. */
    fun aiSource(): Pair<J, IntRange>? {
        val e = edit ?: return null
        val t = e.text ?: return null
        var a = e.selectionStart; var b = e.selectionEnd
        if (a < 0 || a == b) { a = 0; b = t.length }
        if (a > b) { val x = a; a = b; b = x }
        if (b <= a) return null
        return RichText.formatted(t, a, b) to (a until b)
    }

    fun replace(range: IntRange, with: J) {
        val e = edit ?: return
        e.text?.replace(range.first, range.last + 1, RichText.toSpannable(with))
    }

    fun hasSelection(): Boolean { val e = edit ?: return false; return e.selectionStart != e.selectionEnd && e.selectionStart >= 0 }

    private inline fun <reified T : Any> toggle(crossinline matches: (T) -> Boolean, crossinline make: () -> Any) {
        val e = edit ?: return
        val t = e.text ?: return
        var a = e.selectionStart; var b = e.selectionEnd
        if (a < 0 || a == b) return
        if (a > b) { val x = a; a = b; b = x }
        val existing = t.getSpans(a, b, T::class.java).filter(matches)
        val covered = existing.any { t.getSpanStart(it) <= a && t.getSpanEnd(it) >= b }
        for (sp in existing) {
            val s = t.getSpanStart(sp); val en = t.getSpanEnd(sp)
            t.removeSpan(sp)
            // keep the parts outside the selection
            if (s < a) t.setSpan(cloneSpan(sp), s, a, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (en > b) t.setSpan(cloneSpan(sp), b, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (!covered) t.setSpan(make(), a, b, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun cloneSpan(sp: Any): Any = when (sp) {
        is StyleSpan -> StyleSpan(sp.style)
        is UnderlineSpan -> UnderlineSpan()
        is StrikethroughSpan -> StrikethroughSpan()
        is SpoilerSpan -> SpoilerSpan()
        is TypefaceSpan -> TypefaceSpan(sp.family ?: "monospace")
        is QuoteSpan -> QuoteSpan(0xFF888888.toInt())
        is URLSpan -> URLSpan(sp.url)
        else -> sp
    }

    fun bold() = toggle<StyleSpan>({ it.style == Typeface.BOLD }) { StyleSpan(Typeface.BOLD) }
    fun italic() = toggle<StyleSpan>({ it.style == Typeface.ITALIC }) { StyleSpan(Typeface.ITALIC) }
    fun underline() = toggle<UnderlineSpan>({ true }) { UnderlineSpan() }
    fun strike() = toggle<StrikethroughSpan>({ true }) { StrikethroughSpan() }
    fun code() = toggle<TypefaceSpan>({ it.family == "monospace" }) { TypefaceSpan("monospace") }
    fun spoiler() = toggle<SpoilerSpan>({ true }) { SpoilerSpan() }
    fun quote() = toggle<QuoteSpan>({ true }) { QuoteSpan(0xFF888888.toInt()) }
    fun link(url: String?) {
        val e = edit ?: return
        val t = e.text ?: return
        var a = e.selectionStart; var b = e.selectionEnd
        if (a < 0 || a == b) return
        if (a > b) { val x = a; a = b; b = x }
        for (sp in t.getSpans(a, b, URLSpan::class.java)) {
            val s = t.getSpanStart(sp); val en = t.getSpanEnd(sp)
            t.removeSpan(sp)
            if (s < a) t.setSpan(URLSpan(sp.url), s, a, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (en > b) t.setSpan(URLSpan(sp.url), b, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (!url.isNullOrBlank()) t.setSpan(URLSpan(url), a, b, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
}
