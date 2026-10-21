# Rune design

Rune is an Android text editor for the maintainer's phone, a Pixel 10 Pro XL. It edits Markdown and MDX above all, but it opens any text file, and it opens files of any size: a 1.2 MB log kept in OneDrive is an ordinary case, and a multi-gigabyte log is one it has to handle. It is written in Kotlin, with a custom Android View for the text and Jetpack Compose for everything around it. An SSH client, with terminals alongside documents as in VS Code, is to come later, and the design leaves room for it.

## Goals

* Any file opens, whatever its size, and shows its text in the first frame of the editor. The file is never read whole into memory, and nothing the app does on the main thread grows with the size of the file.
* Typing works as it does in any Android text field. Gboard's spacebar swipe, glide typing, autocorrect, and voice input behave normally, since an editor that breaks them is one the maintainer stops using.
* Every keystroke and every scroll frame answers within a frame or two (see Speed requirements).
* Work is never lost. Unsaved edits survive the app being killed in the background, and come back as they were when it is next opened.
* The app never writes to a file behind the maintainer's back. Most files live in OneDrive, which syncs whatever is written, so a write happens only when asked for.
* Screens appear whole. A new screen replaces the old one in a single frame, with no transitions, and nothing on a screen reflows as its state changes.
* The controls used while editing sit at the bottom of the screen, within reach of the thumb on a large phone.

## Anti-features

* No whole-document parse. Highlighting is line by line and approximate, and anything that needs a full Markdown parser parses only the blocks on screen, because a parse that builds a tree of the whole document cannot keep up with a multi-gigabyte one (see Highlighting).
* No transitions, sliding sheets, or dialogs. A confirmation that is needed appears in place of the control that asked for it.
* No autosave to the file itself. Unsaved work is kept in the app's own storage instead (see Undo, recovery, and the journal).
* No store listing. Builds are installed with adb, as Meals' are.

## Later

* An SSH client: terminals, and documents opened over SFTP, as peers in one workspace (see SSH and terminals).
* A rendered, WYSIWYG view of Markdown, which can be edited as well as read (see Rendered Markdown).
* Replace, as distinct from search.

## Screens

The app is a stack of screens, each replacing the one before in a single frame. Back closes the top screen.

* Home is the first screen, and the bottom of the stack. It lists open documents above recent files, most recent first, each with its name, its folder or provider ("OneDrive"), and whether it has unsaved edits, edits to check (see Undo, recovery, and the journal), or is being saved. Tapping one opens it. Below the list, within thumb reach, are Open, which starts the system file picker, and New, which starts the system's create-document picker.
* A file that takes more than a second to open shows how long it has taken, as "Opening… 14 s", with Cancel, in place of Open and New, where the thumb already is. Until then the line under Home's title says "Opening…". An ordinary open takes well under a second, so the row never flashes in place of the buttons. The open documents and recent files stay tappable meanwhile, and open alongside the slow one. Cancel stops waiting, and the line under the title says how long the open had waited; a file that fails to open is named there, with the reason.
* The editor shows one document. Back from it returns to Home, including when the file was opened from another app, such as OneDrive's "Open in another app": the stack is built as Home with the editor above it, so the back gesture goes Home rather than closing the app.
* Back never asks about unsaved edits, and never closes the document. It stays open, with its unsaved edits kept in the journal and its undo history intact, and Home marks it as having unsaved edits.
* A document is closed by swiping it away on Home, with an Undo snackbar. Closing deletes its journal, its undo history, and the private copies opening and saving made (see Saving and Undo, recovery, and the journal), which for a large file free as much space as the file takes. Closing a document with unsaved edits discards them, which is why it is a swipe that Undo can take back rather than a side effect of leaving the editor. Opening the file again while Undo is offered brings the document back too.
* A document being saved says "Saving…" in place of whether it has unsaved edits, and cannot be swiped away until the save completes, fails, or is cancelled, since closing it would delete the journal and the private copies that hold the edits the save is writing (see Saving). A swipe leaves it where it is, and the line under the title says to open it and cancel the save, which is how a document whose save is stuck on its provider is closed.
* When Android kills Rune in the background, the documents it had open that had been edited come back on Home as open documents, after those opened since and in the order of the recent files, with their journals holding their edits and undo history (see Undo, recovery, and the journal). A document never edited has nothing to lose, and comes back only as a recent file. A restored document holds no file: its file is opened, and its journal replayed, only when it is tapped, so that starting the app asks no provider anything. If the editor was showing a document, returning to Rune opens that one at once and shows it over Home once its first screen is read, as a file opened from another app is shown.
* A restored document whose file cannot be opened stays listed, with its journal, and the line under the title says why. A temporary grant from another app's "Open in another app" lapses when Rune's process dies, and a persistable grant can be revoked; either way Home says to open the file again from its app or with Open, which replays the journal if the file comes back under the same URI. A file deleted or moved says what its provider said, and a provider that never answers shows "Opening… 14 s" with Cancel, as for any open. Only closing a document discards its edits.
* A journal that could not be replayed (see Undo, recovery, and the journal) is listed after the restored documents, by the name of its file, with "Edits not put back" below it. Tapping it opens the text recovered from it as a document. Swiping it away discards the journal, with the recovered text and any edits made to it, and a snackbar offers Undo, as for closing a document. Nothing else deletes a kept journal.
* Settings opens from Home's overflow menu.

Open and New start the system's pickers, which reach OneDrive through its document provider, and on the phone that route fails. A folder or file created in OneDrive from another device appears neither in the system picker nor in OneDrive's own app, even after a refresh, though QuickEdit+, an editor with a picker of its own, lists both. Creating a file in OneDrive through New fails too. And a 1.2 MB log in OneDrive never opens through Open: while the picker lists its folder, Android kills OneDrive's process for not responding, and Rune's `openFileDescriptor` call then goes to the restarted provider and never returns. Rune will therefore have a file picker of its own, as QuickEdit+ has, and its problems with OneDrive are left to that picker rather than worked around in the system's.

## Editing

