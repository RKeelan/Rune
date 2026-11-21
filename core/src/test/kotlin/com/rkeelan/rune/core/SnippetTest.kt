package com.rkeelan.rune.core

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

class SnippetTest {
    private val date = LocalDate.of(2026, 11, 21)
    private val r = Snippet.DEFAULTS[0]
    private val d = Snippet.DEFAULTS[1]

    private fun snippet(trigger: String, marked: String, types: List<String> = emptyList(), lineStart: Boolean = false) =
        Snippet(trigger, SnippetText.parts(marked), types, lineStart)

    private fun offers(text: String, file: String = "Notes.md", snippets: List<Snippet> = Snippet.DEFAULTS, starts: Boolean = true, cursor: Int = text.length) =
        SnippetMatch.offers(snippets, text, cursor, starts, file, date)

    private fun labels(text: String, file: String = "Notes.md", snippets: List<Snippet> = Snippet.DEFAULTS, starts: Boolean = true) =
        offers(text, file, snippets, starts).map { it.label }

    // The date

    @Test
    fun theDayIsZeroPaddedAndTheMonthAbbreviated() {
        assertEquals("12-Nov-2026", SnippetDate.format(LocalDate.of(2026, 11, 12)))
        assertEquals("01-Jan-2027", SnippetDate.format(LocalDate.of(2027, 1, 1)))
        assertEquals("10-Sep-2026", SnippetDate.format(LocalDate.of(2026, 9, 10)))
    }

