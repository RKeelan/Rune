package com.rkeelan.rune

import android.app.Application
import android.app.UiModeManager
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.rkeelan.rune.core.ImeWindowPolicy
import com.rkeelan.rune.core.graph.GraphEndpoints
import com.rkeelan.rune.core.graph.ItemRef
import com.rkeelan.rune.documents.DocumentHost
import com.rkeelan.rune.documents.Documents
import com.rkeelan.rune.documents.OneDriveFile
import com.rkeelan.rune.documents.RecentFile
import com.rkeelan.rune.documents.Recents
import com.rkeelan.rune.documents.TabsRecord
import com.rkeelan.rune.editor.EditorFaces
import com.rkeelan.rune.editor.EditorView
import com.rkeelan.rune.onedrive.FolderStep
import com.rkeelan.rune.onedrive.KeystoreTokenKey
import com.rkeelan.rune.onedrive.OneDriveAccount
import java.io.File
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Builds the app's objects by hand, and holds those that outlive an activity: the open documents above all. */
class RuneApplication : Application() {
    lateinit var documents: Documents
        private set

    /** The document closed last, which Undo can bring back, kept across the activities made again for a change of configuration. */
    lateinit var closing: Closing
        private set

    /** The choices made in Settings. */
    lateinit var preferences: Preferences
        private set

    // Snapshot state, so that the screens follow the dev flavour's debug receiver when it points the sign-in elsewhere.
    private var account: OneDriveAccount? by mutableStateOf(null)

    /** The sign-in to OneDrive, and the Graph client that goes by it: Microsoft's, or a fake Graph server's (see [useGraph]). */
    val oneDrive: OneDriveAccount get() = checkNotNull(account) { "The application has not been created" }

    // The origin of the fake Graph server that the sign-in goes to, if not Microsoft's.
    private var fakeGraph: String? = null

    private lateinit var oneDriveThread: ExecutorService

    // Reads and writes the listings the picker keeps.
    private lateinit var listingsThread: ExecutorService

    // List folders, each call on a thread of its own, so that one waiting on the network holds up no other.
    private lateinit var listingThreads: ExecutorService

    /** The threads and storage the documents share. */
    lateinit var host: DocumentHost
        private set

    /** Where the keyboard's window goes and when it moves, which the dev flavour's launch extras can change. */
    var windowPolicy = ImeWindowPolicy()

    /** The editor view on screen, if any, for the debug receiver. */
    var editor: EditorView? = null

    /** Where open documents keep their journals and the private copies saving makes. */
    val privateDir: File get() = File(filesDir, "documents")

    // The editor's faces, and the size of text they were made for, which follows the font scale.
    private var editorFaces: EditorFaces? = null
    private var editorFacesSize = 0f

    override fun onCreate() {
        super.onCreate()
        // The dev flavour's SlowProvider runs in a process of its own, which must leave the documents' storage alone.
        if (getProcessName() != packageName) return
        val opened = AtomicInteger()
        val opens = Executors.newCachedThreadPool { Thread(it, "open-${opened.incrementAndGet()}").apply { isDaemon = true } }
        host = DocumentHost(Handler(Looper.getMainLooper()), privateDir, opens) { name -> singleThread("file-$name") }
        documents =
            Documents(host, Recents(File(filesDir, "recents.json"), singleThread("recents")), TabsRecord(File(filesDir, "tabs.json"), singleThread("tabs")))
        closing = Closing(documents)
        val uiModes = getSystemService(UiModeManager::class.java)
        preferences = Preferences(File(filesDir, "preferences.json"), singleThread("preferences")) { theme ->
            uiModes.setApplicationNightMode(theme.nightMode)
        }
        oneDriveThread = singleThread("onedrive")
        listingsThread = singleThread("onedrive-listings")
        val listed = AtomicInteger()
        listingThreads = Executors.newCachedThreadPool { Thread(it, "onedrive-list-${listed.incrementAndGet()}").apply { isDaemon = true } }
        account = oneDriveAt(null)
        runeLog("application created (+${sinceProcessStart()} ms)")
    }

