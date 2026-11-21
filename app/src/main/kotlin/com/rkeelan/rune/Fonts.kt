package com.rkeelan.rune

import android.content.res.AssetManager
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.graphics.fonts.FontStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import com.rkeelan.rune.editor.EditorFaces
import androidx.compose.ui.text.font.Font as ComposeFont
import androidx.compose.ui.text.font.FontFamily as ComposeFontFamily

/** Where the bundled fonts are in the APK's assets, each beside its family's licence, `OFL.txt`. */
internal object FontFiles {
    const val SOURCE_SERIF = "fonts/sourceserif4/SourceSerif4[opsz,wght].ttf"
    const val SOURCE_SERIF_ITALIC = "fonts/sourceserif4/SourceSerif4-Italic[opsz,wght].ttf"
    const val CRIMSON_PRO = "fonts/crimsonpro/CrimsonPro[wght].ttf"
    const val PLEX_MONO = "fonts/ibmplexmono/IBMPlexMono-Regular.ttf"
    const val PLEX_MONO_ITALIC = "fonts/ibmplexmono/IBMPlexMono-Italic.ttf"
    const val PLEX_MONO_SEMIBOLD = "fonts/ibmplexmono/IBMPlexMono-SemiBold.ttf"
}

/** IBM Plex Mono, regular and SemiBold, for what the screens show as it is typed into a document, such as a snippet's trigger. */
@Composable
internal fun monoFamily(): ComposeFontFamily {
    val assets = LocalContext.current.assets
    return remember(assets) {
        ComposeFontFamily(
            ComposeFont(FontFiles.PLEX_MONO, assets),
            ComposeFont(FontFiles.PLEX_MONO_SEMIBOLD, assets, FontWeight.SemiBold),
        )
    }
}

/** Crimson Pro at 600, the labels' face, for the labels the editor draws itself. */
internal fun bundledLabelFace(assets: AssetManager): Typeface {
    val font = Font.Builder(assets, FontFiles.CRIMSON_PRO).setFontVariationSettings("'wght' 600").setWeight(600).build()
    return Typeface.CustomFallbackBuilder(
        FontFamily.Builder(font).build(),
    ).setSystemFallback("serif").setStyle(FontStyle(600, FontStyle.FONT_SLANT_UPRIGHT)).build()
}

/**
 * The editor's faces in the bundled fonts: Source Serif 4 at 400 and 600, with its optical size set to [size], the size of the text
 * in sp scaled by the font scale, and IBM Plex Mono, whose bold is its SemiBold, which Android slants for bold italic. Characters
 * the fonts lack, such as CJK and emoji, fall back to the system's.
 */
internal fun bundledEditorFaces(assets: AssetManager, size: Float): EditorFaces = EditorFaces.of { code, bold, italic ->
    val weight = if (bold) 600 else 400
    val slant = if (italic) FontStyle.FONT_SLANT_ITALIC else FontStyle.FONT_SLANT_UPRIGHT
    val path =
        when {
            !code -> if (italic) FontFiles.SOURCE_SERIF_ITALIC else FontFiles.SOURCE_SERIF
            bold -> FontFiles.PLEX_MONO_SEMIBOLD
            italic -> FontFiles.PLEX_MONO_ITALIC
            else -> FontFiles.PLEX_MONO
        }
    // A static font's weight and slant are read from its file. A variable one's must be given, or Android would take the 600 for
    // a 400 and make it bolder still.
    val font =
        Font.Builder(assets, path)
            .apply { if (!code) setFontVariationSettings("'wght' $weight, 'opsz' $size").setWeight(weight).setSlant(slant) }
            .build()
    Typeface.CustomFallbackBuilder(FontFamily.Builder(font).build())
        .setSystemFallback(if (code) "monospace" else "serif")
        .setStyle(FontStyle(weight, slant))
        .build()
}
