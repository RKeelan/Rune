package com.rkeelan.rune.core.graph

import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException

/** What a call to Graph, or to the sign-in's token endpoint, came to. */
sealed interface GraphResult<out T> {
    data class Success<T>(val value: T) : GraphResult<T>

    /** Graph answered 404: the item, or the folder it was to go in, is not there. */
    data object NotFound : GraphResult<Nothing>

    /** Graph answered 409, such as for a name already taken (`nameAlreadyExists`). [code] is Graph's code for the conflict. */
    data class Conflict(val code: String?) : GraphResult<Nothing>

    /** Graph answered 412: the file's tag is no longer the one the call named in `If-Match`. */
    data object PreconditionFailed : GraphResult<Nothing>

    /**
     * The sign-in has expired or been revoked, or there is none: the token endpoint refused the refresh token, or Graph refused
     * an access token it had just issued.
     */
    data object SignInNeeded : GraphResult<Nothing>

    data object Cancelled : GraphResult<Nothing>

    /**
     * The file changed on OneDrive while it was downloading: on resuming, Graph gave it a tag or a size other than the ones the
     * download began with, so the rest of the version it began with cannot be fetched.
     */
    data object ChangedDuringDownload : GraphResult<Nothing>

    /**
     * An upload's last fragment was sent and its answer lost, and Graph could not be asked afterwards whether the file holds it,
     * or gave no hash to tell by. An upload replaces the file whole or not at all, so the file is either as it was or as uploaded.
     */
    data object Unconfirmed : GraphResult<Nothing>

    /**
     * Anything else: no network, a connection that dropped or stalled, a status Graph gave no other meaning, or an answer Rune
     * could not read. [reason] is for the log, not the screen, and never holds a token or a pre-authenticated URL. [status] is
     * Graph's status, if it answered, and [offline] says whether the network or the server could not be reached at all.
     */
    data class Failed(val reason: String, val status: Int? = null, val offline: Boolean = false) : GraphResult<Nothing>
}

/** The token endpoint refused the refresh token or the code, or Graph refused a fresh access token. */
internal class SignInNeededException : IOException("Sign-in needed")

/** Graph's answer could not be read. */
internal class UnreadableAnswerException(message: String) : IOException(message)

/** Graph, or the token endpoint, answered [status], which is not a success, with [code] as its error's code. */
internal class StatusException(val status: Int, val code: String?) : IOException(if (code == null) "Answered $status" else "Answered $status ($code)")

/** A resumed download found the file changed (see [GraphResult.ChangedDuringDownload]). */
internal class ChangedDuringDownloadException : IOException("Changed during the download")

/** See [GraphResult.Unconfirmed]. */
internal class UnconfirmedException(cause: IOException) : IOException("Unconfirmed: ${describe(cause)}")

/** Whether [e] says the network, or the server, could not be reached at all. */
internal fun isOffline(e: IOException): Boolean = e is UnknownHostException || e is ConnectException || e is NoRouteToHostException

/** Runs [block], turning what it throws into the result that says so. */
internal inline fun <T> graphResult(block: () -> GraphResult<T>): GraphResult<T> = try {
    block()
} catch (_: CancelledException) {
    GraphResult.Cancelled
} catch (_: SignInNeededException) {
    GraphResult.SignInNeeded
} catch (_: ChangedDuringDownloadException) {
    GraphResult.ChangedDuringDownload
} catch (_: UnconfirmedException) {
    GraphResult.Unconfirmed
} catch (e: StatusException) {
    when (e.status) {
        404 -> GraphResult.NotFound
        409 -> GraphResult.Conflict(e.code)
        412 -> GraphResult.PreconditionFailed
        else -> GraphResult.Failed(e.message!!, e.status)
    }
} catch (e: IOException) {
    GraphResult.Failed(describe(e), offline = isOffline(e))
}

/**
 * [e] described without its message where the message names a URL, as some of `HttpURLConnection`'s do, since a pre-authenticated
 * URL is a credential.
 */
internal fun describe(e: IOException): String {
    val message = e.message
    return if (message == null || message.contains("://")) e.javaClass.simpleName else "${e.javaClass.simpleName}: $message"
}