* Opening a file does not open the keyboard. Reading is the common case, especially for a large log, and the keyboard would hide half of it. Tapping the text places the cursor there and opens the keyboard. A long press selects a word, with handles and the floating Cut, Copy, Paste, and Select all toolbar Android shows for any text field.
* The bottom bar holds Undo, Redo, Copy, Paste, Search, Save, and an overflow menu, as icons rather than labelled buttons. It sits at the bottom of the screen while the keyboard is down and rides just above it while it is up. Its buttons never take focus, so tapping one never closes the keyboard or ends what the keyboard is composing.
* Copy and Paste are on the bar as well as the floating toolbar, because the floating toolbar needs a long press to appear and sits wherever the selection is, often under the thumb. The bar's seven 48 dp buttons take 336 dp of the phone's width, about 443 dp at its default display size (1,080 px at 390 dpi).
* Save is enabled while the document has unsaved edits. Saving a file that has changed on disk since it was opened says so in place of the bar, with Overwrite and Cancel, rather than in a dialog, and saving a document whose edits were put back on a changed file asks first in the same way, with Save anyway and Cancel (see Undo, recovery, and the journal). A save that takes more than a second shows how long it has taken and how far it has got in place of the bar, with Cancel (see Saving).
* Edits are acted on at once and undone afterwards. Nothing asks for confirmation that Undo could take back.
* Undo and Redo step through the document's versions. Typing is grouped into one undo step per word, so that Undo takes back what a person thinks of as one change. Grouping by time alone does not work: merging edits less than 2 seconds apart made a sentence typed without stopping into one step. Undo history lasts until the document is closed, across any number of saves (see Saving).
* A step is a word and the whitespace typed after it, so "hello world" typed without stopping is undone as "world" and then "hello ". Backspacing groups the same way, in the order the bytes are deleted. A pause of a second, typing somewhere other than where the last edit left the cursor, moving the cursor, a deletion after typing, replacing a selection, and Undo or Redo each start a new step. Typing where a deletion just happened continues its step, so that an autocorrection, which Gboard sends as a deletion of the word and then an insertion of its correction, is undone in one step.
* The keyboard opening shortens the view of the text but does not move it: the top line stays where it was, unless the cursor would then be hidden behind the keyboard, in which case the text scrolls just far enough to show it.

## Storage

Opening a file must not read it, since reading 4 GB takes seconds and 4 GB does not fit in an app's memory. Every structure below is therefore sized by the edits made and the part of the file on screen, never by the file.

### Reading the file

* A file is read through a `ByteSource`: an interface that reports a length and reads a range of bytes at a given offset. Local files, files from other apps through the Storage Access Framework, and later files over SFTP each implement it. Nothing above it knows where the bytes come from.
* A local or SAF file is opened as a file descriptor, and read with positional reads (`FileChannel.read(buffer, position)`), which neither move a shared file pointer nor need the reads in order.
* A SAF file's descriptor comes from its app's document provider, which can take any time to answer, or never answer at all: a provider downloading a large file from the cloud is slow, and one restarting after Android killed it for not responding may never return (see Screens). Each open therefore runs on a thread of its own, and passes the provider a `CancellationSignal`, which Cancel on Home triggers. A provider may ignore the signal, and a call into another process cannot be abandoned by the caller, so Cancel does not wait for the call: it forgets the open, and a descriptor that arrives afterwards is closed unread. An open is never timed out, since Rune cannot tell a provider that is slow from one that is stuck.
* Nothing asks a provider anything on the main thread. A file's name, which only its provider knows, is asked for on the thread that opens it, and until then the file goes by the last segment of its URI.
* Reads go through a cache of fixed pages, 64 KB each and 64 of them, so 4 MB, evicted least recently used. The editor reads a page only through the cache. That is enough to fling through a 2.2 GB file, and to scroll to its end, at about 40 MB of memory in all (PSS, on the emulator); its first frame takes about 22 MB. On the phone the app takes about 93 MB once a file is open, whatever its size, and about 95 MB after scrolling through it, not counting garbage the highlighter leaves until the collector reclaims it (see Highlighting). About 70 MB of that is graphics buffers, and about 15 MB the Java and native heaps.
* Pages are read on a background thread, never the main thread. The view asks for the pages around what it shows, a screen above and below as well, and draws with what the cache holds. A page that arrives late is drawn in the next frame. Reading pages on the main thread caused no dropped frames on the emulator, but the phone's storage and OneDrive's provider have not been measured, and a read that stalls on the main thread drops frames.
* Reads that pass over the whole file, the line index's scan, saving, and the highlighter's thread, keep none of the pages they read among those 64, so that they do not evict the pages around the screen.
* No lock is held while a provider or storage is read, so a read stuck in a provider that has stopped answering holds up nothing but itself. Copying the file on opening and finishing a save each replace the source the cache reads with one that holds the same bytes, byte for byte (see Undo, recovery, and the journal, and Saving), and neither waits for reads of the old source in flight: they go on reading it, and one that fails is read again from the new source.
* Closing a source never waits for its reads either. Closing a `FileChannel` waits for every thread blocked in a read of it, and a thread stuck in a provider may never leave, so a source closed while reads of it are in flight stays open until the last of them returns, and the app logs that it left it open. For the same reason no thread that may be reading a file is interrupted, not even when its document closes: interrupting a thread blocked in a read of a `FileChannel` closes the channel on the interrupting thread. A read that never returns leaks its file descriptor until the process ends, rather than leaving a thread, such as the main thread finishing a save, waiting for good to close it.
* The file is not memory-mapped. A mapped file that another process truncates raises SIGBUS when a page beyond the new end is touched, which kills the app, and OneDrive's sync rewrites files whenever a newer version arrives. A positional read of a truncated file raises an exception instead, which can be caught. Positional reads also work alike on a local file, a SAF file descriptor, and an SFTP handle, where mapping works only on the first.
* A failed read is caught where the `ByteSource` is read, and treated as the file having changed on disk, by the same path as a changed size or last-modified time: the view stops reading the file, keeps drawing what the cache holds, and says the file has changed (see Undo, recovery, and the journal).

The system file picker's descriptor for a local file supports positional reads; a 500 MB file opened through it reads like any local one. Some document providers answer `openFileDescriptor` with a pipe rather than a seekable file, especially for files that live in the cloud.

### The piece tree

The document is a piece tree, the structure VS Code uses for its text buffer: a piece table held in a balanced tree.

