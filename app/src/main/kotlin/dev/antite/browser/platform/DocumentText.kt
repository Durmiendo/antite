package dev.antite.browser.platform

import android.graphics.Typeface
import android.text.Html
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.URLSpan

internal fun staticHtml(source: String): CharSequence {
    val text = SpannableStringBuilder(Html.fromHtml(source, Html.FROM_HTML_MODE_COMPACT))
    text.getSpans(0, text.length, URLSpan::class.java).forEach(text::removeSpan)
    text.getSpans(0, text.length, ForegroundColorSpan::class.java).forEach(text::removeSpan)
    return text
}

private fun SpannableStringBuilder.style(span: Any, start: Int) {
    if (length > start) setSpan(span, start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
}

internal fun markdown(source: String): CharSequence {
    val out = SpannableStringBuilder()
    var code = false
    val inline = Regex("""\*\*([^*\n]+)\*\*|\*([^*\n]+)\*|`([^`\n]+)`""")
    for (line in source.lineSequence()) {
        if (line.startsWith("```")) {
            code = !code
            continue
        }
        val start = out.length
        if (code) {
            out.append(line)
            out.style(TypefaceSpan("monospace"), start)
        } else {
            val level = line.takeWhile { it == '#' }.length.takeIf { it in 1..6 && line.getOrNull(it) == ' ' } ?: 0
            val body = when {
                level > 0 -> line.drop(level + 1)
                line.startsWith("- ") || line.startsWith("* ") -> "• " + line.drop(2)
                line.startsWith("> ") -> "│ " + line.drop(2)
                else -> line
            }
            var pos = 0
            for (hit in inline.findAll(body)) {
                out.append(body, pos, hit.range.first)
                val from = out.length
                val i = (1..3).first { hit.groups[it] != null }
                out.append(hit.groupValues[i])
                out.style(if (i == 3) TypefaceSpan("monospace") else StyleSpan(if (i == 1) Typeface.BOLD else Typeface.ITALIC), from)
                pos = hit.range.last + 1
            }
            out.append(body, pos, body.length)
            if (level > 0) {
                out.style(StyleSpan(Typeface.BOLD), start)
                out.style(RelativeSizeSpan(1.65f - level * 0.1f), start)
            }
        }
        out.append('\n')
    }
    return out
}

internal fun highlightJson(source: String, accent: Int, literal: Int): CharSequence {
    val out = SpannableStringBuilder(source)
    val tokens = Regex(""""(?:[^"\\]++|\\.)*+"|true|false|null|-?[0-9][0-9.Ee+\-]*""")
    for ((count, hit) in tokens.findAll(source).withIndex()) {
        if (count >= 12000) break
        val end = hit.range.last + 1
        val color = if (source.getOrNull(end) == ':') accent else literal
        out.setSpan(ForegroundColorSpan(color), hit.range.first, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    return out
}
