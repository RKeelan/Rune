package com.rkeelan.rune

import android.os.SystemClock
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.rkeelan.rune.core.graph.Cancellation
import com.rkeelan.rune.core.graph.GraphItem
import com.rkeelan.rune.core.graph.GraphResult
import com.rkeelan.rune.documents.formatWait
import com.rkeelan.rune.onedrive.FolderStep
import com.rkeelan.rune.onedrive.Listing
import com.rkeelan.rune.onedrive.OneDriveAccount

/**
 * What Rune's file picker is doing, over the screens [navigation] holds: Open shows its top level, OneDrive and This phone, and
 * each folder in OneDrive is a [Screen.Folder] of its own, so that Back goes up a level. It lists folders through the sign-in
 * [account] gives, which follows the dev flavour's debug receiver when it points the sign-in elsewhere.
 *
 * A folder whose listing is kept (see [com.rkeelan.rune.onedrive.KeptListings]) appears at once, and is listed again in the
 * background when entered and when Rune returns to the foreground. One whose listing is not kept appears once it has been listed,
 * and meanwhile [waiting] says which it is, with a Cancel. Entering a folder remembers it as the last one entered, where Open
 * starts, with the folders on the way to it behind it, each listed when Back reaches it if its listing is not kept.
 *
 * Its state is read and changed on the main thread.
 */
@Stable
class Picker(private val navigation: Navigation, private val account: () -> OneDriveAccount) {
    /** A folder being listed before it is shown, which [from] was on top when it was tapped; [since] is a [SystemClock.elapsedRealtime]. */
    class Waiting(val folder: FolderStep, val from: Screen, val since: Long, val cancel: Cancellation)

    /** The folder being listed before it is shown, if any. */
    var waiting: Waiting? by mutableStateOf(null)
        private set

    /** What a folder's last listing in the background came to, while it is not a success. */
    enum class Refresh { LISTING, OFFLINE, FAILED }

    // By folder key.
    private val refreshes = mutableStateMapOf<String, Refresh>()

    // What the line under a screen's title says in place of its usual line, until the picker moves.
    private var message: Pair<Screen, String>? by mutableStateOf(null)

    // The sign-in, and the generation of its kept listings, that refreshes and waiting belong to.
    private var seen: OneDriveAccount? = null
    private var seenGeneration = 0

    /** What the line under [screen]'s title says in place of its usual line, if anything. */
    fun messageFor(screen: Screen): String? = message?.takeIf { it.first == screen }?.second

    /** What the last listing of [folder] in the background came to, unless it succeeded. */
    fun refreshOf(folder: FolderStep): Refresh? = refreshes[folder.key]

    /** Shows the picker over Home: at the last folder entered, with the folders on the way to it behind it, or else at its top level. */
    fun open() {
        val account = current()
        stop()
        account.kept.whenLoaded {
            val chain = account.kept.last.orEmpty()
            // Read from storage first, so that the folder on top appears with its listing, and those behind it have theirs for Back.
            account.kept.load(chain) {
                val folders = chain.indices.map { Screen.Folder(chain.subList(0, it + 1).toList()) }
                navigation.open(listOf(Screen.Picker) + folders, from = Screen.Home)
                (navigation.current as? Screen.Folder)?.takeIf { it in folders }?.let(::refresh)
            }
        }
    }

    /**
     * Enters [folder] from [from], the screen on top: at once if its listing is kept, or if Rune is not signed in, when it asks to
     * sign in; otherwise once it has been listed.
     */
    fun enter(from: Screen, folder: FolderStep) {
        val account = current()
        stop()
        val screen = Screen.Folder((from as? Screen.Folder)?.chain.orEmpty() + folder)
        account.kept.load(listOf(folder)) {
            if (navigation.current != from) return@load
            when {
                !account.signedIn -> show(screen, from, refresh = false)

                account.kept[folder] != null -> show(screen, from, refresh = true)

                else -> {
                    val waiting = Waiting(folder, from, SystemClock.elapsedRealtime(), Cancellation())
                    this.waiting = waiting
                    list(account, folder, waiting.cancel) { result ->
                        if (this.waiting !== waiting) return@list
                        this.waiting = null
                        when (result) {
                            is GraphResult.Success -> show(screen, from, refresh = false)

                            GraphResult.NotFound -> gone(account, screen.chain)

                            is GraphResult.Failed -> message = from to (if (result.offline) cannotListOffline(folder) else cannotList(folder))

                            // Without a sign-in, the screens ask for one; and Cancel has said what it stopped.
                            else -> Unit
                        }
                    }
                }
            }
        }
    }

    /** Taps a file in [screen], which can only say that Rune cannot open it. */
    fun tapFile(screen: Screen) {
        stop()
        message = screen to OPENS_LATER
    }