* There are two buffers. The original is the file, read through its `ByteSource` and never changed. The add buffer holds every byte typed or pasted, appended in order and never changed once written.
* The document is a sequence of pieces, each naming a buffer and a range of bytes in it. Typing appends to the add buffer and inserts a piece, splitting the piece the cursor was in; deleting shortens or removes pieces. No edit copies the file's bytes.
* The pieces are the leaves of a balanced tree, and each node records the total bytes and the total line breaks beneath it. Finding the piece that holds a byte offset, or the start of a line, walks down the tree in O(log n) steps for n pieces.
* The tree is persistent: an edit copies the nodes on the path from the root to the leaf it changes and shares everything else with the version before. Each version is immutable, which gives three things. Undo and redo are a step from one version to another. Background work—indexing lines, highlighting, searching, saving—reads a version of its own while editing carries on, without locks. And a version holds a consistent document for as long as it is held, whatever the editor does meanwhile.
* All offsets are bytes, held in a `Long`. A file of more than 2 GB has offsets beyond an `Int`, so nothing in the buffer uses one.

### The line index

Line numbers come from counting line breaks, and counting them in a 4 GB file reads all 4 GB.

* A background thread reads the original from the start and counts the line breaks in each 64 KB page, publishing the counts as it goes. It reads through the original's current `ByteSource`, so a scan that a save overtakes reads the same bytes from where the save moved them (see Saving). Finding the start of a line finds the page its line break falls in from the counts, and scans at most two pages, however long the lines. The counts take 8 bytes a page, 256 KB for a 2 GB file.
* A piece of the original takes its count of line breaks from the page counts, scanning only the partial pages at its ends.
* The first screen does not wait for the index. It shows the start of the file, which needs only the first page.
* Until the index is complete, the number of lines is unknown. The gutter shows line numbers for the part of the file indexed so far, and nothing below it.
* Edits keep the index current at no extra cost: an inserted piece counts its own line breaks as it is made.
* The scrollbar measures the position by bytes, the byte offset of the top line over the document's length, both before the index is complete and after it. A position by lines would need the index, and neither measure gives the true height, which with soft wrap depends on laying out every line. Dragging the scrollbar's thumb jumps to a byte offset and starts drawing at the line that holds it. Positions from the scrollbar are worked out in `Double` or `Long` arithmetic, because a fraction in single-precision `Float` cannot name every line of a 36-million-line file.

The scan reads 200 to 370 MB a second in a release build on the emulator, so a 2.2 GB file takes 6 to 8 seconds. On the phone it reads about 700 MB a second from the page cache, so a 2.2 GB file takes about 3.1 seconds, or 3.3 with the highlighter's idle pass running beside it (see Highlighting). Its speed reading from the phone's storage has not been measured. That matters only for going to a line number far into the file before the scan reaches it.

### Text and line endings

* Text is UTF-8. Only what is drawn, what the keyboard is shown (see The keyboard window), and what search matches is decoded, a line at a time.
* A line break is LF, and CR LF counts as one break. Both are kept as they are: the bytes of the original are never rewritten, so a file with CR LF endings is saved with them. A new line typed in a document takes the ending of the document's first line break.
* A file starting with a UTF-8 byte order mark keeps it, and the mark is not shown.
* A line longer than 8 KB is drawn in segments of 8 KB, each laid out and wrapped as if it were a line of its own, and broken at a character boundary. A minified JSON file or a log of base64 can hold a line of hundreds of megabytes, which no text layout handles; a 20 MB line drawn in segments flings smoothly.

### Undo, recovery, and the journal

Android kills an app in the background when it wants the memory, and an editor that loses unsaved work when that happens cannot be trusted. Autosaving to the file would avoid that, but most of the maintainer's files are in OneDrive, which syncs every write, so a half-finished edit would reach every device. Rune keeps unsaved work in its own storage instead.

* Each open document that has been edited has a journal in the app's private files directory, in a directory named by a hash of the file's URI, so that opening the file again finds it. The journal holds the add buffer, appended to as it grows, and a log of edits, each a position, the length deleted, and the range of the add buffer inserted. Replaying the log over the original gives the document's current version, and every version before it. A document never edited writes nothing, and leaves no journal behind.
* The journal records the original's identity: its URI, its size, and its last-modified time. Its first record holds the identity the document was opened with, so that the head of the log alone tells which file a journal belongs to.
* When the app starts, a background thread reads the head of each journal an earlier process left, so that Home lists their documents (see Screens), and then reads each log through to tell whether the document has unsaved edits, by numbering versions as the document does, without replaying the edits. The activity waits for the heads, at most 20 ms, so that Home's first frame lists the documents; on the emulator they are read before the activity starts, and the activity never waits. Until a log has been read, Home says its document has unsaved edits.
* It is written on a background thread, and flushed to disk once typing has paused for a second and when the app goes to the background, so the app being killed loses at most the edits since the last pause.
* Opening a document that has a journal replays it, so the document comes back as it was, with its undo history. It opens at the start of the file, as any file does, since the journal does not record where the editor was.
* The journal is kept until the document is closed, so that undo history survives saving. It records each save, so that replaying it rebuilds the originals that saving leaves behind, and each copy to the file that stopped part way, after which no version counts as saved (see Saving).
* The log records Undo and Redo as well as edits, and marks each edit that starts an undo step, so that replaying it rebuilds the undo history exactly, whatever the times between edits were.
* The log and the add buffer are append-only files. Each record in the log carries its length and a CRC-32, and a flush forces the add buffer to storage before the records that refer to it, so a crash part way through a flush loses at most the records it was writing. Replay stops at the first record that is cut short, fails its checksum, or names add-buffer bytes that are missing, and the log carries on from there.
* Work on a file's journal directory runs in the order it was asked for: first, when the app starts, removing the directories an earlier process left without a journal to recover, and then reading the journals it left; then each open's search for a journal and each close's deletion of one, a restored document's included. Opening a file just closed therefore waits for its journal to be deleted rather than replaying it, and two opens of one file, the first of them cancelled, never replay its journal at once.
* A journal is deleted only when its document is closed. Starting the app, an open that fails or is cancelled, and a restored document left unopened for any length of time leave it as it is.
* An open cancelled after it has looked for a journal closes the document without flushing the journal or deleting it, so the file's next open replays a journal it found, and a file that had none is left with none.

Replaying a journal needs the original's bytes to be the ones the journal was made against. Once a document has been saved, or once the copy that opening makes of its file (below) is complete, the original is a file in Rune's private storage, which nothing else changes, so replaying its journal does not read the file the document came from: the newest original is Rune's own file, and each earlier original is rebuilt from it and the archive (see Saving).

