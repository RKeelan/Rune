package com.rkeelan.rune.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentTest {
    private var clock = 0L
    private val document = Document(Buffers(null), clock = { clock })
    private var cursor = 0L

    private fun text() = String(document.tree.bytes(0, document.length.toInt()), Charsets.ISO_8859_1)

    private fun type(s: String, gap: Long = 100) {
        for (c in s) {
            clock += gap
            document.replace(cursor, 0, byteArrayOf(c.code.toByte()), cursor)
            cursor++
        }
    }

    private fun backspace(times: Int, gap: Long = 100) {
        repeat(times) {
            clock += gap
            document.replace(cursor - 1, 1, ByteArray(0), cursor)
            cursor--
        }
    }

    private fun undo() {
        cursor = document.undo(cursor) ?: error("Nothing to undo")
    }

    @Test
    fun typingWithoutPausingIsUndoneAWordAtATime() {
        type("hello world")
        undo()
        assertEquals("hello ", text())
        undo()
        assertEquals("", text())
        assertFalse(document.canUndo)
    }

    @Test
    fun newlinesAndRunsOfWhitespaceStayWithTheWordBefore() {
        type("one\n  two")
        undo()
        assertEquals("one\n  ", text())
        undo()
        assertEquals("", text())
    }

    @Test
    fun whitespaceBeforeTheFirstWordJoinsIt() {
        type("  one")
        undo()
        assertEquals("", text())
    }

    @Test
    fun aPauseEndsAStep() {
        type("hel")
        clock += Document.PAUSE_MILLIS
        type("lo")
        undo()
        assertEquals("hel", text())
    }

    @Test
    fun backspacingIsUndoneAWordAtATime() {
        type("hello world")
        clock += Document.PAUSE_MILLIS
        backspace(11)
        assertEquals("", text())
        undo()
        assertEquals("hello", text())
        undo()
        assertEquals("hello world", text())
    }

    @Test
    fun aDeletionAfterAnInsertionStartsAStep() {
        type("abc")
        backspace(1)
        undo()
        assertEquals("abc", text())
        undo()
        assertEquals("", text())
    }

    @Test
    fun anAutocorrectionIsOneStep() {
        type("teh")
        // Gboard deletes the word and commits its correction in separate calls.
        clock += 5
        document.replace(0, 3, ByteArray(0), 3)
        clock += 5
        document.replace(0, 0, "the ".toByteArray(), 0)
        cursor = 4
        undo()
        assertEquals("teh", text())
        undo()
        assertEquals("", text())
    }

    @Test
    fun anInsertionElsewhereStartsAStep() {
        type("abcdef")
        cursor = 2
        type("X")
        undo()
        assertEquals("abcdef", text())
    }

    @Test
    fun movingTheCursorAwayAndBackEndsAStep() {
        type("abc")
        document.endUndoGroup()
        type("d")
        undo()
        assertEquals("abc", text())
    }

    @Test
    fun aReplacementIsAStepThatTypingExtends() {
        type("foo ")
        clock += Document.PAUSE_MILLIS
        document.replace(0, 3, "b".toByteArray(), 0)
        cursor = 1
        type("ar")
        assertEquals("bar ", text())
        undo()
        assertEquals("foo ", text())
    }

    @Test
    fun undoAndRedoEndAStep() {
        type("ab")
        undo()
        cursor = document.redo(cursor)!!
        type("c")
        undo()
        assertEquals("ab", text())
    }

    @Test
    fun modifiedFollowsUndoBackToTheOpenedVersion() {
        assertFalse(document.isModified)
        type("a")
        assertTrue(document.isModified)
        undo()
        assertFalse(document.isModified)
        cursor = document.redo(cursor)!!
        assertTrue(document.isModified)
        assertNull(document.redo(cursor))
    }
}
