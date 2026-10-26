package com.rkeelan.rune.onedrive

import android.os.Handler
import android.os.Looper
import com.rkeelan.rune.InlineExecutor
import com.rkeelan.rune.QueuedExecutor
import com.rkeelan.rune.core.FileStamp
import com.rkeelan.rune.core.graph.GraphItem
import com.rkeelan.rune.core.graph.ItemRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.File

/** The listings the picker keeps, and the last folder entered: kept across runs of the app, and deleted by Sign out alone. */
@RunWith(RobolectricTestRunner::class)
class KeptListingsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var dir: File
    private val notes = FolderStep("Notes", "ABCDEF123456789", "0ABCDEF123456789!s01")
    private val listing = Listing(listOf(ListedItem("Log.md", "ABCDEF123456789", "0ABCDEF123456789!s02", isFolder = false, size = 12)), listedAt = 1_000)

    @Before
    fun setUp() {
        dir = File(folder.newFolder(), "onedrive")
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** The kept listings as a new run of the app finds them, once it has read what it reads as it starts. */
    private fun started(): KeptListings = KeptListings(dir, InlineExecutor(), Handler(Looper.getMainLooper())).also { idle() }

    private fun read(kept: KeptListings, step: FolderStep): Listing? {
        kept.load(listOf(step))
        idle()
        return kept[step]
    }

    @Test
    fun `a listing kept in one run is read in the next, once a folder needs it`() {
        started().keep(notes, listing)
        val next = started()
        assertNull("listings are read only when needed", next[notes])
        assertTrue(next.holdsListings)
        val read = read(next, notes)
        assertNotNull(read)
        assertEquals(listing.items, read!!.items)
        assertEquals(1_000L, read.listedAt)
    }

    @Test
    fun `the last folder entered is kept across runs`() {
        val chain = listOf(FolderStep.ROOT, notes)
        started().remember(chain)
        assertEquals(chain, started().last)
    }

    @Test
    fun `a damaged listing, or a damaged record of the last folder, is as none`() {
        val kept = started()
        kept.keep(notes, listing)
        kept.remember(listOf(FolderStep.ROOT, notes))
        File(dir, "listings").listFiles()!!.single().writeText("{\"key\":")
        File(dir, "picker.json").writeText("not json")
        val next = started()
        assertNull(read(next, notes))
        assertNull(next.last)
    }

    @Test
    fun `clearing deletes every listing and the last folder, in memory and in storage`() {
        val kept = started()
        kept.keep(notes, listing)
        kept.keep(FolderStep.ROOT, listing)
        kept.remember(listOf(FolderStep.ROOT, notes))
        kept.clear().get()
        assertNull(kept[notes])
        assertNull(kept.last)
        assertFalse(kept.holdsListings)
        assertFalse(File(dir, "listings").exists())
        assertFalse(File(dir, "picker.json").exists())
        val next = started()
        assertFalse(next.holdsListings)
        assertNull(read(next, notes))
    }

    @Test
    fun `a listing being read as the listings are cleared is not kept`() {
        started().keep(notes, listing)
        val files = QueuedExecutor()
        val kept = KeptListings(dir, files, Handler(Looper.getMainLooper()))
        files.runAll()
        idle()
        kept.load(listOf(notes))
        val cleared = kept.clear()
        files.runAll()
        idle()
        assertTrue(cleared.isDone)
        assertNull(kept[notes])
    }

    @Test
    fun `a listing has its folders, then its files, each by name whatever its case, with numbers in order`() {
        fun item(name: String, folder: Boolean) =
            GraphItem(ItemRef("d", name), name, folder, parent = null, FileStamp(1, 2), quickXorHash = null, childCount = if (folder) 0 else null)
        val listed = Listing.of(listOf(item("b.md", false), item("Zed", true), item("A.md", false), item("archive", true)), now = 5)
        assertEquals(listOf("archive", "Zed", "A.md", "b.md"), listed.items.map { it.name })
        assertEquals(5L, listed.listedAt)

        val numbered = listOf("Ch10-Seq1.mdx", "Ch2-Seq10.mdx", "Ch2-Seq1.mdx", "ch2-Seq2.mdx", "Day 10", "Day 2").map { item(it, false) }
        assertEquals(
            listOf("Ch2-Seq1.mdx", "ch2-Seq2.mdx", "Ch2-Seq10.mdx", "Ch10-Seq1.mdx", "Day 2", "Day 10"),
            Listing.of(numbered.shuffled(java.util.Random(1)), now = 5).items.map { it.name },
        )
    }
}