A journal made before the first save of a file that has not been copied is the exception. The original is then the file itself, which another device can change in OneDrive while Rune is killed, and the journal's pieces of the original point at bytes that may no longer be there: the typed text survives in the add buffer, but where it went may not. Rune handles this by size.

* A file up to 64 MB is copied into Rune's private storage once it is open, and the copy becomes the original. Its journal then never depends on the file, at the cost of the copy's time and storage, which are small at that size. The copy is deleted with the journal when the document is closed, or once the journal records the first save, whose file replaces it as the original.
* Above that size, or before the copy is complete, Rune compares the size and last-modified time the journal recorded with the file's before replaying a journal that records neither a copy nor a save. If they match, it replays the journal as usual. If they differ, it replays the journal onto the file as it now is, and the document is suspect, so that its edits are checked before it is saved (below).
* Where the journal cannot be replayed at all, such as when the file has become shorter than a piece of it needs, Rune offers the inserted text alone, taken from the add buffer.

Replaying onto a changed file puts each edit back at the offset it was made at, which is where it was meant to be only if nothing before it in the file changed. A document whose edits were put back this way is suspect until they are checked or it is saved.

* The journal records the file's size and last-modified time as they now are, which later replays compare with instead of those it recorded before. A file that changes again before a save has every edit replayed onto it as it then is. A copy made on opening, after the edits are put back, is of the file they were put back on, and replaying reads it as it reads any copy.
* The journal records when the edits are checked, and saving ends suspicion as it records the save, so that a suspect document stays suspect after the app is killed until one of them happens. Home says "Edits to check" for it in place of "Unsaved edits", for a restored document as well, from its journal; a change to the file since the journal was last written is found only when the document is opened.
* The line under the name says "Edits put back on a changed file", and Save asks first, in place of the bar: "Edits put back on a changed file", with Cancel and Save anyway.
* Check edits, in the overflow menu while the document is suspect, puts a bar in place of the editor bar: "Change 3 of 12", previous and next, and Done. Each change is a run of inserted text, which it selects, or a place where text of the file was deleted, where it puts the cursor; a deletion beside inserted text is one change with it. Back leaves the bar, and Done counts the edits checked.
* The changes are found from the piece tree alone, without reading the document. A piece of the add buffer is inserted text, and since each byte of the file appears at most once in a version, and in order, a piece of the file that starts beyond where the one before it ended follows a deletion. Finding them takes time in proportion to the pieces, which grow in number with the edits, not with the file, so a 4 GB file with a dozen edits has a few dozen. They are found again only when the version changes.
* An edit that does not fit the file as it now is, such as one beyond its new end, cannot be put back at all. The journal is kept, as any that cannot be replayed is, and Home says so and lists it.

A journal that cannot be replayed in full is never deleted. It is kept beside the journals under another name, where nothing deletes it but discarding it on Home (see Screens).

The text a kept journal holds is recovered from its log and add buffer alone, without the file or any of the journal's originals.

* Rune replays the log's edits, undos, and redos over a stand-in for the original, of the size the journal last recorded for the file, which is never read, since an edit needs only offsets. It leaves the saves out: each makes the file it wrote the original, which would move the text typed before it out of the add buffer and into a file that may be gone, and a save changes no offset.
* The pieces of the last version that come from the add buffer are the typed text that survives, and the rest is the file as the journal last read it. A log cut short is read as replaying it reads it, and an edit that does not fit the version before it, which only damage could make, ends the replay there.
* The first time a kept journal is opened, Rune writes its text to a file in the journal's directory named for the type of the file the journal was for: `recovered.` and that file's extension, in lower case, or `recovered.txt` if it has none, or one that is long or holds anything but letters and digits. The name stays as first written, whatever the file is called later. The kept journal itself is left as it was.
* A Markdown or MDX file's text has a heading for each run of typed text, giving its byte offset in the last version, and the run in a code fence longer than any run of backticks it holds. Any other file's has a line before each run, such as `--- At byte 14 of 1,234,567 ---`, whose dashes outnumber any run of dashes in the text, so that no line of the text can be taken for one. Either way, a run that does not end a line is ended with a newline, and what the text is, and whether later edits are missing, is said at the top, before the first run.
* The recovered text opens as an ordinary document, so it can be read, copied from, and edited, and its highlighting and font follow its own name, as any file's do. Its edits go in a journal of its own, in a directory named by its path, as any document's do, so they never touch the kept journal. It is not a recent file, and Home lists it as its kept journal, whose row says when it has unsaved edits or is being saved. While it is being saved, the kept journal cannot be swiped away, as a document being saved cannot.

The copy never delays the editor's first frame. Copying 64 MB takes 0.2 to 0.3 seconds on the emulator, more than the frame's whole budget (see Speed requirements), and has not been timed on the phone. The file opens as any file does, and the copy starts once its document is listed, on a thread of its own, keeping none of the pages it reads, as saving does.

* Until the copy is complete, the document reads the file, and its journal records edits against it. Once the copy is written and forced to storage, Rune asks for the file's size and last-modified time again, and if they are still those it opened the file with, makes the copy the original and records it in the journal. The copy holds the bytes every edit so far was made against, so replaying the journal reads the copy from the start, the edits recorded before it included, and the pages already read stay valid.
* If Android kills Rune before the journal records the copy, the journal depends on the file, as a large file's does, and replaying it deletes the unrecorded copy. A local file is usually copied before the journal is first written, a second after typing pauses.
* Saving and closing the document cancel a copy not yet complete, which then deletes what it wrote and is never recorded. A save's own file becomes the original, as the copy would have; a save cancelled before it writes that file leaves the document reading the file until it is next opened. A copy waiting on a slow provider therefore holds up neither, and only lengthens the time its journal depends on the file. Cancel on Home is for the open alone, which is complete before the copy starts.
* Each copy has a file name of its own, so that a copy abandoned part way, whose thread may still be waiting on a provider, deletes only what it wrote, even once the file has been opened again.
* The copy needs free space for itself and for a save after it, since a save writes its own file while the copy is still the original. Without that space the copy is skipped, and the document goes on reading the file, as one too large to copy does.
* A read of the file that fails during the copy, or a size or last-modified time that differs once it is written, discards the copy, and the file is treated as changed on disk: Rune stops reading it (see Reading the file).

