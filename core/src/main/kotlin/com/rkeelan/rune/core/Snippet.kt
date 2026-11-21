package com.rkeelan.rune.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Clock
import java.time.LocalDate
import java.util.Locale

/** A piece of a snippet's text: text as it is, the place the cursor goes, or the place today's date goes. */
@Serializable
sealed interface SnippetPart {
    @Serializable
    @SerialName("text")
    data class Text(val text: String) : SnippetPart

    @Serializable
    @SerialName("cursor")
    data object Cursor : SnippetPart

    @Serializable
    @SerialName("date")
    data object Date : SnippetPart
}

/**
 * Text that typing [trigger] in a document offers in its place. [parts] are its text, with the place the cursor goes and the places
 * today's date goes held apart from it, so that no text needs escaping. It is offered only in files whose extension is one of
 * [types], which are lower case and without the dot, or in every file if [types] is empty; and with [lineStart], only where the
 * trigger is all there is before the cursor on its line.
 */
@Serializable
data class Snippet(val trigger: String, val parts: List<SnippetPart>, val types: List<String> = emptyList(), val lineStart: Boolean = false) {
    /** Whether the snippet is offered in a file named [fileName]. */
    fun appliesTo(fileName: String): Boolean = types.isEmpty() || fileType(fileName) in types

    /** The text with [date] in place of each date, and where in it the cursor goes: where the snippet marks it, or else the end. */
    fun expand(date: LocalDate): Expansion {
        val text = StringBuilder()
        var cursor = -1
        for (part in parts) {
            when (part) {
                is SnippetPart.Text -> text.append(part.text)
                SnippetPart.Cursor -> if (cursor < 0) cursor = text.length
                SnippetPart.Date -> text.append(SnippetDate.format(date))
            }
        }
        return Expansion(text.toString(), if (cursor < 0) text.length else cursor)
    }

    companion object {
        /**
         * The snippets Rune starts with, which can be changed or deleted like any other: `$r` for an inline note, `$RK ‸ $`, in every
         * file, and `#D` at the start of a line for the heading of a day's entry in a log, `# 21-Nov-2026: `, in Markdown and MDX.
         */
        val DEFAULTS: List<Snippet> =
            listOf(
                Snippet("\$r", listOf(SnippetPart.Text("\$RK "), SnippetPart.Cursor, SnippetPart.Text(" \$"))),
                Snippet("#D", listOf(SnippetPart.Text("# "), SnippetPart.Date, SnippetPart.Text(": ")), listOf("md", "mdx"), lineStart = true),
            )

        /** The extension of [fileName], in lower case and without the dot, or an empty string if it has none. */
        fun fileType(fileName: String): String {
            val dot = fileName.lastIndexOf('.')
            return if (dot < 0) "" else fileName.substring(dot + 1).lowercase(Locale.ROOT)
        }
    }
}

/** A snippet's text as it goes into the document, with the cursor [cursor] characters into it. */
data class Expansion(val text: String, val cursor: Int)

/** The date in a snippet, such as `21-Nov-2026`: the day zero-padded, the month's English abbreviation, and ASCII digits, whatever the locale. */
object SnippetDate {
    private val MONTHS = arrayOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    fun format(date: LocalDate): String = String.format(Locale.ROOT, "%02d-%s-%04d", date.dayOfMonth, MONTHS[date.monthValue - 1], date.year)

    /** Today, by [clock]'s date in its time zone. */
    fun today(clock: Clock): LocalDate = LocalDate.now(clock)
}

/**
 * A snippet's text as its edit screen shows it, with [CURSOR] where the cursor goes and [DATE] where today's date goes, and back.
 */
object SnippetText {
    const val CURSOR = "‸"
    const val DATE = "⟨date⟩"

    /** [parts] as one string, with the cursor and the dates marked. */
    fun marked(parts: List<SnippetPart>): String = parts.joinToString("") {
        when (it) {
            is SnippetPart.Text -> it.text
            SnippetPart.Cursor -> CURSOR
            SnippetPart.Date -> DATE
        }
    }

    /** The parts of [marked], with each [CURSOR] and [DATE] as a part of its own; runs of text between them are joined. */
    fun parts(marked: String): List<SnippetPart> {
        val parts = ArrayList<SnippetPart>()
        var at = 0
        while (at < marked.length) {
            when {
                marked.startsWith(CURSOR, at) -> {
                    parts += SnippetPart.Cursor
                    at += CURSOR.length
                }

                marked.startsWith(DATE, at) -> {
                    parts += SnippetPart.Date
                    at += DATE.length
                }

                else -> {
                    val next = listOf(marked.indexOf(CURSOR, at), marked.indexOf(DATE, at)).filter { it >= 0 }.minOrNull() ?: marked.length
                    parts += SnippetPart.Text(marked.substring(at, next))
                    at = next
                }
            }
        }
        return parts
    }
}

