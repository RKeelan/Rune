package com.rkeelan.rune.file

import android.net.Uri

data class FileState(
    val uri: Uri? = null,
    val name: String = "Untitled",
    val isNewFile: Boolean = true
) {
    val displayName: String
        get() = if (isNewFile) "Untitled" else name
}