The check after the copy catches a change to the file between its opening and the end of the copy that alters its size or last-modified time, as writing to it does, and as a sync that replaces it does. It cannot catch a change that leaves both as they were, such as a rewrite of the same length within the resolution of the last-modified time, nor one through a provider that reports a time other than the change's. A provider that reports neither leaves nothing to compare. Such a change can leave the copy holding new bytes among the old, as it can the pages the document reads from the file.

Once a document reads a file of Rune's own, its copy or what a save wrote, a change to the file, found when its journal is replayed or when Rune returns to the foreground, stops nothing: the line under the name says "Changed on disk since opened", the text stays as it was, and the next save asks before overwriting the change (see Saving).

### Saving

* Before saving, Rune compares the file's size and last-modified time with those recorded when it was opened or last saved, and if either differs, says the file has changed and asks whether to overwrite it (see Editing).
* Saving writes the document's pieces in order to a new file in the app's private files directory, reading the original through the page cache. It cannot write them straight to the file, because the pieces still read from it, and overwriting the start of the file would change bytes that later pieces have yet to copy. The new file lives beside the journal rather than in the cache directory, which Android may clear while the app is in the background.
* The new file becomes the document's original, as a single piece, so the editor no longer reads the destination, if it still did, and a change made to the destination elsewhere is shown under the document's name, as for a copy (see Undo, recovery, and the journal), and found again by the next save's comparison. Rune then copies the new file to the destination, opened for writing with truncation (mode `"wt"`; on some providers plain `"w"` does not truncate, leaving the end of a longer old file in place).
* A save runs in the background, and editing carries on during it, against the new original. For its first second the bar stays, with Save disabled and "Saving…" in the line under the name, as Home does before it offers to cancel an open, so that an ordinary save never flashes the bar. After that, how long the save has taken and how far it has got replace the bar, as "Saving… 14 s", with Cancel. Writing the new file runs at about 180 MB a second on the emulator, so a 2.2 GB file takes 12 seconds.

Saving keeps undo working. Call the original before the save O and the new file T. Older versions of the document still read their pieces of O, which saving is about to overwrite, or after the first save to delete. But every byte of O that the current version still holds is now in T, at an offset the current version's pieces give, and each byte of O appears in the current version at most once, since pasted text goes through the add buffer. The only bytes of O that older versions need and that exist nowhere else are the ranges deleted since O became the original.

* Before overwriting the destination, Rune appends those deleted ranges to an archive file beside the journal.
* It then replaces O's `ByteSource` with a virtual one, which maps each range of O to its place in T or in the archive and reads it from there. Older versions are untouched and keep reading O, so undo survives saving for a file of any size.
* Each save does the same to the original before it, so a version from several saves ago reads through a chain of virtual originals, one mapping lookup per save. Only the newest original is a whole copy of the file; each earlier one costs only its archive.
* An archive holds the bytes deleted, usually kilobytes. The original and the archives are deleted with the journal when the document is closed.
* Edits made while the new file is being written are kept. When it is done, the current version's pieces are moved onto it wherever they hold bytes the saved version held, and adjacent pieces that continue each other are joined, so a document not edited during the save becomes a single piece.
* The journal records the save, and is flushed, before the new file is copied to the destination. Replaying a journal that does not record the save would, for a file not copied on opening, read the destination as the original after it had been overwritten. For the same reason, the file a previous save wrote is deleted only once the journal records the save that replaced it.
* Saving needs free space for T and the archive. Rune checks first, and says so if there is not enough.

A file's provider can stop answering a save as it can an open (see Reading the file). Saving passes the provider a `CancellationSignal`, which Cancel triggers, when it asks for the file's size and last-modified time and when it opens the file for writing (`openFileDescriptor` in mode `"wt"`). Cancel does not wait for the provider: the bar returns at once, and the line under the name says what became of the file, which depends on how far the save had got.

* Until Rune asks to open the file for writing, the file is unchanged: "Save cancelled after 14 s; Log.md is unchanged". A new file the save was still writing is deleted; one it had finished is already the document's original, and stays so.
* Once Rune has asked to open the file, the file may be empty or hold part of the document, since opening it truncates it, and a provider can truncate it and then stop answering: "Save cancelled after 14 s; Log.md may be incomplete". Nothing is lost, since the new file is already the original. The document counts as unsaved in every version, the one last saved included, until a save finishes, and the journal records this. Otherwise undoing to the version last saved would show no unsaved edits, and closing the document would delete the only complete copy. The next save overwrites the file without comparing its size and last-modified time, which Rune's own partial write has changed. A copy that fails with an error leaves the file and the document the same way.
* Once the file is closed, the save is complete. Cancel while Rune asks for the file's new size and last-modified time leaves them unknown, and the next save does not compare them.

Each open document checks its file's size and last-modified time, saves, and is finally closed on a thread of its own, in that order, so a provider that stops answering holds up only its own document's work on its file, and Cancel keeps it from holding up even that for good.

* Cancel gives the document a new thread, since the old one may be waiting on the provider for good, and a call into another process cannot be abandoned. The old thread is shut down without an interrupt, which would close any file channel it was using, such as the original's or the journal's. If the provider answers it, it stops before its next call to the provider and its next write, and closes the file with an error (`closeWithError`), which tells a provider that gave a pipe that the write did not finish.
* Cancel waits for nothing the old thread holds. A cancelled save never writes to the archive again, so it cannot disturb a later save's. What it appended before Cancel is dropped by the next save, or by replaying the journal, which ends the archive where the last save it records ended it. Its new file is deleted on the document's new thread, and each save's new file is a file of its own, so deleting one that the old thread still writes is harmless.
* A document cannot be closed while it saves (see Screens). Until the save completes, the file may not hold the edits it is writing, and closing would delete the journal and the private copies that do. Closing is refused rather than put off until the save ends, because a save that then failed or was cancelled would leave the file unchanged or incomplete, with the edits deleted. A save stuck on its provider is cancelled first, which gives the document a new thread, so closing it then deletes the journal and the private copies without waiting for the provider.
* A provider that answers an abandoned call later can still change the file: an open for writing can truncate it then, and a write already inside the provider can land after a later save's. Rune cannot prevent this.

## Drawing and input

### The editor view

The text is one custom Android View, placed in the Compose screen with `AndroidView`. It draws only the visible lines and owns its own `InputConnection` to the keyboard. It is not a `TextField` or an `EditText`, both of which hold the whole document as one string.

