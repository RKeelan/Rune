package com.rkeelan.rune.file

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader

class FileManager(private val context: Context) {

    companion object {
        private const val TAG = "RuneFile"
        const val MIME_TYPE_MARKDOWN = "text/markdown"
        const val MIME_TYPE_TEXT = "text/plain"

        val SUPPORTED_MIME_TYPES = arrayOf(
            MIME_TYPE_MARKDOWN,
            MIME_TYPE_TEXT,
            "text/x-markdown",
            "application/octet-stream" // For .mdx files
        )
    }

    private fun getFileSize(uri: Uri): Long {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIndex >= 0) cursor.getLong(sizeIndex) else -1L
                } else -1L
            } ?: -1L
        } catch (e: Exception) {
            Log.w(TAG, "Could not get file size: ${e.message}")
            -1L
        }
    }

    suspend fun readFile(uri: Uri): Result<String> = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        Log.i(TAG, "readFile: START uri=$uri")

        // Get file size before reading
        val fileSize = getFileSize(uri)
        Log.i(TAG, "readFile: fileSize=${fileSize} bytes (${fileSize / 1024} KB)")

        try {
            val streamOpenTime = System.currentTimeMillis()
            context.contentResolver.openInputStream(uri)?.use { inputStream ->
                val streamOpenedTime = System.currentTimeMillis()
                Log.i(TAG, "readFile: stream opened in ${streamOpenedTime - streamOpenTime}ms")

                BufferedReader(InputStreamReader(inputStream)).use { reader ->
                    val readStartTime = System.currentTimeMillis()
                    val content = reader.readText()
                    val readEndTime = System.currentTimeMillis()

                    Log.i(TAG, "readFile: content read in ${readEndTime - readStartTime}ms, " +
                            "contentLength=${content.length} chars")
                    Log.i(TAG, "readFile: COMPLETE total=${readEndTime - startTime}ms")

                    Result.success(content)
                }
            } ?: run {
                Log.e(TAG, "readFile: FAILED - Could not open input stream")
                Result.failure(Exception("Could not open file"))
            }
        } catch (e: Exception) {
            val elapsed = System.currentTimeMillis() - startTime
            Log.e(TAG, "readFile: EXCEPTION after ${elapsed}ms - ${e.javaClass.simpleName}: ${e.message}")
            Log.e(TAG, "readFile: Stack trace", e)
            Result.failure(e)
        }
    }

    suspend fun writeFile(uri: Uri, content: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            context.contentResolver.openOutputStream(uri, "wt")?.use { outputStream ->
                outputStream.write(content.toByteArray())
                Result.success(Unit)
            } ?: Result.failure(Exception("Could not write to file"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun getFileName(uri: Uri): String {
        return try {
            val cursor = context.contentResolver.query(uri, null, null, null, null)
            cursor?.use {
                if (it.moveToFirst()) {
                    val displayNameIndex = it.getColumnIndex(
                        android.provider.OpenableColumns.DISPLAY_NAME
                    )
                    if (displayNameIndex >= 0) {
                        return it.getString(displayNameIndex)
                    }
                }
            }
            uri.lastPathSegment ?: "Unknown"
        } catch (e: Exception) {
            uri.lastPathSegment ?: "Unknown"
        }
    }

    fun takePersistablePermission(uri: Uri) {
        try {
            val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            context.contentResolver.takePersistableUriPermission(uri, takeFlags)
        } catch (e: SecurityException) {
            // Permission might not be persistable, ignore
        }
    }

    fun hasPermission(uri: Uri): Boolean {
        return try {
            val persistedPermissions = context.contentResolver.persistedUriPermissions
            persistedPermissions.any { it.uri == uri && it.isReadPermission }
        } catch (e: Exception) {
            false
        }
    }
}
