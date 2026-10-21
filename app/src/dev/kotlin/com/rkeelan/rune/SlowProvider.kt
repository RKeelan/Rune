package com.rkeelan.rune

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
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A document provider that is slow to answer an open, or never answers it, for trying Rune's Cancel on Home without a provider
 * that misbehaves for real. It runs in a process of its own, so that an open reaches it through Binder as one reaching another
 * app's provider does. Open one of its files with the debug receiver's `open` command:
 *
 * ```
 * adb shell am broadcast -p com.rkeelan.rune.dev -a com.rkeelan.rune.dev.DEBUG --es cmd open --es uri content://com.rkeelan.rune.dev.slow/hang/Log.md
 * ```
 *
 * - `hang/<name>`: never answers, and ignores the cancellation signal, as a provider restarting after Android killed it for not
 *   responding can.
 * - `honour/<name>`: never answers until the open is cancelled, and then gives up.
 * - `wait/<seconds>/<name>`: answers after that many seconds with a short Markdown file, as a provider downloading a file does.
 */
class SlowProvider : ContentProvider() {
    override fun onCreate() = true

    // A read is opened through this, which takes the cancellation signal as a DocumentsProvider's does.
    override fun openTypedAssetFile(uri: Uri, mimeTypeFilter: String, opts: Bundle?, signal: CancellationSignal?): AssetFileDescriptor =
        AssetFileDescriptor(open(uri, signal), 0, AssetFileDescriptor.UNKNOWN_LENGTH)

    override fun openFile(uri: Uri, mode: String, signal: CancellationSignal?): ParcelFileDescriptor = open(uri, signal)

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = open(uri, null)

    private fun open(uri: Uri, signal: CancellationSignal?): ParcelFileDescriptor {
        val segments = uri.pathSegments
        when (segments.firstOrNull()) {
            "hang" -> CountDownLatch(1).await()

            "honour" -> {
                val cancelled = CountDownLatch(1)
                signal?.setOnCancelListener { cancelled.countDown() }
                cancelled.await()
                throw OperationCanceledException()
            }

            "wait" -> {
                val seconds = segments.getOrNull(1)?.toLongOrNull() ?: throw FileNotFoundException("No wait in $uri")
                val cancelled = CountDownLatch(1)
                signal?.setOnCancelListener { cancelled.countDown() }
                if (cancelled.await(seconds, TimeUnit.SECONDS)) throw OperationCanceledException()
            }

            else -> throw FileNotFoundException("No such file as $uri")
        }
        return ParcelFileDescriptor.open(served(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    /** The file a slow open answers with, written on first use. */
    private fun served(uri: Uri): File {
        val file = File(context!!.cacheDir, "slow-${uri.lastPathSegment}")
        if (!file.exists()) file.writeText("# ${uri.lastPathSegment}\n\nServed by the slow provider after ${uri.pathSegments.getOrNull(1)} seconds.\n")
        return file
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME)
        val file = served(uri)
        val values =
            columns.map {
                when (it) {
                    OpenableColumns.DISPLAY_NAME -> uri.lastPathSegment
                    DocumentsContract.Document.COLUMN_SIZE -> file.length()
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED -> file.lastModified()
                    else -> null
                }
            }
        return MatrixCursor(columns).apply { addRow(values) }
    }

    override fun getType(uri: Uri) = "text/markdown"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