A View suits this better than a Compose layout for three reasons. The pieces a text editor needs beyond drawing text are mature View APIs: the floating `ActionMode` toolbar for Cut, Copy, and Paste, the `Magnifier` shown while dragging a selection handle, and the `AccessibilityNodeProvider`, through which the visible lines become nodes that TalkBack can read. Text input is a View API in any case, since an `InputConnection` belongs to a View, and Compose's own text fields reach it through an adapter. And the terminal libraries Rune might use are Views, so a terminal and the editor can share the same approach to input, drawing, and the accessory keys.

* The view draws each line with a `StaticLayout`, cached by its text and its highlighting, for the visible lines and a margin around them. Scrolling by a line lays out at most the line coming into view.
* It draws its own cursor and selection handles, since the handles `TextView` draws are not available to other views.
* It handles a hardware keyboard's keys, including the arrows, Home, End, and Ctrl shortcuts, in `onKeyDown`.

### The keyboard window

An Android keyboard reads and edits the text through the `InputConnection`, and it addresses that text with `Int` offsets counted in UTF-16 characters from the start of the document. It also expects the document to be one contiguous string it can ask about: the text before the cursor, the text after it, the current selection, and the word being composed. A multi-gigabyte document fits neither expectation, so the keyboard is shown a window of the document instead.

* The window is about 2,000 characters either side of the cursor, decoded into a string the `InputConnection` holds. The keyboard sees it as the whole document, with the cursor at its position in the window. Gboard reads 600 characters either side of the cursor, through `getSurroundingText`, so the window holds more than it asks for.
* Each edit the keyboard makes is applied to the window's string and to the piece tree at once, mapping offsets in the window to bytes in the document.
* The view reports each change of selection with `updateSelection`, in window offsets. Gboard calls `requestCursorUpdates`, so the view supports `CursorAnchorInfo`, reporting the cursor's and the composing text's positions on screen.
* `EditorInfo.initialToolType` is set to the tool that tapped the text, finger or stylus, so that Gboard opens its handwriting mode only for a stylus.

Gboard 17.2.2 never composes in this field. Each key arrives as `commitText`, a suggestion as `replaceText` (new in API 34), an autocorrection as `deleteSurroundingText`, `commitCorrection`, and `commitText` in separate calls, Enter as `commitText("\n")`, a glided word as a single `commitText`, and backspace as `KEYCODE_DEL` key events.

* The window moves only once the keyboard has made no call for about 400 ms, or at once when the cursor leaves the window. To move it, Rune builds a new window around the cursor and calls `restartInput`, which makes the keyboard read the text afresh. Waiting for a composition to finish would protect nothing, since Gboard does not compose; a pause is what shows that the keyboard has finished a sequence of calls, such as an autocorrection.
* Typing never needs the window to move. It inserts at the cursor, which moves the cursor away from the window's start and leaves the text after it as it was. Only moving the cursor and deleting bring it toward an edge.
* Gboard's spacebar swipe moves the cursor about 40 characters a swipe, a character at a time through `setSelection`, across line breaks. A single swipe stops at the window's edge, and if the window moves during the swipe, Gboard abandons it without harm, and the next swipe carries on. With about 2,000 characters either side, the edge is about 50 swipes away, so in practice a swipe does not reach it.

The window is what makes typing behave normally. Gboard's spacebar swipe moves the cursor through the text it has been shown, glide typing and autocorrect replace the word before the cursor, and voice input inserts text and then revises it as recognition improves. Giving each line its own text field breaks all of these, because each field shows the keyboard a single line: the swipe stops at the end of the line, autocorrect cannot see the previous line, and deleting at the start of a line cannot join it to the one above.

### Soft wrap and scrolling

* Lines wrap at the width of the screen. Only the visible lines are laid out, and their layouts are cached, so wrapping costs nothing for the lines off screen.
* The scroll position is a logical line, the wrapped row within it, and a pixel offset within that row, never a pixel offset from the top of the document. A pixel offset from the top would need every line above laid out. Scrolling by a distance lays out lines from the anchor until the distance is covered.
* A fling decelerates as in any Android list. Dragging the scrollbar's thumb jumps by byte position (see The line index).
* Rotating the phone or changing the font size keeps the logical line at the top, and rewraps only what is visible.

## Highlighting

