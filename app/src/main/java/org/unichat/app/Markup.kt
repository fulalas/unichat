package org.unichat.app

import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan

object Markup {
    enum class Style(val marker: String) {
        BOLD("*"), ITALIC("_"), STRIKE("~"), CODE("`"), PRE("```");

        val literal get() = this == CODE || this == PRE
    }

    class Mark(val start: Int, val end: Int, val style: Style)

    private const val FENCE = "```"
    private const val TICK = '`'
    private val NESTING = mapOf('*' to Style.BOLD, '_' to Style.ITALIC, '~' to Style.STRIKE)
    private val MARKERS = charArrayOf('*', '_', '~', TICK)

    fun parse(text: String): Pair<String, List<Mark>> {
        if (text.indexOfAny(MARKERS) < 0) return text to emptyList()
        val out = StringBuilder()
        val marks = ArrayList<Mark>()
        scan(text, 0, text.length, out, marks)
        marks.sortWith(compareBy({ it.start }, { it.start - it.end }))
        return out.toString() to marks
    }

    fun render(text: String): CharSequence {
        val (plain, marks) = parse(text)
        if (marks.isEmpty()) return text
        val sp = SpannableStringBuilder(plain)
        for (m in marks) {
            val span: Any = when (m.style) {
                Style.BOLD -> StyleSpan(Typeface.BOLD)
                Style.ITALIC -> StyleSpan(Typeface.ITALIC)
                Style.STRIKE -> StrikethroughSpan()
                Style.CODE, Style.PRE -> TypefaceSpan("monospace")
            }
            sp.setSpan(span, m.start, m.end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sp
    }

    fun withMarkers(plain: String, marks: List<Mark>): String {
        val usable = ArrayList<Mark>()
        val ordered = marks.sortedWith(compareBy({ it.start }, { it.start - it.end }, { it.style.literal }))
        for (m in ordered) {
            if (!readableBack(plain, m)) continue
            if (usable.any { crosses(it, m) || (it.style.literal && inside(m, it)) }) continue
            usable.add(m)
        }
        if (usable.isEmpty()) return plain
        val at = Array(plain.length + 1) { StringBuilder() }
        for (m in usable) {
            at[m.start].append(m.style.marker)
            at[m.end].insert(0, m.style.marker)
        }
        val out = StringBuilder()
        for (i in plain.indices) {
            out.append(at[i])
            out.append(plain[i])
        }
        out.append(at[plain.length])
        return out.toString()
    }

    private fun readableBack(plain: String, m: Mark): Boolean {
        if (m.start < 0 || m.end > plain.length || m.end <= m.start) return false
        val body = plain.substring(m.start, m.end)
        return when (m.style) {
            Style.PRE -> body.isNotBlank() && !body.contains(FENCE)
            Style.CODE -> body.isNotBlank() && !body.contains(TICK) && !body.contains('\n')
            else -> {
                if (body.first().isWhitespace() || body.last().isWhitespace()) return false
                if (m.start > 0 && plain[m.start - 1].isLetterOrDigit()) return false
                m.end == plain.length || !plain[m.end].isLetterOrDigit()
            }
        }
    }

    private fun inside(inner: Mark, outer: Mark): Boolean =
        inner.start >= outer.start && inner.end <= outer.end

    private fun crosses(a: Mark, b: Mark): Boolean =
        (a.start < b.start && b.start < a.end && a.end < b.end) ||
            (b.start < a.start && a.start < b.end && b.end < a.end)

    private fun scan(
        src: String, from: Int, to: Int, out: StringBuilder, marks: MutableList<Mark>,
    ) {
        var i = from
        while (i < to) {
            val c = src[i]
            if (c == TICK) {
                val code = literalAt(src, i, to)
                if (code != null) {
                    val (style, close) = code
                    val start = out.length
                    out.append(src, i + style.marker.length, close)
                    marks.add(Mark(start, out.length, style))
                    i = close + style.marker.length
                    continue
                }
            }
            val style = NESTING[c]
            if (style != null && opens(src, i, to)) {
                val close = closeOf(src, i, to, c)
                if (close > 0) {
                    val start = out.length
                    scan(src, i + 1, close, out, marks)
                    marks.add(Mark(start, out.length, style))
                    i = close + 1
                    continue
                }
            }
            out.append(c)
            i++
        }
    }

    private fun literalAt(src: String, i: Int, to: Int): Pair<Style, Int>? {
        if (src.startsWith(FENCE, i)) {
            val close = src.indexOf(FENCE, i + FENCE.length)
            if (close > 0 && close + FENCE.length <= to &&
                src.substring(i + FENCE.length, close).isNotBlank()
            ) return Style.PRE to close
        }
        if (i > 0 && src[i - 1].isLetterOrDigit()) return null
        for (j in i + 1 until to) {
            val c = src[j]
            if (c == '\n') return null
            if (c != TICK || (j + 1 < src.length && src[j + 1].isLetterOrDigit())) continue
            return if (src.substring(i + 1, j).isNotBlank()) Style.CODE to j else null
        }
        return null
    }

    private fun opens(src: String, i: Int, to: Int): Boolean {
        if (i > 0 && src[i - 1].isLetterOrDigit()) return false
        val next = if (i + 1 < to) src[i + 1] else return false
        return !next.isWhitespace() && next != src[i]
    }

    private fun closeOf(src: String, open: Int, to: Int, marker: Char): Int {
        for (j in open + 2 until to) {
            if (src[j] != marker || src[j - 1].isWhitespace()) continue
            if (j + 1 < src.length && src[j + 1].isLetterOrDigit()) continue
            return j
        }
        return -1
    }
}
