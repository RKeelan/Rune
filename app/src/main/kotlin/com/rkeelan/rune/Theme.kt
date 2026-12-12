package com.rkeelan.rune

import android.content.res.AssetManager
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTonalElevationEnabled
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/*
 * Rune's look, Cloth and Paper, as docs/appearance.md specifies it: a ColorScheme for each theme, the colours of Rune's own roles
 * beside it, and the type scale in the fonts bundled in the APK's assets.
 */

private val Paper = Color(0xFFF2EBDC)
private val Ink = Color(0xFF2A201B)
private val Oxblood = Color(0xFF7F0000)
private val BlackPaper = Color(0xFF1C1614)
private val CreamInk = Color(0xFFE4DAC6)

/** Gold leaf, which is also the dark theme's primary. */
private val Gilt = Color(0xFFD4A843)

/**
 * The cloth's oxblood, the same in both themes: the flat colour Material's container roles and the switch's track take, and the
 * ground contrast on the cloth is measured against. The bars are padded leather around it, as `Modifier.cloth` draws.
 */
private val Cloth = Color(0xFF730603)

private val LightColours =
    lightColorScheme(
        primary = Oxblood,
        onPrimary = Paper,
        primaryContainer = Cloth,
        onPrimaryContainer = Gilt,
        inversePrimary = Gilt,
        secondary = Color(0xFF7A5612),
        onSecondary = Paper,
        secondaryContainer = Cloth,
        onSecondaryContainer = Gilt,
        tertiary = Color(0xFF2E4374),
        onTertiary = Paper,
        tertiaryContainer = Cloth,
        onTertiaryContainer = Gilt,
        background = Paper,
        onBackground = Ink,
        surface = Paper,
        onSurface = Ink,
        surfaceVariant = Color(0xFFF9F5EC),
        onSurfaceVariant = Color(0xFF6B5D52),
        // Nothing is tinted by its elevation.
        surfaceTint = Paper,
        inverseSurface = Ink,
        inverseOnSurface = Color(0xFFECE4D2),
        error = Color(0xFFA8301C),
        onError = Paper,
        errorContainer = Cloth,
        onErrorContainer = Gilt,
        outline = Color(0xFF8A7B6E),
        outlineVariant = Color(0xFFDCD0BB),
        scrim = Color.Black,
        surfaceBright = Color(0xFFF9F5EC),
        surfaceContainer = Color(0xFFF9F5EC),
        surfaceContainerHigh = Color(0xFFF9F5EC),
        surfaceContainerHighest = Color(0xFFF9F5EC),
        surfaceContainerLow = Paper,
        surfaceContainerLowest = Paper,
        surfaceDim = Paper,
    )

private val DarkColours =
    darkColorScheme(
        primary = Gilt,
        onPrimary = BlackPaper,
        primaryContainer = Cloth,
        onPrimaryContainer = Gilt,
        inversePrimary = Oxblood,
        secondary = Color(0xFFD98D7D),
        onSecondary = BlackPaper,
        secondaryContainer = Cloth,
        onSecondaryContainer = Gilt,
        tertiary = Color(0xFFA2B4DD),
        onTertiary = BlackPaper,
        tertiaryContainer = Cloth,
        onTertiaryContainer = Gilt,
        background = BlackPaper,
        onBackground = CreamInk,
        surface = BlackPaper,
        onSurface = CreamInk,
        surfaceVariant = Color(0xFF28201D),
        onSurfaceVariant = Color(0xFFA29483),
        surfaceTint = BlackPaper,
        inverseSurface = CreamInk,
        inverseOnSurface = Ink,
        error = Color(0xFFEE8C72),
        onError = BlackPaper,
        errorContainer = Cloth,
        onErrorContainer = Gilt,
        outline = Color(0xFF7E7062),
        outlineVariant = Color(0xFF3A302B),
        scrim = Color.Black,
        surfaceBright = Color(0xFF28201D),
        surfaceContainer = Color(0xFF28201D),
        surfaceContainerHigh = Color(0xFF28201D),
        surfaceContainerHighest = Color(0xFF28201D),
        surfaceContainerLow = BlackPaper,
        surfaceContainerLowest = BlackPaper,
        surfaceDim = BlackPaper,
    )

/** The colours of the roles no Material role fits, provided beside the [ColorScheme] as [LocalRuneColours]. */
@Immutable
class RuneColours(
    /** The oxblood of the cloth at the top and bottom of a screen, the same in both themes, as are the four colours after it. */
    val cloth: Color,
    /** Gold leaf, for whatever on the cloth can be pressed. */
    val gilt: Color,
    /** Cream, for what a bar says as distinct from what it does. */
    val onCloth: Color,
    /** Dusty rose, for a control on the cloth that cannot be used now: rose where gilt is yellow, and half as saturated. */
    val burnished: Color,
    /** The double rule beside the line numbers. */
    val marginRule: Color,
    /** The ground of selected text. */
    val selection: Color,
    /** The ground of a row that is pressed, or that is being opened or listed. */
    val shade: Color,
    /** The colour shadows are drawn in. */
    val shadow: Color,
    /** The border of a text field set into the cloth, in the dark theme, whose black paper is only 1.5:1 against the cloth. */
    val fieldBorder: Color,
    /** The border of a text field on the paper, as in a snippet's edit screen: outline in the light theme, muted ink in the dark. */
    val paperFieldBorder: Color,
    /** The ground of the user's lines where they overlap changes to the file, still to be settled. */
    val yours: Color,
    /** The ground of the other side's lines of an overlap, beside the user's. */
    val theirs: Color,
    /** The ground of a search match. */
    val match: Color,
    /** The ground of the match the search is on. */
    val currentMatch: Color,
    /** The text of the match the search is on. */
    val onCurrentMatch: Color,
    /** The marks beside the scrollbar that show where the matches are. */
    val matchTick: Color,
    /** The tint over a text field's paper while what it holds is refused, as an invalid search pattern is. */
    val errorGround: Color,
)