Highlighting is a lexer that reads one line at a time, and carries a small state from the end of one line to the start of the next: whether the line is inside a fenced code block (and its fence's character and length), in front matter, in a JSX or HTML block, or in none. Within a line it marks headings, emphasis, code spans, links, list markers, block quotes, and MDX's `import` and `export` lines, JSX tags, and `{expressions}`. It also records which lines start a block—paragraph, heading, list, quote, table, fence, front matter, JSX or HTML block—with the state at its start, not only colour spans, because rendering Markdown works block by block (see Rendered Markdown). A block ends where the next one starts. The state also carries what kind of line came before, paragraph, list item, quote, or table row, which decides whether a line continues that block or starts its own.

* The lexer reads UTF-8 bytes, not decoded text. Every byte Markdown's syntax uses is ASCII, and no byte of a multi-byte character is, so its spans are byte offsets within the line, which the view converts to char indices in the line it has decoded to draw.
* Only `.md`, `.mdx`, and `.markdown` files are highlighted, and MDX's constructs only in `.mdx`.
* The state at the first line start in each 64 KB page of the document is checkpointed, so highlighting a line needs the lexer to read from the start of the line's page: at most 64 KB before the line. Checkpoints are kept in the document's byte offsets and move with the bytes after an edit, so after edits a page can hold more than one, or none until lexing passes through it again.
* The visible lines and a margin of a screenful above and below them are highlighted on a background thread, against the version on screen. The view asks again when the version changes, when it jumps, and when it has scrolled half the margin, not on every frame. Results are posted to the main thread, where a result for a version no longer on screen is dropped, and only the lines whose spans changed are laid out again. The view draws a line plain until its highlighting arrives, which on an ordinary scroll is before the line is drawn at all. While idle, the same thread lexes on through the document without spans, laying down checkpoints, and reads the file around the page cache, as the line index's scan does.
* An edit invalidates the states after it. The lexer reads on from the edit until a line's state matches the state it had before the edit, and stops there, so typing a character re-lexes one line, while opening a code fence re-lexes until the fence is closed or the margin ends; the background pass settles the rest. This needs each change reported as its position, the bytes it removed, and the bytes it inserted. The document reports one for every edit, undo, and redo, an undo step's covering all the edits it grouped, and a save reports a new version with the same bytes. A change whose extent is not known, such as reloading the file, discards every checkpoint and starts again from the start of the file.
* Each open document has one highlighter, for as long as it is open. It hears of every change in one place, which follows the document from revision to revision, so that a change nothing reported at once is caught up before the highlighting is next read or asked for.
* Until the highlighting of a new version arrives, the view moves the spans it has with the edit, so that typing does not flash lines plain. Spans after the edit shift with it, and a span it falls in grows or shrinks. Text typed at the start of a line joins that line, and a span that ends where typing happens, such as a heading's text, grows to cover it.
* Jumping far into a file that has not been lexed that far assumes the state is none until the background pass catches up, and the result says it is approximate. A code fence open across the jump is highlighted wrongly until the pass arrives, and the highlighting is then delivered again.
* A setext heading's underline and a table's delimiter row change the line above them, which the lexer learns only from the line below. The highlighter lexes one line past what was asked for, and marks the line above from it.
* Only the first 64 KB of a longer line is lexed; the rest is drawn plain, and a construct that only its end would close stays open. When the line at the top of the screen starts more than 64 KB back, highlighting is asked for from the line after it.

On the phone, the idle pass slows the line index's scan, which runs beside it after a file opens, by 6 to 27%: the scan takes 3.3 seconds for a 2.2 GB file and 0.95 seconds for a 500 MB one, against 3.1 and 0.75 seconds in a build without highlighting (fddff3d). The pass also leaves garbage on the Java heap. Six seconds after a 500 MB file opens, the heap holds about 39 MB, against 7 MB without highlighting; the 32 MB difference is what the pass allocated and no collection has yet reclaimed.

The JetBrains Markdown parser and tree-sitter are not used, because each builds a tree of the whole document, which for a multi-gigabyte file is neither fast nor small. A line lexer is less exact than CommonMark (it does not know, for example, that a line indented four spaces inside a list is a paragraph and not code), but it costs the same however large the file.

## Search

* Search reads a version of the document on a background thread, a page at a time from the cursor onward, wrapping at the end. It can be cancelled, and a new query cancels the one before.
* Plain text is matched against the UTF-8 bytes, so a match is found without decoding. Regular expressions run over decoded chunks of the document, each overlapping the one before by 64 KB so that a match across a chunk's edge is found.
* Matches arrive as they are found. The first after the cursor is shown as soon as it is found, the count rises as the rest arrive, and the next and previous arrows move through those found so far.
* The search field sits in place of the bottom bar, above the keyboard, with the count and arrows beside it. Back closes it.

## Speed requirements

Rune is held to Meals' speed requirements, timed the same way: on the Pixel 10 Pro XL, with a release build compiled from its profiles, which is how the phone runs an app once background dexopt has compiled it. Figures from the emulator do not show whether a requirement is met.

* A cold start shows Home, with its recent files, within a median of 130 ms.
* Opening a file shows its text in the editor's first frame. The editor screen is not shown until the page it starts on has been read, so no frame shows an empty editor or a spinner. From the tap on a recent local file to that frame takes at most 100 ms at the 90th percentile, whatever the file's size. Opening the stream of a file that OneDrive's app sent through "Open in another app" (`ACTION_VIEW`) took 12 ms on the phone, so the budget is mostly the app's. On the emulator, reopening a file in a running app shows its text in 24 ms, whatever its size. On the phone, in a process just cold-started, the frame showing a file's text commits a median of about 50 ms after the app asks to open the file, and within 76 ms at the 90th percentile, for files of 10 MB, 500 MB, and 2.2 GB alike. Neither a tap on a recent file in a running app nor a file read from storage has been timed on the phone.
* Every keystroke and every scroll frame commits the frame that shows its result within 17 ms of the input at the 90th percentile: two frames at the phone's 120 Hz. The figure runs from input to commit, not to display, because the display presents a committed frame a further 17 to 20 ms later. Keystrokes are timed in a 4 GB file as well as a small one, and must not differ. On a 60 Hz emulator, a keystroke's frame commits in a median of 21 ms and 29 ms at the 90th percentile, within two of its 17 ms frames. On the phone, typing through Gboard 1.5 GB into a 2.2 GB file, a keystroke's frame commits in a median of 15.6 ms and 21.8 ms at the 90th percentile, so typing misses the requirement; a build without highlighting (fddff3d) takes 15.2 and 21.6 ms. Scrolling the same file with drags and flings, frames take 6 ms at the median, 7 ms at the 90th percentile, and 9 ms at the 99th (gfxinfo's frame times), and none misses its deadline.

While typing on the phone, 304 of 311 frames came 16.67 ms apart, which is 60 Hz, though the display kept its 120 Hz vsync; while scrolling, every frame came 8.33 ms apart. A keystroke's frame takes about 6 ms from its vsync to completion at the median, so a keystroke's latency is a wait of up to 16.7 ms for the next vsync plus about 6 ms of work. It is the frame rate, not Rune's work, that puts keystrokes over 17 ms. The keys were tapped with `adb shell input`, and injected taps may not get the touch boost that raises the refresh rate under a finger, so typing by hand may run at 120 Hz.

A 1.2 MB file was enough to stop a design that held the whole document in a text field: opened from OneDrive on the phone, it loaded in 118 ms, then highlighting the whole document on the main thread and laying out every line kept the CPU busy and the garbage collector reclaiming tens of megabytes at a time, until Android declared the app not responding 42 seconds later.

The 100 ms budget is Nielsen's limit for a response that feels instantaneous.

A cold start that opens a file draws the editor's first frame in a median of about 110 ms on the phone, by `am start`'s TotalTime, whatever the file's size; the 90th percentile ranges from 119 to 174 ms. On the emulator, the same cold start shows the text after about 0.5 seconds, and the time is all the app starting. A cold start to Home, which the 130 ms requirement is for, has not been timed on the phone. On the emulator it takes a median of 350 to 380 ms by `am start`'s TotalTime. Reading the heads of three journals left by a killed process adds nothing measurable, but listing their documents adds about 40 ms, all of it the first composition of their swipe-to-close rows: with plain rows in their place the start took no longer than with none.

### Measuring

