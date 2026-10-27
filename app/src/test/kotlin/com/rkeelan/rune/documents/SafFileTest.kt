package com.rkeelan.rune.documents

import android.content.ContentProvider
import android.content.ContentValues
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * A file from a provider that never answers an open, and refuses to open it for writing: what [SafFile] asks it, that it passes on
 * the cancellation signal, and what it makes of a refusal.
 */
@RunWith(RobolectricTestRunner::class)
class SafFileTest {
    private val uri = Uri.parse("content://$AUTHORITY/document/7")

    @Before
    fun setUp() {
        HangingProvider.entered = CountDownLatch(1)
        HangingProvider.queries.set(0)
        Robolectric.setupContentProvider(HangingProvider::class.java, AUTHORITY)
    }

    @Test
    fun `an open the provider never answers ends when it is cancelled, if the provider honours the signal`() {
        val file = SafFile(RuntimeEnvironment.getApplication(), uri)
        val signal = CancellationSignal()
        val thrown = AtomicReference<Throwable>()
        val opener = thread { runCatching { file.open(signal) }.onFailure(thrown::set) }
        assertTrue("the provider is asked", HangingProvider.entered.await(5, TimeUnit.SECONDS))

        signal.cancel()
        opener.join(5_000)
        assertFalse(opener.isAlive)
        assertTrue("${thrown.get()}", thrown.get() is OperationCanceledException)
    }

    @Test
    fun `a file's name is a stand-in until it is described, so that reading it never asks the provider`() {
        val file = SafFile(RuntimeEnvironment.getApplication(), uri)
        assertEquals("7", file.name)
        assertEquals(0, HangingProvider.queries.get())

        file.describe()
        assertEquals("Log.md", file.name)
        assertEquals(1, HangingProvider.queries.get())

        val known = SafFile(RuntimeEnvironment.getApplication(), uri, "Notes.md")
        assertEquals("the name it was last known by", "Notes.md", known.name)
        known.describe()
        assertEquals("Log.md", known.name)
    }

    @Test
    fun `a write refused for want of access leaves the file unchanged, and says so`() {
        val file = SafFile(RuntimeEnvironment.getApplication(), uri)
        val from = Files.createTempFile("saved", ".md").also { Files.writeString(it, "hello\n") }
        var written = false
        val progress =
            object : WriteProgress {
                override fun wrote(done: Long, total: Long) = Unit

                override fun written() {
                    written = true
                }
            }

        val thrown = assertThrows(FileUnchangedException::class.java) { file.write(from, CancellationSignal(), progress, recorded = null, overwrite = false) }
        assertTrue("${thrown.cause}", thrown.cause is SecurityException)
        assertFalse(written)
        Files.delete(from)
    }

    private companion object {
        const val AUTHORITY = "com.rkeelan.rune.test.hanging"
    }
}

/**
 * A provider that knows one file's name but never answers an open of it, until the open is cancelled, and refuses to open it for
 * writing. A read is opened through
 * [openTypedAssetFile], which, as a DocumentsProvider does, takes the cancellation signal; ContentProvider's own drops it.
 */
class HangingProvider : ContentProvider() {
    override fun onCreate() = true

    override fun openTypedAssetFile(uri: Uri, mimeTypeFilter: String, opts: Bundle?, signal: CancellationSignal?): AssetFileDescriptor {
        val cancelled = CountDownLatch(1)
        signal?.setOnCancelListener { cancelled.countDown() }
        entered.countDown()
        cancelled.await(10, TimeUnit.SECONDS)
        throw OperationCanceledException()
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        queries.incrementAndGet()
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME)
        return MatrixCursor(columns).apply { addRow(columns.map { if (it == OpenableColumns.DISPLAY_NAME) "Log.md" else null }) }
    }

    /** Refuses to open the file for writing, as Android does once Rune's grant has lapsed. */
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = throw SecurityException("Permission Denial: writing $uri")

    override fun getType(uri: Uri) = "text/markdown"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    companion object {
        @Volatile
        var entered = CountDownLatch(1)
        val queries = AtomicInteger()
    }
}
