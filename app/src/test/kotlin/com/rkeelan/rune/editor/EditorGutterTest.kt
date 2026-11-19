package com.rkeelan.rune.editor

import android.os.Handler
import android.os.Looper
import android.view.View
import com.rkeelan.rune.CountingPool
import com.rkeelan.rune.documents.DocumentFile
import com.rkeelan.rune.documents.DocumentHost
import com.rkeelan.rune.documents.Documents
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.documents.PathFile
import com.rkeelan.rune.documents.Recents
import com.rkeelan.rune.documents.SlowFile
import com.rkeelan.rune.shutDownWhenDone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The gutter of line numbers: each line numbered on its first row once the line breaks before it are known, and nothing while they
 * are not; and its width, from the most lines the document's bytes could hold until the line index has counted them, then narrowed
 * once to the count, keeping the top row where it was, as turning line numbers off and on does.
 */
@RunWith(RobolectricTestRunner::class)
class EditorGutterTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var dir: File
    private val main get() = shadowOf(Looper.getMainLooper())
    private val pools = CopyOnWriteArrayList<CountingPool>()
    private val slowFiles = ArrayList<SlowFile>()
    private val uncaught: MutableList<Throwable> = Collections.synchronizedList(ArrayList())

    private val threads = ThreadFactory { task ->
        Thread(task).apply {
            isDaemon = true
            setUncaughtExceptionHandler { _, e -> uncaught += e }
        }
    }

    private val lines = (0 until 2_000).joinToString("") { "Line $it of the test file.\n" }

    @Before
    fun setUp() {
        dir = folder.newFolder()
    }

    @After
    fun tearDown() {
        slowFiles.forEach { it.answer() }
        shutDownWhenDone(pools)
        assertEquals(emptyList<Throwable>(), uncaught.toList())
    }

    /** Documents opened, read, and indexed on threads of their own, reading the file rather than a copy. */
    private fun documents(): Documents {
        val host =
            DocumentHost(Handler(Looper.getMainLooper()), File(dir, "private"), CountingPool.cached(threads).also { pools += it }) {
                CountingPool.single(threads).also { pools += it }
            }
        host.copyLimit = 0
        return Documents(host, Recents(File(dir, "recents.json"), CountingPool.single(threads).also { pools += it }))
    }

    /** [text] as a file whose line index waits until [SlowFile.answer], so that its line count is unknown until then. */
    private fun unindexed(text: String): SlowFile {
        val file = File(dir, "slow.txt").apply { writeText(text) }
        return SlowFile(file, hangOpen = false).also {
            it.hangRead = { Thread.currentThread().name.startsWith("index-") }
            slowFiles += it
        }
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (true) {
            main.idle()
            if (condition()) return
            check(System.nanoTime() < deadline) { "Timed out waiting for $what" }
            Thread.sleep(2)
        }
    }

    private fun open(file: DocumentFile): OpenDocument {
        var opened: OpenDocument? = null
        documents().open(file) { opened = it }
        waitFor("${file.name} to open") { opened != null }
        return opened!!
    }

    private fun indexed(text: String): OpenDocument {
        val document = open(PathFile(File(dir, "test.txt").apply { writeText(text) }))
        waitFor("the line index") { document.lineCount != null }
        return document
    }

    private fun view(document: OpenDocument): EditorView {
        val view = EditorView(RuntimeEnvironment.getApplication())
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1080, 1600)
        view.show(document)
        main.idle()
        return view
    }

    /** The number of the line holding each block's start, for blocks that start lines, as [text] numbers them. */
    private fun expectedNumbers(view: EditorView, text: String): List<Long?> {
        val starts = view.textsOnScreen.runningFold(view.position().anchor.start) { start, block -> start + block.toString().toByteArray().size + 1 }
        return view.numbersOnScreen.indices.map { i ->
            val start = starts[i].toInt()
            if (start == 0 || text[start - 1] == '\n') text.substring(0, start).count { it == '\n' } + 1L else null
        }
    }

    @Test
    fun `each line on screen is numbered, as the view scrolls down and back and jumps`() {
        val document = indexed(lines)
        val view = view(document)
        assertEquals((1L..view.numbersOnScreen.size).toList(), view.numbersOnScreen)

        view.scrollByPixels(10_000)
        val far = view.numbersOnScreen
        assertTrue("${far.first()} is far into the file", far.first()!! > 100)
        assertEquals((far.first()!! until far.first()!! + far.size).toList(), far)
        assertEquals(expectedNumbers(view, lines), far)

        view.scrollByPixels(-5_000)
        assertEquals(expectedNumbers(view, lines), view.numbersOnScreen)

        view.jumpTo(0.75)
        assertEquals(expectedNumbers(view, lines), view.numbersOnScreen)
        view.scrollByPixels(-3_000)
        assertEquals(expectedNumbers(view, lines), view.numbersOnScreen)
    }

    @Test
    fun `a line too long to lay out whole is numbered on its first segment alone`() {
        val text = "first\n" + "word ".repeat(4_000) + "\nlast\n"
        val view = view(indexed(text))
        // The 20,000-byte line is laid out in three segments.
        assertEquals(listOf(1L, 2L, null, null, 3L), view.numbersOnScreen.take(5))
    }

    @Test
    fun `a line of exactly the most bytes laid out as one block is numbered whichever way it is reached`() {
        val long = "x".repeat(Blocks.MAX_BLOCK)
        val text = "first\n" + long + "\n" + (0 until 300).joinToString("") { "Line $it\n" }
        val view = view(indexed(text))
        assertEquals("reached from above", 2L, view.numbersOnScreen[1])

        // Laid out by scrolling up from below, from the bytes before the line's end, which hold no newline of its own.
        view.jumpToOffset(text.indexOf("Line 200").toLong())
        assertTrue(view.textsOnScreen.none { it.length == Blocks.MAX_BLOCK })
        repeat(1_000) { if (view.textsOnScreen.none { it.length == Blocks.MAX_BLOCK }) view.scrollByPixels(-20) }
        val shown = view.textsOnScreen.indexOfFirst { it.length == Blocks.MAX_BLOCK }
        assertTrue("the line is on screen", shown >= 0)
        assertEquals("reached from below", 2L, view.numbersOnScreen[shown])
        assertEquals(expectedNumbers(view, text), view.numbersOnScreen)
    }

    @Test
    fun `the numbers follow edits above, below, and across the lines on screen`() {
        val document = indexed(lines)
        val view = view(document)
        view.scrollByPixels(3_000)
        val top = view.numbersOnScreen.first()!!

        // A line added below the top line leaves its number as it was.
        val below = view.position().anchor.start + 3
        view.moveCursorTo(below)
        view.typeAsKeyboard("\n")
        assertEquals(top, view.numbersOnScreen.first())
        val edited = String(document.document.tree.bytes(0, document.document.length.toInt()))
        assertEquals(expectedNumbers(view, edited), view.numbersOnScreen)

        // So does one added above, which moves the text down a line in the document and its number with it.
        view.moveCursorTo(10)
        view.typeAsKeyboard("\n")
        main.idle()
        val twice = String(document.document.tree.bytes(0, document.document.length.toInt()))
        assertEquals(expectedNumbers(view, twice), view.numbersOnScreen)

        view.undo()
        view.undo()
        assertEquals(expectedNumbers(view, lines), view.numbersOnScreen)
    }

    @Test
    fun `lines the line index has not reached have no number until it does`() {
        val file = unindexed(lines)
        val document = open(file)
        val view = view(document)
        // The start of the file needs no count: its first line is line 1, and those below it are counted on screen.
        assertEquals((1L..view.numbersOnScreen.size).toList(), view.numbersOnScreen)

        view.jumpTo(0.5)
        assertTrue(view.numbersOnScreen.isNotEmpty())
        assertTrue(view.numbersOnScreen.all { it == null })

        file.answer()
        waitFor("the line index") { document.lineCount != null }
        assertEquals(expectedNumbers(view, lines), view.numbersOnScreen)
        assertTrue(view.numbersOnScreen.first()!! > 900)
    }

    @Test
    fun `lines are numbered as the line index reaches them, before it is complete`() {
        val text = (0 until 120_000).joinToString("") { "Line $it of the test file.\n" }
        val mb = 1L shl 20
        // The index reads a megabyte at a time: the first once allowed, and the rest only once answered.
        val firstAllowed = AtomicBoolean(false)
        val file = unindexed(text)
        file.hangRead = { position ->
            val indexing = Thread.currentThread().name.startsWith("index-")
            if (indexing && position < mb) {
                while (!firstAllowed.get()) Thread.sleep(1)
            }
            indexing && position >= mb
        }
        val document = open(file)
        val view = view(document)
        view.jumpTo(0.1)
        waitFor("the pages there") { view.numbersOnScreen.isNotEmpty() }
        assertTrue(view.numbersOnScreen.all { it == null })

        // The index reports its progress at most every 250 ms, by Robolectric's clock, which moves only when told to.
        main.idleFor(Duration.ofMillis(300))
        firstAllowed.set(true)
        waitFor("the numbers") { view.numbersOnScreen.first() != null }
        assertNull("the index is not complete", document.lineCount)
        assertEquals(expectedNumbers(view, text), view.numbersOnScreen)
    }

    // Native graphics, so that text is measured and wraps as it does on a phone.
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `the gutter narrows once the line count is known, keeping the top row at the top`() {
        // Lines of one word, longer than a row, so that each wraps over several rows wherever they break.
        val text = (0 until 400).joinToString("") { "$it-" + "x".repeat(3_000) + "\n" }
        val file = unindexed(text)
        val document = open(file)
        val view = view(document)
        assertNull(document.lineCount)
        assertEquals("a line per byte", Gutter.digitsFor(text.length + 1L), view.gutterDigits)

        view.scrollByPixels(20_000)
        repeat(100) { if (view.position().anchor.row == 0) view.scrollByPixels(7) }
        val anchor = view.position().anchor
        assertTrue("the top row is within its line: $anchor", anchor.row > 0)
        val top = view.topRow!!
        val firstCharacter = top.first

        file.answer()
        waitFor("the line index") { document.lineCount == 401L }
        assertEquals(Gutter.digitsFor(401), view.gutterDigits)
        assertNotEquals(top, view.topRow)
        assertEquals(anchor.start, view.position().anchor.start)
        assertTrue("$firstCharacter is in the top row, ${view.topRow}", firstCharacter in view.topRow!!)
    }

    @Test
    fun `the gutter narrowing keeps the text where it was, to the pixel`() {
        val file = unindexed(lines)
        val document = open(file)
        val view = view(document)
        assertNull(document.lineCount)
        view.scrollByPixels(32)
        val anchor = view.position().anchor
        assertTrue("the top row is part way off the screen: $anchor", anchor.pixel > 0)

        file.answer()
        waitFor("the line index") { document.lineCount == 2_001L }
        assertEquals(Gutter.digitsFor(2_001), view.gutterDigits)
        assertEquals(anchor, view.position().anchor)
    }

    @Test
    fun `turning line numbers off and on keeps the text where it was, to the pixel`() {
        val view = view(indexed(lines))
        view.scrollByPixels(32)
        val anchor = view.position().anchor
        assertTrue("the top row is part way off the screen: $anchor", anchor.pixel > 0)
        view.lineNumbers = false
        assertEquals(anchor, view.position().anchor)
        view.lineNumbers = true
        assertEquals(anchor, view.position().anchor)
    }

    @Test
    fun `a gutter sized by a line count known when the document is shown never narrows`() {
        val document = indexed(lines)
        val view = view(document)
        assertEquals(Gutter.digitsFor(2_001), view.gutterDigits)
        view.scrollByPixels(3_000)
        val where = view.position()
        val top = view.topRow

        view.onLineIndexReady()
        assertEquals(Gutter.digitsFor(2_001), view.gutterDigits)
        assertEquals(where, view.position())
        assertEquals(top, view.topRow)
    }

    // Native graphics, so that the text rewraps as the gutter comes and goes.
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `turning line numbers off and on keeps the top row at the top`() {
        val text = (0 until 400).joinToString("") { "$it-" + "x".repeat(3_000) + "\n" }
        val view = view(indexed(text))
        view.scrollByPixels(20_000)
        repeat(100) { if (view.position().anchor.row == 0) view.scrollByPixels(7) }
        val start = view.position().anchor.start
        val top = view.topRow!!

        view.lineNumbers = false
        assertEquals(0, view.gutterDigits)
        assertTrue(view.numbersOnScreen.all { it == null })
        assertNotEquals(top, view.topRow)
        assertEquals(start, view.position().anchor.start)
        assertTrue("${top.first} is in the top row, ${view.topRow}", top.first in view.topRow!!)

        val unnumbered = view.topRow!!
        view.lineNumbers = true
        assertEquals(Gutter.digitsFor(401), view.gutterDigits)
        assertEquals(start, view.position().anchor.start)
        assertTrue("${unnumbered.first} is in the top row, ${view.topRow}", unnumbered.first in view.topRow!!)
    }

    @Test
    fun `a document shown again with line numbers turned off keeps its top line at the top`() {
        val document = indexed(lines)
        val view = view(document)
        view.scrollByPixels(3_000)
        val start = view.position().anchor.start
        view.show(null)

        // As when Settings turns them off: the editor is made again, and shows the document where it was.
        val again = EditorView(RuntimeEnvironment.getApplication())
        again.lineNumbers = false
        again.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
        again.layout(0, 0, 1080, 1600)
        again.show(document)
        assertEquals(0, again.gutterDigits)
        assertEquals(start, again.position().anchor.start)
        assertTrue(again.numbersOnScreen.all { it == null })
    }

    @Test
    fun `a line count the index has published before the document takes it sizes the gutter from the start`() {
        val file = unindexed(lines)
        val document = open(file)
        file.answer()
        // The index is complete, and its post to the main thread, which gives the document its count, has yet to run.
        val deadline = System.nanoTime() + 10_000_000_000L
        while (document.document.buffers.original?.index?.isComplete != true) {
            check(System.nanoTime() < deadline) { "Timed out waiting for the line index" }
            Thread.sleep(2)
        }
        assertNull(document.lineCount)

        val view = EditorView(RuntimeEnvironment.getApplication())
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1080, 1600)
        view.show(document)
        assertEquals(Gutter.digitsFor(2_001), view.gutterDigits)
        waitFor("the line index") { document.lineCount != null }
        assertEquals(Gutter.digitsFor(2_001), view.gutterDigits)
    }

    @Test
    fun `an edit that adds a line needing another digit widens the gutter at once`() {
        val document = indexed((1 until 999).joinToString("") { "$it\n" })
        val view = view(document)
        assertEquals(999L, document.lineCount)
        assertEquals(3, view.gutterDigits)
        view.goToEnd()
        view.typeAsKeyboard("\n")
        assertEquals(1_000L, document.lineCount)
        assertEquals(4, view.gutterDigits)
        assertEquals(1_000L, view.numbersOnScreen.last())

        // Deleting the line leaves the gutter as it is, so that nothing moves.
        view.undo()
        assertEquals(999L, document.lineCount)
        assertEquals(4, view.gutterDigits)
    }
}