    @Test
    fun everyMonthHasItsEnglishAbbreviation() {
        val months = (1..12).map { SnippetDate.format(LocalDate.of(2026, it, 1)).substring(3, 6) }
        assertEquals(listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"), months)
    }

    @Test
    fun monthsAndDigitsAreEnglishWhateverTheLocale() {
        val default = Locale.getDefault()
        try {
            for (locale in listOf(Locale.FRANCE, Locale.forLanguageTag("ar-EG"), Locale.forLanguageTag("fa-IR"))) {
                Locale.setDefault(locale)
                assertEquals("05-Feb-2026", SnippetDate.format(LocalDate.of(2026, 2, 5)))
                assertEquals("md", Snippet.fileType("NOTES.MD"))
            }
        } finally {
            Locale.setDefault(default)
        }
    }

    @Test
    fun todayIsTheDateInTheClocksTimeZone() {
        // 04:30 UTC on 13 November is still 12 November in Toronto.
        val instant = Instant.parse("2026-11-13T04:30:00Z")
        assertEquals(LocalDate.of(2026, 11, 12), SnippetDate.today(Clock.fixed(instant, ZoneId.of("America/Toronto"))))
        assertEquals(LocalDate.of(2026, 11, 13), SnippetDate.today(Clock.fixed(instant, ZoneId.of("UTC"))))
    }

    // Expanding

    @Test
    fun theDefaultsExpandToTheNoteAndTheLogHeading() {
        assertEquals(Expansion("\$RK  \$", 4), r.expand(date))
        assertEquals(Expansion("# 21-Nov-2026: ", 15), d.expand(date))
    }

    @Test
    fun withoutACursorTheCursorGoesAtTheEnd() {
        assertEquals(Expansion("Rune", 4), snippet("r", "Rune").expand(date))
        assertEquals(Expansion("21-Nov-2026 and 21-Nov-2026", 0), snippet("dd", "‸⟨date⟩ and ⟨date⟩").expand(date))
    }

    @Test
    fun markedTextKeepsTheCursorAndDatesApartFromTheText() {
        assertEquals(listOf(SnippetPart.Text("\$RK "), SnippetPart.Cursor, SnippetPart.Text(" \$")), SnippetText.parts("\$RK ‸ \$"))
        assertEquals(listOf(SnippetPart.Text("# "), SnippetPart.Date, SnippetPart.Text(": ")), SnippetText.parts("# ⟨date⟩: "))
        assertEquals(listOf(SnippetPart.Date, SnippetPart.Cursor), SnippetText.parts("⟨date⟩‸"))
        assertEquals(emptyList<SnippetPart>(), SnippetText.parts(""))
        for (marked in listOf("\$RK ‸ \$", "# ⟨date⟩: ", "a\nb ‸", "⟨date⟩‸", "⟨date", "x⟩")) {
            assertEquals(marked, SnippetText.marked(SnippetText.parts(marked)))
        }
    }

    @Test
    fun aSnippetKeptAsJsonNeedsNoEscapes() {
        val json = Json.encodeToString(Snippet.serializer(), d)
        assertEquals(
            """{"trigger":"#D","parts":[{"type":"text","text":"# "},{"type":"date"},{"type":"text","text":": "}],"types":["md","mdx"],"lineStart":true}""",
            json,
        )
        assertEquals(d, Json.decodeFromString(Snippet.serializer(), json))
        assertEquals(r, Json.decodeFromString(Snippet.serializer(), Json.encodeToString(Snippet.serializer(), r)))
    }

    // Matching

    @Test
    fun aTriggerAfterABoundaryIsOffered() {
        assertEquals(listOf("\$RK  \$"), labels("Fix this \$r"))
        assertEquals(listOf("\$RK  \$"), labels("\$r"))
        assertEquals(listOf("\$RK  \$"), labels("one\n\$r"))
        assertEquals(listOf("\$RK  \$"), labels("(\$r"))
        assertEquals(listOf("\$RK  \$"), labels("x.\$r"))
    }

    @Test
    fun aTriggerAfterALetterDigitOrUnderscoreIsNotOffered() {
        for (text in listOf("this\$r", "9\$r", "_\$r", "é\$r", "𝐀\$r")) assertEquals(text, emptyList<String>(), labels(text))
        assertEquals(emptyList<String>(), labels("\$rx"))
        assertEquals(emptyList<String>(), labels("\$"))
    }

    @Test
    fun matchingIgnoresCase() {
        assertEquals(listOf("\$RK  \$"), labels("\$R"))
        assertEquals(listOf("# 21-Nov-2026: "), labels("#d"))
    }

    @Test
    fun atTheStartOfALineOnlyIsOfferedOnlyWithNothingElseBeforeTheCursor() {
        assertEquals(listOf("# 21-Nov-2026: "), labels("#D"))
        assertEquals(listOf("# 21-Nov-2026: "), labels("Intro\n#D"))
        for (text in listOf("x#D", " #D", "##D", "a #D", "Intro\n #D")) assertEquals(text, emptyList<String>(), labels(text))
    }

    @Test
    fun onlyTextBeforeTheCursorCounts() {
        val offered = offers("#DTitle\n", cursor = 2)
        assertEquals(listOf(0), offered.map { it.start })
        assertEquals(emptyList<SnippetOffer>(), offers("#DTitle\n", cursor = 3))
    }

    @Test
    fun aTriggerAtTheStartOfAWindowThatDoesNotStartTheDocumentIsNotOffered() {
        assertEquals(emptyList<String>(), labels("#D", starts = false))
        assertEquals(emptyList<String>(), labels("\$r", starts = false))
        assertEquals(listOf("# 21-Nov-2026: "), labels("x\n#D", starts = false))
        assertEquals(listOf("\$RK  \$"), labels("x \$r", starts = false))
    }

    @Test
    fun onlySnippetsForTheFilesTypeAreOffered() {
        assertEquals(listOf("# 21-Nov-2026: "), labels("#D", file = "Chapter.MDX"))
        assertEquals(emptyList<String>(), labels("#D", file = "log.txt"))
        assertEquals(emptyList<String>(), labels("#D", file = "README"))
        assertEquals(listOf("\$RK  \$"), labels("\$r", file = "log.txt"))
        assertEquals(listOf("\$RK  \$"), labels("\$r", file = "README"))
        assertTrue(d.appliesTo("a.b.md"))
        assertFalse(d.appliesTo("md"))
    }

    @Test
    fun theLongestTriggerIsOfferedFirstAndTheListsOrderHoldsAmongEquals() {
        val rune = snippet("r", "Rune")
        val ruin = snippet("R", "Ruin")
        assertEquals(listOf("\$RK  \$", "Rune", "Ruin"), labels("\$r", snippets = listOf(rune, r, ruin)))
        assertEquals(listOf(0, 1), offers("\$r", snippets = listOf(rune, r)).map { it.start })
    }

    @Test
    fun aLabelIsTheFirstLineCutShort() {
        assertEquals(listOf("one"), labels("x", snippets = listOf(snippet("x", "one\ntwo"))))
        val long = "a".repeat(50)
        assertEquals(listOf("a".repeat(39) + "…"), labels("x", snippets = listOf(snippet("x", long))))
        assertEquals(listOf("a".repeat(40)), labels("x", snippets = listOf(snippet("x", "a".repeat(40)))))
    }

    @Test
    fun aLabelIsTheFirstLineThatIsNotBlank() {
        assertEquals(listOf("Dear Sir,"), labels("x", snippets = listOf(snippet("x", "\n  \nDear Sir,\n‸"))))
        assertEquals(listOf(" ⏎ "), labels("x", snippets = listOf(snippet("x", "\n"))))
    }

    @Test
    fun aLabelIsCutBetweenCodePoints() {
        val face = "😀"
        assertEquals(listOf(face.repeat(39) + "…"), labels("x", snippets = listOf(snippet("x", face.repeat(41)))))
        assertEquals(listOf(face.repeat(40)), labels("x", snippets = listOf(snippet("x", face.repeat(40)))))
        assertEquals(listOf("a" + face.repeat(38) + "…"), labels("x", snippets = listOf(snippet("x", "a" + face.repeat(40)))))
    }

    @Test
    fun anEmptyTriggerIsNeverOffered() {
        assertEquals(emptyList<String>(), labels("x", snippets = listOf(snippet("", "y"))))
    }

    // The edit screen's checks

    @Test
    fun aTriggerMustBeThereWithoutSpaces() {
        assertEquals("Type a trigger, such as \$r.", SnippetRules.triggerProblem("", emptyList(), emptyList()))
        assertEquals("A trigger can't have spaces in it.", SnippetRules.triggerProblem("a b", emptyList(), emptyList()))
        assertEquals("A trigger can't have spaces in it.", SnippetRules.triggerProblem("a\tb", emptyList(), emptyList()))
        assertNull(SnippetRules.triggerProblem("\$x", emptyList(), Snippet.DEFAULTS))
    }

    @Test
    fun theSameTriggerIsAllowedOnlyWhereFileTypesDoNotOverlap() {
        assertNull(SnippetRules.triggerProblem("#D", listOf("txt"), Snippet.DEFAULTS))
        assertEquals("#D is already a trigger in md files.", SnippetRules.triggerProblem("#d", listOf("md", "txt"), Snippet.DEFAULTS))
        assertEquals("#D is already a trigger in md and mdx files.", SnippetRules.triggerProblem("#D", emptyList(), Snippet.DEFAULTS))
        assertEquals("\$r is already a trigger in txt files.", SnippetRules.triggerProblem("\$R", listOf("txt"), Snippet.DEFAULTS))
        assertEquals("\$r is already a trigger in all files.", SnippetRules.triggerProblem("\$r", emptyList(), Snippet.DEFAULTS))
    }

    @Test
    fun textMustBeThereWithOneCursorAtMost() {
        assertEquals("Type the text the trigger offers.", SnippetRules.textProblem(""))
        assertEquals("Type the text the trigger offers.", SnippetRules.textProblem("‸"))
        assertEquals("Mark only one place for the cursor.", SnippetRules.textProblem("a‸b‸"))
        assertNull(SnippetRules.textProblem("⟨date⟩"))
        assertNull(SnippetRules.textProblem("\$RK ‸ \$"))
    }

    @Test
    fun aFileTypeIsTheLettersAfterTheDot() {
        assertEquals(TypeTyped.Accepted("log"), SnippetRules.fileType(" log "))
        assertEquals(TypeTyped.Accepted("log"), SnippetRules.fileType(".LOG"))
        assertEquals(TypeTyped.Accepted("c++"), SnippetRules.fileType("*.c++"))
        assertEquals(TypeTyped.Refused("Type a file type, such as log."), SnippetRules.fileType("  "))
        assertEquals(TypeTyped.Refused("Type the letters after the dot, such as log."), SnippetRules.fileType("my log"))
        assertEquals(TypeTyped.Refused("Type the letters after the dot, such as log."), SnippetRules.fileType("a.b"))
    }
}
