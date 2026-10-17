package com.rkeelan.rune

import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.util.Locale

private const val TAG = "Rune"

/** Logs [message] to logcat with tag `Rune`, prefixed `RUNE`, which is where validation and measurement scripts look for it. */
fun runeLog(message: String) {
    Log.i(TAG, "RUNE $message")
}

/** Milliseconds since the process started, for timing launch work. */
fun sinceProcessStart(): Long = SystemClock.uptimeMillis() - Process.getStartUptimeMillis()

/** [nanos] in milliseconds to one decimal place: "12.3 ms". */
fun formatMillis(nanos: Long): String = String.format(Locale.ROOT, "%.1f ms", nanos / 1e6)
