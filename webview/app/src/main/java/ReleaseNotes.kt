package io.github.yawasau.speedbackup.webview

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight

private val noteBold = SpanStyle(fontWeight = FontWeight.SemiBold)
private val inlineMarker = Regex("""`+|\*\*|\]\(|(?:(?<![A-Za-z0-9+.-])[A-Za-z][A-Za-z0-9+.-]*://|www\.|(?<!\S)(?:/|\.\.?/|~/|[A-Za-z]:[\\/]))[^\s<>`]+""")
private val ticks = Regex("""`+""")

/** Localize display prose while retaining the literal contents of code and link destinations. */
internal fun formatReleaseNotes(raw: String, translate: (String) -> String): AnnotatedString = try {
    renderReleaseNotes(raw, translate)
} catch (cancelled: java.util.concurrent.CancellationException) {
    throw cancelled
} catch (_: RuntimeException) {
    AnnotatedString(raw)
} catch (_: LinkageError) {
    // A dictionary initialization failure still leaves the publisher's original notes available.
    AnnotatedString(raw)
}

private fun renderReleaseNotes(raw: String, translate: (String) -> String) = buildAnnotatedString {
    var fence = ""
    var firstLine = true
    for (line in raw.trim('\r', '\n').lineSequence()) {
        val text = line.trim()
        val marker = text.firstOrNull()
        val run = if (marker == '`' || marker == '~') text.takeWhile { it == marker } else ""
        if (fence.isNotEmpty() && run.startsWith(fence) && run.length == text.length) {
            fence = ""
            continue
        }
        if (fence.isEmpty() && run.length >= 3 && (marker == '~' || '`' !in text.drop(run.length))) {
            fence = run
            continue
        }
        if (!firstLine) append('\n')
        firstLine = false
        if (fence.isNotEmpty()) {
            append(line)
            continue
        }
        val heading = text.startsWith('#')
        val body = when {
            heading -> text.trimStart('#').trimStart()
            text.startsWith("- ") || text.startsWith("* ") -> "• " + text.drop(2).trimStart()
            else -> text
        }
        val start = length
        appendNoteLine(body, translate)
        if (heading && length > start) addStyle(noteBold, start, length)
    }
}

private fun AnnotatedString.Builder.appendNoteLine(line: String, translate: (String) -> String) {
    var cursor = 0
    var bold: StringBuilder? = null
    fun write(value: String) {
        val pending = bold
        if (pending == null) append(value) else pending.append(value)
    }
    while (cursor < line.length) {
        val match = inlineMarker.find(line, cursor)
        val start = match?.range?.first ?: line.length
        if (start > cursor) write(translate(line.substring(cursor, start)))
        if (match == null) break
        val token = match.value
        cursor = match.range.last + 1
        when {
            token == "**" -> {
                val pending = bold
                if (pending == null) bold = StringBuilder() else {
                    val from = length
                    append(pending.toString())
                    if (length > from) addStyle(noteBold, from, length)
                    bold = null
                }
            }
            token.startsWith('`') -> {
                val closing = ticks.findAll(line, cursor).firstOrNull { it.value.length == token.length }
                if (closing == null) {
                    write(line.substring(start))
                    break
                }
                write(line.substring(cursor, closing.range.first))
                cursor = closing.range.last + 1
            }
            token == "](" -> {
                var depth = 1
                while (cursor < line.length && depth > 0) {
                    when (line[cursor++]) {
                        '\\' -> if (cursor < line.length) cursor++
                        '(' -> depth++
                        ')' -> depth--
                    }
                }
                write(line.substring(start, cursor))
            }
            else -> {
                // A surrounding bold span may close immediately after a bare URL.
                if (bold != null && token.endsWith("**")) {
                    write(token.dropLast(2))
                    cursor -= 2
                } else write(token)
            }
        }
    }
    bold?.let { append("**"); append(it.toString()) }
}
