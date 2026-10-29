package com.rkeelan.rune.editor

import android.graphics.Typeface

/**
 * The faces the editor sets text in: a proportional family, the prose, for Markdown and MDX, and a monospaced one, the code, for code
 * within them and for every other file, each regular, bold, italic, and bold italic. [faces] holds them in the order of [face]'s
 * bits: code, then bold, then italic.
 */
class EditorFaces(private val faces: Array<Typeface>) {
    init {
        require(faces.size == 8) { "Eight faces, not ${faces.size}" }
    }

    /** The code's face if [code], or else the prose's, [bold] and [italic] or not. */
    fun face(code: Boolean, bold: Boolean, italic: Boolean): Typeface = faces[bits(code, bold, italic)]

    /** Whether [typeface] is one of the code's faces. */
    fun isCode(typeface: Typeface?): Boolean = indexOf(typeface) and CODE != 0

    /** Whether [typeface] is one of the bold faces. */
    fun isBold(typeface: Typeface?): Boolean = indexOf(typeface) and BOLD != 0

    /** Whether [typeface] is one of the italic faces. */
    fun isItalic(typeface: Typeface?): Boolean = indexOf(typeface) and ITALIC != 0

    // A face that is none of these counts as the prose's regular face.
    private fun indexOf(typeface: Typeface?): Int = faces.indexOfFirst { it === typeface }.coerceAtLeast(0)

    companion object {
        private const val CODE = 4
        private const val BOLD = 2
        private const val ITALIC = 1

        private fun bits(code: Boolean, bold: Boolean, italic: Boolean): Int = (if (code) CODE else 0) or (if (bold) BOLD else 0) or (if (italic) ITALIC else 0)

        /** The faces made by [make], given whether each is code, bold, and italic. */
        fun of(make: (code: Boolean, bold: Boolean, italic: Boolean) -> Typeface): EditorFaces =
            EditorFaces(Array(8) { make(it and CODE != 0, it and BOLD != 0, it and ITALIC != 0) })

        /** The system's serif and monospace, for when the fonts the app bundles cannot be loaded. */
        val SYSTEM: EditorFaces by lazy {
            of { code, bold, italic ->
                val style = (if (bold) Typeface.BOLD else 0) or (if (italic) Typeface.ITALIC else 0)
                Typeface.create(if (code) Typeface.MONOSPACE else Typeface.SERIF, style)
            }
        }
    }
}