* The app logs how long each interaction took, from the input event's time to the commit of the frame showing its result, with tag `Rune` and the prefix `RUNE interaction`, through an `InteractionTimer` like Meals'. Android logs when Home reports itself fully drawn, and when the editor does.
* Scripts drive the device over adb, as Meals' `measure.ts` does: cold starts, opening files of each size, typing, and flinging, many runs of each, reporting the median and the 90th percentile. `scripts/measure-open.sh` and `measure-scroll.sh` do this for opening and scrolling, and `measure-copy.sh` times the copy that opening makes. `round.sh` runs a round of opening, scrolling, and typing for one build, and `summarise.py` pools rounds by build, so that alternating rounds of two builds compares them. `typing-frames.sh` reports the rate frames come at while typing, and each frame's work.
* `scripts/make-test-files.sh` builds Markdown test files of up to several gigabytes on the device, from a seed of about 440 KB that it pushes and the device copies, so multi-gigabyte files never cross adb. The files mix short and long lines and non-ASCII text, and include lines of 1 MB and 20 MB.

The phone's figures come from eight rounds of `round.sh`, alternating a build with highlighting (a28966a) and one without (fddff3d), and its frame rates while typing from `typing-frames.sh`. Each build was a release build, compiled from the baseline profiles that come with its libraries, as Rune has none of its own. The phone's thermal status stayed at 0 throughout. The phone is not rooted, so the page cache cannot be dropped, and every open read its file from memory.

The emulator's data partition holds 24 GB, so the test files fit, the 4.4 GB one included.

## Modules and toolchain

The Gradle project has two modules, as Meals does.

* `:core` is pure Kotlin on the JVM, and never depends on Android: the `ByteSource` interface and page cache, the piece tree, the line index, line endings and decoding, the journal's format, the highlighter, search, and the keyboard window's model, which maps window offsets to document bytes and decides when to rebase. Its tests run on the JVM, against generated files of any size, without an emulator. The SSH protocol code goes here too, behind interfaces, when it comes.
* `:app` is thin: the editor view and its `InputConnection`, the Compose screens, `ByteSource` for local and SAF files, and the wiring between them.
* There are no ViewModels, no dependency injection framework, and no navigation-compose. The screens are a plain stack of serialisable `Screen` values held by the activity, which survives the activity being recreated, and objects are constructed and passed by hand in the `Application`. A document's state lives in an object the app holds, not in the screen that shows it, so that several can be open at once.
* Recent files are a small JSON file in the app's storage. There is no database.
* minSdk is 34, since the app runs on one phone, with the current target and compile SDK. Versions are pinned in a version catalogue (`gradle/libs.versions.toml`). `./gradlew check` runs ktlint, Android Lint, and the unit tests, and warnings are errors. Tests that need Android run under Robolectric.
* The package is `com.rkeelan.rune`. A `dev` flavour, `com.rkeelan.rune.dev` ("Rune dev"), installs alongside it for development.

## Development and testing

* The `dev` flavour has a debug broadcast receiver that answers commands over adb: open a file, move the cursor, type text, dump the editor's state (the version, the cursor, the window, the index's progress, the highlighting) and the journals in storage, and flush the journals.
* Its launch intent takes extras naming a file to open and a line or byte offset to open at, so a script can start the app where it needs it.
* It also has a document provider, in a process of its own, that is slow to open, read, or write its files, or never does, for trying Cancel on Home and in the editor, and closing a document whose reads are stuck, without a provider that misbehaves for real.
* Compose controls carry test tags, which `testTagsAsResourceId` exposes to uiautomator, and the editor view has a resource id of its own.
* The app logs structured lines to logcat with tag `Rune`, each prefixed `RUNE`, for timings and for events worth checking, such as a window rebase or a journal replay.
* Typing is tested with Gboard, on the emulator or the phone, through the keyboard rather than through `adb shell input text`, which bypasses it. `adb shell input` cannot produce a glide. Driving glide typing through the emulator console registers as a stylus, and can leave Gboard in handwriting mode until the emulator restarts.

## Appearance

* Text meant for reading, including the document's, is 16 sp, Material 3's Body Large. Every touch target is at least 48 dp square.
* Colours are Material 3's dynamic colours, from the wallpaper, following the system's light or dark theme.
* Nothing on a screen moves as its state changes: a count that appears has its place already, and a disabled button keeps its place.
* The font follows the file type. Markdown and MDX files (`.md`, `.mdx`, `.markdown`) are set in a proportional font, which suits prose, with code spans and fenced code in a monospaced one. Every other file, `.txt` and `.log` included, is monospaced, which suits logs and code.
* Highlighting is restrained, and headings keep the size of the text. Headings are bold in the theme's primary colour, emphasis is italic or bold, and code is in the tertiary colour and the monospaced font, at 0.9 of the text's size, at which it looks the same size as the proportional text beside it. Links are in the primary colour with their destinations muted. List and quote markers are in the secondary colour, as are HTML and JSX tags and MDX's `import` and `export` lines and `{expressions}`. Front matter, fences, table pipes, rules, and comments are muted. `TokenStyles` maps each kind of token to its style.

## Rendered Markdown

None of this is built, but the design leaves room for a WYSIWYG view of Markdown, in which the document is shown rendered and can be edited as well as read.

* Rendering works a block at a time: a paragraph, a list, a table, or a fence renders from its own lines. A full parser such as commonmark-java therefore parses only the visible blocks and a margin around them, using the block boundaries the highlighter records, so the rendered view costs the same however large the file.
* Editing in the rendered view uses the same editor view and keyboard window, with a mapping between positions in the rendered text and bytes in the source, so the keyboard edits what it is shown and the piece tree receives edits to the source.

## SSH and terminals

None of this is built, but the design above is shaped to allow it.

* Remote files are a `ByteSource` over SFTP, which reads a range of a file at an offset. A multi-gigabyte log on a server opens without being downloaded, through the same page cache, piece tree, and line index as a local file. Reads cost a round trip, so the page cache reads ahead more aggressively for a remote source.
* Terminals join documents as open sessions on Home, opened, left, and closed the same way. Documents already live outside the screens that show them, so this changes Home's list, not the editor.
* An accessory key bar with Esc, Ctrl, Tab, and the arrows serves both the editor and the terminal, in the place of the bottom bar.
* Live connections are held in a foreground service, so that Android does not kill them in the background. From Android 14 a foreground service must declare its type in the manifest.
* Private keys are stored encrypted with a key held in the Android Keystore, so that they cannot be read from the app's storage.
* A shell function on the server, `rune <file>`, writes an escape sequence that the terminal recognises, and the app opens the file in an editor over SFTP on the same connection, as VS Code's `code` does in a remote terminal.