/** A snippet offered at the cursor: it replaces the trigger, from [start] to the cursor, with [expansion]. */
data class SnippetOffer(val snippet: Snippet, val start: Int, val expansion: Expansion) {
    /**
     * What the chip shows: the expansion's first line that is not blank, so that a text starting with a line break still has a label
     * to tap, cut short at [LABEL_LENGTH] code points, never within one.
     */
    val label: String
        get() {
            val line = expansion.text.lineSequence().firstOrNull { it.isNotBlank() } ?: expansion.text.replace("\n", " ⏎ ")
            if (line.codePointCount(0, line.length) <= LABEL_LENGTH) return line
            return line.substring(0, line.offsetByCodePoints(0, LABEL_LENGTH - 1)) + "…"
        }

    companion object {
        const val LABEL_LENGTH = 40
    }
}

/** Finds the snippets whose trigger is just before the cursor. */
object SnippetMatch {
    /**
     * The snippets offered with the cursor at [cursor] in [text], a file named [fileName], with [date] in place of their dates, the
     * longest trigger first, and in the order of [snippets] among triggers of a length. [text] is the document from
     * [textStartsDocument]'s start, or from somewhere after it, in which case what comes before [text] is not known, so a trigger
     * at its very start is not offered.
     *
     * A trigger, ignoring case, is offered where it follows a boundary: the start of the line, or any character but a letter, a
     * digit, or `_`. A snippet that wants the start of a line is offered only where the trigger is all there is before the cursor on
     * its line.
     */
    fun offers(snippets: List<Snippet>, text: CharSequence, cursor: Int, textStartsDocument: Boolean, fileName: String, date: LocalDate): List<SnippetOffer> {
        if (cursor < 0 || cursor > text.length) return emptyList()
        val offers = ArrayList<SnippetOffer>()
        for (snippet in snippets) {
            val trigger = snippet.trigger
            val start = cursor - trigger.length
            if (trigger.isEmpty() || start < 0 || !snippet.appliesTo(fileName)) continue
            if (!text.regionMatches(start, trigger, 0, trigger.length, ignoreCase = true)) continue
            if (!followsBoundary(text, start, textStartsDocument, snippet.lineStart)) continue
            offers += SnippetOffer(snippet, start, snippet.expand(date))
        }
        // A stable sort, so the list's order holds among triggers of a length.
        return offers.sortedByDescending { it.snippet.trigger.length }
    }

    private fun followsBoundary(text: CharSequence, start: Int, textStartsDocument: Boolean, lineStart: Boolean): Boolean {
        if (start == 0) return textStartsDocument
        val before = text[start - 1]
        if (before == '\n') return true
        if (lineStart) return false
        val codePoint = Character.codePointBefore(text, start)
        return !(Character.isLetterOrDigit(codePoint) || codePoint == '_'.code)
    }
}

/**
 * The checks the edit screen makes before it saves a snippet, each giving what it says of what it refuses, or null for what it
 * accepts.
 */
object SnippetRules {
    /**
     * What is wrong with [trigger] for a snippet offered in [types] (empty for every file), among [others], the other snippets: it
     * must be there, have no spaces, and not be the trigger, in any case, of another snippet offered in a file type of its own.
     */
    fun triggerProblem(trigger: String, types: List<String>, others: List<Snippet>): String? {
        if (trigger.isEmpty()) return "Type a trigger, such as \$r."
        if (trigger.any { it.isWhitespace() }) return "A trigger can't have spaces in it."
        val clash = others.firstOrNull { it.trigger.equals(trigger, ignoreCase = true) && overlap(it.types, types) } ?: return null
        val shared =
            when {
                clash.types.isEmpty() -> types
                types.isEmpty() -> clash.types
                else -> clash.types.filter { it in types }
            }
        return "${clash.trigger} is already a trigger " + if (shared.isEmpty()) "in all files." else "in ${shared.joinToString(" and ")} files."
    }

    /** What is wrong with [marked], the text as the edit screen shows it: it must hold more than the cursor, which it marks once at most. */
    fun textProblem(marked: String): String? {
        val marks = marked.split(SnippetText.CURSOR).size - 1
        return when {
            marked.replace(SnippetText.CURSOR, "").isEmpty() -> "Type the text the trigger offers."
            marks > 1 -> "Mark only one place for the cursor."
            else -> null
        }
    }

    /** A file type typed into the edit screen's field, which may start with `.` or `*.`, as it is kept, or why it is refused. */
    fun fileType(typed: String): TypeTyped {
        val trimmed = typed.trim()
        val type = (if (trimmed.startsWith("*.")) trimmed.substring(2) else trimmed.removePrefix(".")).lowercase(Locale.ROOT)
        return when {
            type.isEmpty() -> TypeTyped.Refused("Type a file type, such as log.")
            !TYPE.matches(type) -> TypeTyped.Refused("Type the letters after the dot, such as log.")
            else -> TypeTyped.Accepted(type)
        }
    }

    /** Whether two snippets' file types, each empty for every file, share one. */
    fun overlap(a: List<String>, b: List<String>): Boolean = a.isEmpty() || b.isEmpty() || a.any { it in b }

    private val TYPE = Regex("[a-z0-9_+-]+")
}

/** A file type typed into the edit screen's field. */
sealed interface TypeTyped {
    data class Accepted(val type: String) : TypeTyped

    data class Refused(val message: String) : TypeTyped
}
