package com.rkeelan.rune.documents

import android.net.Uri
import com.rkeelan.rune.InlineExecutor
import com.rkeelan.rune.core.graph.ItemRef
import com.rkeelan.rune.onedrive.FolderStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

/** The recent files and the recent folders: which folder a file opened is in, and what is kept of them from one process to the next. */
@RunWith(RobolectricTestRunner::class)
class RecentsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context get() = RuntimeEnvironment.getApplication()

    private val notes = listOf(FolderStep.ROOT, FolderStep("Notes", "D1", "N1"))
    private val old = notes + FolderStep("Old", "D1", "O1")

    private fun recents(dir: File = folder.root) = Recents(File(dir, "recents.json"), InlineExecutor())

    private fun phoneFile(id: String) = SafFile(context, Uri.parse("content://com.android.externalstorage.documents/document/" + Uri.encode(id)))

    private fun oneDriveFile(item: String, location: String, parent: ItemRef?, chain: List<FolderStep>?, known: Boolean = true) = OneDriveFile(
        ItemRef("D1", item),
        "$item.md",
        location,
        graph = { error("Graph is not asked") },
        directoryFor = { File(folder.root, it.hashCode().toString()) },
        lastParent = parent,
        knownLocation = known,
        folder = chain,
    )

    @Test
    fun `a file in the phone's shared storage makes its folder recent, as a document URI Android's picker can start in`() {
        val recents = recents()
        recents.opened(phoneFile("primary:Download/rune-test/README.md"), now = 1)
        recents.opened(phoneFile("primary:Notes.md"), now = 2)

        val (root, test) = recents.folders
        assertEquals("Internal storage", root.name)
        assertEquals("This phone", root.location)
        assertEquals("content://com.android.externalstorage.documents/document/primary%3A", root.uri)
        assertEquals("rune-test", test.name)
        assertEquals("This phone · Download/rune-test", test.location)
        assertEquals("content://com.android.externalstorage.documents/document/primary%3ADownload%2Frune-test", test.uri)
        assertNull(test.chain)
    }

    @Test
    fun `a file of any other provider, whose URI does not tell its folder, makes no folder recent`() {
        val recents = recents()
        recents.opened(SafFile(context, Uri.parse("content://com.android.providers.downloads.documents/document/msf%3A31")), now = 1)
        recents.opened(PathFile(File(folder.root, "a.md")), now = 2)
        assertEquals(2, recents.files.size)
        assertEquals(emptyList<RecentFolder>(), recents.folders)
    }

    @Test
    fun `a file in OneDrive makes its folder recent, with the way to it from the root, most recent first, once each`() {
        val recents = recents()
        recents.opened(oneDriveFile("a", "OneDrive › Notes", ItemRef("D1", "N1"), notes), now = 1)
        recents.opened(oneDriveFile("b", "OneDrive › Notes › Old", ItemRef("D1", "O1"), old), now = 2)
        recents.opened(oneDriveFile("c", "OneDrive › Notes", ItemRef("D1", "N1"), notes), now = 3)

        assertEquals(listOf("Notes", "Old"), recents.folders.map { it.name })
        assertEquals("OneDrive › Notes", recents.folders[0].location)
        assertEquals(notes, recents.folders[0].chain)
        assertEquals(3, recents.folders[0].usedAt)
    }

    @Test
    fun `a file reopened without the way to its folder finds it among the recent folders, or makes the root recent for a file there`() {
        val recents = recents()
        recents.opened(oneDriveFile("a", "OneDrive › Notes › Old", ItemRef("D1", "O1"), old), now = 1)
        recents.opened(oneDriveFile("b", "OneDrive › Notes", ItemRef("D1", "N1"), notes), now = 2)

        // As a recent file opens again from Home: its folder known only by its IDs.
        recents.opened(oneDriveFile("a", "OneDrive › Notes › Old", ItemRef("D1", "O1"), chain = null), now = 3)
        assertEquals(listOf("Old", "Notes"), recents.folders.map { it.name })
        assertEquals(old, recents.folders[0].chain)

        recents.opened(oneDriveFile("r", "OneDrive", ItemRef("D1", "ROOT"), chain = null), now = 4)
        assertEquals(listOf(FolderStep.ROOT), recents.folders[0].chain)

        // Not a recent folder, and not in the root: the way there is not known.
        recents.opened(oneDriveFile("x", "OneDrive › Elsewhere", ItemRef("D1", "E1"), chain = null), now = 5)
        assertEquals(3, recents.folders.size)

        // Reached by its key alone, whose location is a stand-in.
        recents.opened(oneDriveFile("y", "OneDrive", parent = null, chain = null, known = false), now = 6)
        assertEquals(3, recents.folders.size)
    }

    @Test
    fun `a file moved to a folder it was made in makes that folder recent`() {
        val recents = recents()
        val made = oneDriveFile("copy", "OneDrive › Notes › Old", ItemRef("D1", "O1"), old)
        recents.opened(oneDriveFile("a", "OneDrive › Notes", ItemRef("D1", "N1"), notes), now = 1)
        recents.moved(recents.files.single().key, made, now = 2)
        assertEquals(listOf("Old", "Notes"), recents.folders.map { it.name })
    }

    @Test
    fun `the recent folders are kept from one process to the next, and those forgotten stay forgotten`() {
        val recents = recents()
        recents.opened(oneDriveFile("a", "OneDrive › Notes", ItemRef("D1", "N1"), notes), now = 1)
        recents.opened(phoneFile("primary:Download/a.md"), now = 2)
        assertEquals(recents.folders, recents().folders)

        recents.forgetFolder(recents.folders[0].key)
        assertEquals(listOf("Notes"), recents().folders.map { it.name })
    }

    @Test
    fun `a file or folder forgotten goes back where it was, unless it has been used again since`() {
        val recents = recents()
        for (name in listOf("a", "b", "c")) recents.opened(phoneFile("primary:$name/$name.md"), now = name[0].code.toLong())
        val (c, b) = recents.files
        val folderB = recents.folders[1]

        recents.forget(b.key)
        recents.forgetFolder(folderB.key)
        recents.restore(b, 1)
        recents.restoreFolder(folderB, 1)
        assertEquals(listOf("c.md", "b.md", "a.md"), recents.files.map { it.name })
        assertEquals(listOf("c", "b", "a"), recents.folders.map { it.name })

        recents.forget(c.key)
        recents.opened(phoneFile("primary:c/c.md"), now = 100)
        recents.restore(c, 2)
        assertEquals(listOf("c.md", "b.md", "a.md"), recents.files.map { it.name })
    }

    @Test
    fun `a damaged list of folders leaves out those Rune could not show, and a file opened afterwards still finds its folder`() {
        File(folder.root, "recent-folders.json").writeText(
            """[
                {"key": "a", "name": "Empty", "location": "", "usedAt": 1, "chain": []},
                {"key": "b", "name": "No drive", "location": "", "usedAt": 2, "chain": [{"name": "OneDrive"}, {"name": "N", "itemId": "N1"}]},
                {"key": "c", "name": "Nowhere", "location": "", "usedAt": 3},
                {"key": "d", "name": "Notes", "location": "OneDrive › Notes", "usedAt": 4, "chain": [{"name": "OneDrive"}, {"name": "Notes", "driveId": "D1", "itemId": "N1"}]},
                {"key": "e", "name": "Download", "location": "This phone · Download", "usedAt": 5, "uri": "content://x/document/primary%3ADownload"}
            ]""",
        )
        val recents = recents()
        assertEquals(listOf("Notes", "Download"), recents.folders.map { it.name })

        recents.opened(oneDriveFile("a", "OneDrive › Notes", ItemRef("D1", "N1"), chain = null), now = 6)
        assertEquals(notes, recents.folders[0].chain)
    }

    @Test
    fun `a list of folders that is not JSON reads as none`() {
        File(folder.root, "recent-folders.json").writeText("[{\"key\": ")
        assertEquals(emptyList<RecentFolder>(), recents().folders)
    }

    @Test
    fun `a folder gone from OneDrive is forgotten with the folders in it`() {
        val recents = recents()
        recents.opened(oneDriveFile("a", "OneDrive › Notes › Old", ItemRef("D1", "O1"), old), now = 1)
        recents.opened(oneDriveFile("b", "OneDrive › Notes", ItemRef("D1", "N1"), notes), now = 2)
        recents.opened(oneDriveFile("r", "OneDrive", ItemRef("D1", "ROOT"), listOf(FolderStep.ROOT)), now = 3)
        recents.opened(phoneFile("primary:Download/a.md"), now = 4)

        recents.forgetFoldersWithin(notes.map { it.key })
        assertEquals(listOf("Download", "OneDrive"), recents.folders.map { it.name })
    }
}
