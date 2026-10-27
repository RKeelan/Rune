package com.rkeelan.rune.core.graph

import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.LocalTime
import java.time.temporal.ChronoUnit

/** Rune's app registration, which the app sends to any Graph, as `OneDriveAccount.CLIENT_ID` in `:app` says. It is not a secret. */
private const val RUNE_CLIENT_ID = "62b2198d-8960-4afc-8e1b-52bad14e2a5d"

private const val DEFAULT_PORT = 18787

/**
 * Runs [FakeGraph] on the PC for the dev flavour on the emulator, until stopped: `./gradlew :core:fakeGraph`, with `-Pport=` for
 * a port other than 18787, and `-Prate=` for downloads that send that many bytes a second (see README.md). It listens on the
 * loopback address only, which the emulator reaches at 10.0.2.2, so it gives `http://10.0.2.2:<port>` as its origin. It serves a
 * small drive, and prints each request's method and path, without its query or body.
 */
fun main(args: Array<String>) {
    val port = args.firstOrNull()?.toInt() ?: DEFAULT_PORT
    val rate = args.getOrNull(1)?.toLong() ?: 0
    val origin = "http://10.0.2.2:$port"
    val fake = FakeGraph(InetSocketAddress(InetAddress.getLoopbackAddress(), port), clientId = RUNE_CLIENT_ID, advertisedOrigin = origin)
    fake.recording = false
    fake.downloadRate = rate
    stock(fake)
    fake.onRequest = { request ->
        val grant = request.form["grant_type"]?.takeIf { request.path.endsWith("/token") }?.let { " ($it)" }.orEmpty()
        println("${LocalTime.now().truncatedTo(ChronoUnit.SECONDS)} ${request.method} ${request.path}$grant")
    }
    println("Fake Graph is listening on 127.0.0.1:$port, which the emulator reaches as $origin. Point the dev flavour at it with")
    println("  adb shell am broadcast -p com.rkeelan.rune.dev -a com.rkeelan.rune.dev.DEBUG --es cmd graph --es origin $origin")
    println("and back at Microsoft's with the same command without --es origin. Slow its downloads, or speed them up again, with")
    println("  curl -X POST \"http://127.0.0.1:$port/fake/download-rate?bytesPerSecond=20000\"")
    println("  curl -X POST \"http://127.0.0.1:$port/fake/download-rate?bytesPerSecond=0\"")
    println("Change a file as another device might, delete one, or hold the answer to each save's last fragment once it has committed, with")
    println("  curl -X POST --data-binary \"Changed elsewhere\" \"http://127.0.0.1:$port/fake/write?path=Notes/Log.md\"")
    println("  curl -X POST \"http://127.0.0.1:$port/fake/delete?path=Notes/Log.md\"")
    println("  curl -X POST \"http://127.0.0.1:$port/fake/answer-delay?millis=5000\"")
    println("Stop the task to stop the fake.")
    Thread.currentThread().join()
}

/** A drive with a few folders and files to list, among them Markdown, a folder with nothing in it, and a 1.2 MB log. */
private fun stock(fake: FakeGraph) {
    val root = fake.rootId
    fake.addFile(root, "README.md", "# Fake OneDrive\n\nA drive the fake Graph serves, for trying Rune's sign-in and picker.\n".toByteArray())
    val notes = fake.addFolder(root, "Notes")
    fake.addFile(notes, "Log.md", (1..40).joinToString("") { "## Day $it\n\nWrote some of Rune.\n\n" }.toByteArray())
    fake.addFile(notes, "Ideas.md", "# Ideas\n\n* A rendered view of Markdown.\n* Terminals beside documents.\n".toByteArray())
    fake.addFile(notes, "Shopping.txt", "Milk\nBread\nCoffee\n".toByteArray())
    val projects = fake.addFolder(root, "Projects")
    val rune = fake.addFolder(projects, "Rune")
    fake.addFile(rune, "design.md", "# Rune design\n\nRune is a text editor for Markdown and MDX.\n".toByteArray())
    fake.addFile(rune, "Page.mdx", "import Chart from './Chart'\n\n# A page\n\n<Chart />\n".toByteArray())
    fake.addFolder(root, "Archive")
    val logs = fake.addFolder(root, "Logs")
    val line = "2026-10-25T12:00:00Z INFO  rune: a line of a log kept in OneDrive, as long as most lines are\n"
    fake.addFile(logs, "app.log", line.repeat(1_200_000 / line.length).toByteArray())
}
