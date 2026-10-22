package com.rkeelan.rune

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.rkeelan.rune.documents.DocumentFile
import java.util.Locale

/**
 * Commands for validating the dev flavour over adb, sent as an explicit broadcast with the command in `cmd` and its arguments in
 * further extras:
 *
 * ```
 * adb shell am broadcast -p com.rkeelan.rune.dev -a com.rkeelan.rune.dev.DEBUG --es cmd dump
 * adb shell am broadcast -p com.rkeelan.rune.dev -a com.rkeelan.rune.dev.DEBUG --es cmd open --es path /sdcard/Download/rune-test/10mb.md
 * adb shell am broadcast -p com.rkeelan.rune.dev -a com.rkeelan.rune.dev.DEBUG --es cmd cursor --el offset 1234
 * adb shell am broadcast -p com.rkeelan.rune.dev -a com.rkeelan.rune.dev.DEBUG --es cmd type --es text "hello world"
 * adb shell am broadcast -p com.rkeelan.rune.dev -a com.rkeelan.rune.dev.DEBUG --es cmd flush
 * ```
 *
 * - `open`: opens `path` or `uri` at `offset` or `line`, as the launch extras do (see [launchFile]), and shows it once it is open.
 * - `cursor`: puts the cursor at byte `offset`, or at the start of zero-based `line` once the line index is complete. A line whose
 *   page is not yet read is asked for, and the reply says to send the command again.
 * - `type`: types `text` through the keyboard's connection, as a keyboard's commitText does.
 * - `flush`: writes to storage the journals of the open documents that have been edited, and waits for them.
 * - `dump`: the open documents, those restored from an earlier process's journals, the journals kept because they could not be
 *   replayed, the editor's version, selection, keyboard window, highlighting, and the text around the cursor, and the directories
 *   that hold journals, with each file in them and its size.
 *
 * The reply is the broadcast's result data, which `am broadcast` prints, and is also logged with tag `Rune`. A process in the
 * stopped state, after installation or `am force-stop`, receives no broadcasts until the app is launched. The app must be in the
 * foreground for `open` to show the editor.
 */
class DebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as RuneApplication
        val command = intent.getStringExtra("cmd")
        val reply =
            try {
                run(app, command, intent)
            } catch (e: Exception) {
                "error: ${e::class.java.simpleName}: ${e.message}"
            }
        for (line in reply.lines()) runeLog("debug $command: $line")
        resultData = reply
    }

    private fun run(app: RuneApplication, command: String?, intent: Intent): String = when (command) {
        "open" -> {
            val launch = launchFile(intent) ?: return "open needs a path or a uri"
            app.documents.open(DocumentFile.of(app, launch.key), launch.at) { document ->
                // The activity shows it: its launch path handles a file the extras name in the same way.
                app.startActivity(
                    Intent(app, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .putExtra(if (document.key.startsWith("content:")) "uri" else "path", document.key),
                )
            }
            "opening ${launch.key} at ${launch.at}"
        }

        "cursor" -> {
            val editor = app.editor ?: return "no editor is showing"
            val offset = intent.getLongExtra("offset", -1)
            val line = intent.getLongExtra("line", -1)
            when {
                offset >= 0 -> editor.moveCursorTo(offset)

                line >= 0 -> {
                    val tree = app.documents.open.firstOrNull { it.listener === editor }?.document?.tree ?: return "no document"
                    val count = tree.lineCount ?: return "lines are still being counted"
                    // Finding a line reads only the pages the cache holds, so its page may need asking for again once it is read.
                    val start = tree.knownLineStart(line.coerceIn(0, count - 1)) ?: return "the page that holds line $line is being read"
                    editor.moveCursorTo(start)
                }

                else -> return "cursor needs an offset or a line"
            }
            editor.describe()
        }

        "type" -> {
            val editor = app.editor ?: return "no editor is showing"
            editor.typeAsKeyboard(intent.getStringExtra("text") ?: return "type needs text")
            editor.describe()
        }

        "flush" -> {
            val edited = app.documents.open.filter { it.canUndo || it.canRedo }
            edited.forEach { it.document.journal?.flush() }
            "flushed ${edited.size} journals"
        }

        "dump" -> buildString {
            for (document in app.documents.open) {
                append("document ${document.name}: dirty=${document.dirty} changedOnDisk=${document.changedOnDisk} ")
                append("readsFile=${document.readsFile} fileChanged=${document.fileChanged} suspect=${document.suspect} ")
                append("save=${document.saveState} indexed=${"%.3f".format(Locale.ROOT, document.indexed)} lines=${document.lineCount} ")
                append("pages=${document.pages.residentPages}\n")
            }
            for (document in app.documents.restored) append("restored ${document.name}: key=${document.key} dirty=${document.dirty}\n")
            for (journal in app.documents.kept) append("kept ${journal.name}: key=${journal.key} dirty=${journal.dirty}\n")
            append("editor: ${app.editor?.describe() ?: "none"}\n")
            val journals = app.privateDir.listFiles().orEmpty().sortedBy { it.name }
            append("journals: ")
            append(
                journals.joinToString { directory ->
                    val files = directory.listFiles().orEmpty().sortedBy { it.name }
                    "${directory.name} (${files.joinToString { "${it.name} ${it.length()}" }})"
                },
            )
        }

        else -> "unknown command \"$command\"; the commands are open, cursor, type, flush, and dump"
    }
}