    /** The faces the editor sets text in, for text of [size] sp scaled by the font scale; the system's if the app's fonts fail to load. */
    fun editorFaces(size: Float): EditorFaces {
        editorFaces?.let { if (size == editorFacesSize) return it }
        val faces =
            try {
                bundledEditorFaces(assets, size)
            } catch (e: IOException) {
                runeLog("the editor's fonts did not load: $e")
                EditorFaces.SYSTEM
            }
        editorFaces = faces
        editorFacesSize = size
        return faces
    }

    /**
     * Points the sign-in and Graph at the fake Graph server at [fake], an origin such as `http://10.0.2.2:18787`, or back at
     * Microsoft's if it is null. Only the dev flavour's debug receiver calls this, and only the dev flavour may reach the fake,
     * since only it allows plain HTTP, to 10.0.2.2 alone. The choice lasts until the process ends.
     *
     * The fake's refresh token is kept in a file and under a Keystore key of its own, so a token Microsoft issued is never sent to
     * it, and Microsoft's sign-in is kept meanwhile, as are the listings the picker keeps for each. Pointing anywhere else first
     * deletes the fake's sign-in, with its file, its key, and its listings. Either way a sign-in in progress is dropped.
     */
    fun useGraph(fake: String?) {
        if (fake == fakeGraph) return
        val previous = oneDrive
        previous.abandonSignIn()
        if (fakeGraph != null) {
            val place = TokenPlace.of(filesDir, fakeGraph)
            previous.tokens.signOut()
            KeystoreTokenKey(place.alias).delete()
            // The listings are deleted on their own thread, after any write to them, so the directory goes once they have.
            val directory = place.file.parentFile
            previous.kept.clear().thenRun { directory?.delete() }
        }
        fakeGraph = fake
        account = oneDriveAt(fake)
        runeLog("Graph is ${fake ?: "Microsoft's"}")
    }

    /**
     * The file in OneDrive that [ref] names, with its IDs as Graph gave them, which goes by [name] until it is opened, and is in the
     * folder [location] gives the way to, which is [parent], if its ID is known. It is reached through whichever Graph the sign-in
     * goes to when it is opened (see [useGraph]).
     */
    fun oneDriveFile(ref: ItemRef, name: String?, location: String, parent: ItemRef? = null, folder: List<FolderStep>? = null): OneDriveFile =
        OneDriveFile(ref, name, location, graph = { oneDrive.graph }, directoryFor = host::journalDirectory, lastParent = parent, folder = folder)

    /**
     * The file in OneDrive that [key] names, as [recent] remembers it if it was opened before: by the IDs Graph gave, its name, and
     * its folder. Without them it is reached by the IDs its key holds.
     */
    fun oneDriveFile(key: String, recent: RecentFile?): OneDriveFile =
        OneDriveFile.of(key, recent, graph = { oneDrive.graph }, directoryFor = host::journalDirectory)

    private fun oneDriveAt(fake: String?): OneDriveAccount {
        val place = TokenPlace.of(filesDir, fake)
        return OneDriveAccount(
            tokenFile = place.file,
            key = KeystoreTokenKey(place.alias),
            redirectUri = "${BuildConfig.APPLICATION_ID}://auth",
            endpoints = if (fake == null) GraphEndpoints() else GraphEndpoints(fake, fake),
            background = oneDriveThread,
            main = Handler(Looper.getMainLooper()),
            name = if (fake == null) "OneDrive" else "Fake OneDrive at $fake",
            files = listingsThread,
            calls = listingThreads,
        )
    }

    private fun singleThread(name: String) = Executors.newSingleThreadExecutor { Thread(it, name).apply { isDaemon = true } }
}

/**
 * Where a sign-in keeps its refresh token: [file], encrypted under the Keystore key [alias]. Microsoft's and a fake Graph
 * server's are kept apart, so a token Microsoft issued is never read by a sign-in that sends it to the fake. The picker keeps
 * each one's listings in the same directory.
 */
internal class TokenPlace(val file: File, val alias: String) {
    companion object {
        /** Where the sign-in to the fake Graph server at [fake], or to Microsoft's if it is null, keeps its refresh token. */
        fun of(filesDir: File, fake: String?): TokenPlace = when (fake) {
            null -> TokenPlace(File(filesDir, "onedrive/refresh-token"), "onedrive-refresh-token")
            else -> TokenPlace(File(filesDir, "fake-graph/refresh-token"), "fake-graph-refresh-token")
        }
    }
}