private val LightRuneColours =
    RuneColours(
        cloth = Cloth,
        gilt = Gilt,
        onCloth = Color(0xFFECE4D2),
        burnished = Color(0xFFB9877B),
        marginRule = Oxblood.copy(alpha = 0.34f),
        selection = Oxblood.copy(alpha = 0.22f),
        shade = Ink.copy(alpha = 0.08f),
        shadow = Color(0xFF28140A).copy(alpha = 0.24f),
        fieldBorder = Color.Transparent,
        paperFieldBorder = Color(0xFF8A7B6E),
        yours = Oxblood.copy(alpha = 0.07f),
        theirs = Color(0xFF2E4374).copy(alpha = 0.12f),
        match = Gilt.copy(alpha = 0.32f),
        currentMatch = Gilt.copy(alpha = 0.70f),
        onCurrentMatch = Ink,
        matchTick = Color(0xFF7A5612).copy(alpha = 0.55f),
        errorGround = Color(0xFFA8301C).copy(alpha = 0.30f),
    )

private val DarkRuneColours =
    RuneColours(
        cloth = Cloth,
        gilt = Gilt,
        onCloth = Color(0xFFECE4D2),
        burnished = Color(0xFFB9877B),
        marginRule = Color(0xFFD98D7D).copy(alpha = 0.30f),
        selection = Gilt.copy(alpha = 0.30f),
        shade = CreamInk.copy(alpha = 0.08f),
        shadow = Color.Black.copy(alpha = 0.50f),
        fieldBorder = Color(0xFFA29483),
        paperFieldBorder = Color(0xFFA29483),
        yours = Gilt.copy(alpha = 0.09f),
        theirs = Color(0xFFA2B4DD).copy(alpha = 0.10f),
        match = Gilt.copy(alpha = 0.26f),
        currentMatch = Gilt,
        onCurrentMatch = BlackPaper,
        matchTick = Color(0xFFD98D7D).copy(alpha = 0.60f),
        errorGround = Color(0xFFEE8C72).copy(alpha = 0.30f),
    )

/** Rune's own colours for the theme shown; the light theme's outside [RuneTheme]. */
val LocalRuneColours = staticCompositionLocalOf { LightRuneColours }

/** Buttons, fields, menus, and the snackbar have corners of 2 dp. */
private val RuneShapes = Shapes(extraSmall = RoundedCornerShape(2.dp))

/**
 * The type scale. Source Serif 4's optical size is set to the size of the text, so each size has a family of its own; Crimson Pro
 * is used only at 600. Labels are set in capitals by the controls that show them, since a [TextStyle] cannot change case.
 */
private fun runeTypography(assets: AssetManager): Typography {
    val crimson = FontFamily(Font(FontFiles.CRIMSON_PRO, assets, FontWeight.SemiBold, variationSettings = FontVariation.Settings(FontVariation.weight(600))))

    fun serif(size: TextUnit): FontFamily {
        fun variation(style: FontStyle) = FontVariation.Settings(FontWeight.Normal, style, FontVariation.opticalSizing(size))
        return FontFamily(
            Font(FontFiles.SOURCE_SERIF, assets, FontWeight.Normal, FontStyle.Normal, variation(FontStyle.Normal)),
            Font(FontFiles.SOURCE_SERIF_ITALIC, assets, FontWeight.Normal, FontStyle.Italic, variation(FontStyle.Italic)),
        )
    }

    val base = TextStyle(lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))

    fun crimson(size: TextUnit, lineHeight: TextUnit, letterSpacing: TextUnit = TextUnit.Unspecified) =
        base.copy(fontFamily = crimson, fontWeight = FontWeight.SemiBold, fontSize = size, lineHeight = lineHeight, letterSpacing = letterSpacing)

    fun serif(size: TextUnit, lineHeight: TextUnit) =
        base.copy(fontFamily = serif(size), fontWeight = FontWeight.Normal, fontSize = size, lineHeight = lineHeight)

    return Typography(
        titleLarge = crimson(27.sp, 30.sp),
        titleMedium = crimson(21.sp, 25.sp),
        bodyLarge = serif(16.sp, 22.sp),
        bodyMedium = serif(14.sp, 20.sp),
        bodySmall = serif(13.sp, 18.sp),
        labelLarge = crimson(15.sp, 20.sp, 0.14.em),
        labelMedium = crimson(14.sp, 18.sp, 0.12.em),
        labelSmall = crimson(13.sp, 18.sp, 0.16.em),
    )
}

/**
 * Cloth and Paper, light or dark as Rune's Theme setting makes it, which follows the phone unless Light or Dark is chosen (see
 * [Preferences.theme]). The paper is the window's background, which the screens draw on in ink. What is pressed on the paper is drawn
 * on shade, in place of Material's ripple.
 */
@Composable
fun RuneTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val colours = if (dark) DarkColours else LightColours
    val assets = LocalContext.current.assets
    val typography = remember(assets) { runeTypography(assets) }
    MaterialTheme(colorScheme = colours, typography = typography, shapes = RuneShapes) {
        CompositionLocalProvider(LocalRuneColours provides if (dark) DarkRuneColours else LightRuneColours) {
            CompositionLocalProvider(
                LocalContentColor provides colours.onSurface,
                LocalIndication provides shadePress(),
                // Nothing uses tonal elevation.
                LocalTonalElevationEnabled provides false,
                content = content,
            )
        }
    }
}