    /** Stops waiting for the folder being listed, and says so under the title of the screen on top. */
    fun cancel() {
        val waiting = waiting ?: return
        this.waiting = null
        waiting.cancel.cancel()
        val top = navigation.current
        if (top.inPicker) message = top to "Stopped opening ${waiting.folder.name} after ${formatWait(SystemClock.elapsedRealtime() - waiting.since)}"
    }

    /** Stops waiting for a folder, without saying so, and clears what the line under the title said, as the picker moves. */
    fun stop() {
        waiting?.cancel?.cancel()
        waiting = null
        message = null
    }

    /** Closes [from], if it is on top, and lists the folder that Back reaches if its listing is not kept. */
    fun back(from: Screen) {
        stop()
        navigation.back(from)
        val revealed = navigation.current as? Screen.Folder ?: return
        val kept = current().kept
        kept.load(listOf(revealed.folder)) { if (kept[revealed.folder] == null) refresh(revealed) }
    }

    /** Lists the folder on top again, as Rune returns to the foreground. */
    fun foreground() {
        (navigation.current as? Screen.Folder)?.let(::refresh)
    }

    /**
     * Lists [screen]'s folder again in the background, if Rune is signed in and it is not being listed already, having first read
     * its kept listing from storage so that the screen shows it meanwhile.
     */
    fun refresh(screen: Screen.Folder) {
        val account = current()
        val folder = screen.folder
        account.kept.load(listOf(folder)) {
            if (!account.signedIn || refreshes[folder.key] == Refresh.LISTING) return@load
            refreshes[folder.key] = Refresh.LISTING
            list(account, folder, Cancellation()) { result ->
                refreshes -= folder.key
                when (result) {
                    is GraphResult.Success -> Unit

                    GraphResult.NotFound -> gone(account, screen.chain)

                    is GraphResult.Failed -> refreshes[folder.key] = if (result.offline) Refresh.OFFLINE else Refresh.FAILED

                    // Without a sign-in, the screens ask for one.
                    else -> Unit
                }
            }
        }
    }

    /** Shows [screen] over [from], if [from] is still on top, and remembers it as the last folder entered. */
    private fun show(screen: Screen.Folder, from: Screen, refresh: Boolean) {
        navigation.open(screen, from)
        if (navigation.current != screen) return
        current().kept.remember(screen.chain)
        if (refresh) refresh(screen)
    }

    /**
     * Lists [folder], keeps its listing if that succeeds, and tells [done] what came of it. A listing that comes back after Sign out,
     * or after the sign-in was pointed elsewhere, is not kept, and [done] is told it was cancelled.
     */
    private fun list(account: OneDriveAccount, folder: FolderStep, cancel: Cancellation, done: (GraphResult<List<GraphItem>>) -> Unit) {
        val generation = account.kept.generation
        account.list(folder, cancel) { result ->
            if (account !== this.account() || account.kept.generation != generation) return@list done(GraphResult.Cancelled)
            if (result is GraphResult.Success) account.kept.keep(folder, Listing.of(result.value, System.currentTimeMillis()))
            done(result)
        }
    }

    /**
     * Forgets the folder at the end of [chain], which OneDrive no longer holds, and the folders in it: closes their screens, drops
     * their listings, and makes its parent the last folder entered if it was on the way to the last. The screen then on top says so.
     */
    private fun gone(account: OneDriveAccount, chain: List<FolderStep>) {
        val folder = chain.last()
        val keys = chain.map { it.key }
        val stack = navigation.stack
        val first = stack.indexOfFirst { it is Screen.Folder && it.chain.startsWith(keys) }
        if (first >= 0) {
            stack.drop(first).forEach { (it as? Screen.Folder)?.let { inside -> account.kept.drop(inside.folder) } }
            navigation.keepBottom(first)
        }
        account.kept.drop(folder)
        if (account.kept.last?.startsWith(keys) == true) account.kept.remember(chain.dropLast(1))
        val top = navigation.current
        if (top.inPicker) message = top to "${folder.name} is no longer in OneDrive"
        (top as? Screen.Folder)?.let(::refresh)
    }

    /** The sign-in, having forgotten what the picker was doing if it is not the one it was doing it for. */
    private fun current(): OneDriveAccount {
        val now = account()
        if (now !== seen || now.kept.generation != seenGeneration) {
            seen = now
            seenGeneration = now.kept.generation
            refreshes.clear()
            stop()
        }
        return now
    }

    companion object {
        const val OPENS_LATER = "Rune can't open files in OneDrive yet"

        fun cannotListOffline(folder: FolderStep) = "${folder.name} can't be listed while offline"

        fun cannotList(folder: FolderStep) = "OneDrive couldn't list ${folder.name}"

        private fun List<FolderStep>.startsWith(keys: List<String>): Boolean = size >= keys.size && keys.indices.all { this[it].key == keys[it] }
    }
}
