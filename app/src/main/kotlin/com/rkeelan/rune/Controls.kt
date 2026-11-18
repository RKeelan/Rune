package com.rkeelan.rune

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Indication
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.shadow.InnerShadowPainter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.Shadow as TextShadow
import androidx.compose.ui.graphics.shadow.Shadow as BoxShadow

/*
 * The controls of Cloth and Paper, as Components in docs/appearance.md specifies them: the bars at the top and bottom of a screen,
 * which are cloth, and what is stamped in gold on them; buttons and icon buttons; menus; and the press each control shows in place of Material's ripple.
 */

/** The impression a stamp leaves: a copy of what is stamped, in black at 30%, 1 dp higher, which the leaf sits in. */
private val IMPRESSION = Color.Black.copy(alpha = 0.3f)
private val IMPRESSION_OFFSET = (-1).dp

/** A pressed control on the cloth sinks: its ground darkens, and an inner shadow falls from its top edge. */
private val SINK_GROUND = Color.Black.copy(alpha = 0.22f)
private val SINK_SHADOW = BoxShadow(radius = 3.dp, color = Color.Black.copy(alpha = 0.4f), offset = DpOffset(0.dp, 1.dp))

/** The height of the editor's bar, and of what takes its place. */
internal val EDITOR_BAR_HEIGHT = 56.dp

/** The height of Home's and the picker's bars, which hold 48 dp buttons 12 dp from their edges and from each other. */
internal val BUTTON_BAR_HEIGHT = 72.dp

/** This style, stamped: drawn over its impression. */
@Composable
internal fun TextStyle.stamped(): TextStyle {
    val offset = with(LocalDensity.current) { IMPRESSION_OFFSET.toPx() }
    return copy(shadow = TextShadow(IMPRESSION, Offset(0f, offset), blurRadius = 0f))
}

/** [icon], [size] square, stamped in [colour]. */
@Composable
internal fun StampedIcon(icon: ImageVector, description: String?, colour: Color, size: Dp = 24.dp) {
    Box {
        Icon(icon, contentDescription = null, Modifier.size(size).offset(y = IMPRESSION_OFFSET), tint = IMPRESSION)
        Icon(icon, contentDescription = description, Modifier.size(size), tint = colour)
    }
}

/** A 1 dp border of [colour] inside the edge of [shape], stamped. */
private fun Modifier.stampedBorder(colour: Color, shape: Shape): Modifier = drawBehind {
    val width = 1.dp.toPx()
    val outline = shape.createOutline(Size(size.width - width, size.height - width), layoutDirection, this)
    translate(width / 2, width / 2 + IMPRESSION_OFFSET.toPx()) { drawOutline(outline, IMPRESSION, style = Stroke(width)) }
    translate(width / 2, width / 2) { drawOutline(outline, colour, style = Stroke(width)) }
}

/**
 * The press a control shows at once, within [shape], in place of Material's ripple: on the cloth, if it [sinks], its ground darkens
 * with black at 22% and an inner shadow of black at 40% falls 1 dp from its top, blurred over 3 dp; on the paper, it is drawn on
 * [shade]. With focus from a hardware keyboard, it has a 2 dp outline in [focus] inside its edge.
 */
private data class Press(val sinks: Boolean, val shape: Shape, val shade: Color, val focus: Color) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = PressNode(interactionSource, this)
}

private class PressNode(private val source: InteractionSource, private val press: Press) :
    Modifier.Node(),
    DrawModifierNode {
    private var pressed = false
    private var focused = false
    private val sink = if (press.sinks) InnerShadowPainter(press.shape, SINK_SHADOW) else null

    override fun onAttach() {
        coroutineScope.launch {
            val presses = ArrayList<PressInteraction.Press>()
            val focuses = ArrayList<FocusInteraction.Focus>()
            source.interactions.collect { interaction ->
                when (interaction) {
                    is PressInteraction.Press -> presses += interaction
                    is PressInteraction.Release -> presses -= interaction.press
                    is PressInteraction.Cancel -> presses -= interaction.press
                    is FocusInteraction.Focus -> focuses += interaction
                    is FocusInteraction.Unfocus -> focuses -= interaction.focus
                }
                if (presses.isNotEmpty() != pressed || focuses.isNotEmpty() != focused) {
                    pressed = presses.isNotEmpty()
                    focused = focuses.isNotEmpty()
                    invalidateDraw()
                }
            }
        }
    }

    override fun ContentDrawScope.draw() {
        if (pressed) {
            val outline = press.shape.createOutline(size, layoutDirection, this)
            if (sink != null) {
                drawOutline(outline, SINK_GROUND)
                with(sink) { draw(size) }
            } else {
                drawOutline(outline, press.shade)
            }
        }
        drawContent()
        if (focused) {
            val width = 2.dp.toPx()
            val inner = press.shape.createOutline(Size(size.width - width, size.height - width), layoutDirection, this)
            translate(width / 2, width / 2) { drawOutline(inner, press.focus, style = Stroke(width)) }
        }
    }
}

/** What is pressed on the paper is drawn on shade within [shape]. */
@Composable
internal fun shadePress(shape: Shape = RectangleShape): Indication =
    Press(sinks = false, shape, LocalRuneColours.current.shade, MaterialTheme.colorScheme.primary)

/** What is pressed on the cloth sinks into it within [shape]. */
@Composable
internal fun sinkPress(shape: Shape = RectangleShape): Indication = Press(sinks = true, shape, Color.Unspecified, LocalRuneColours.current.gilt)

/** The cloth's ground, from its top to its foot: oxblood padded and lit from above, so that it darkens towards the foot. */
private val PADDING =
    arrayOf(0f to Color(0xFF7C0A06), 0.35f to Color(0xFF770804), 0.8f to Color(0xFF6A0503), 1f to Color(0xFF5C0402))

/** The warm light that catches the cloth's raised edges. */
private val LIGHT = Color(0xFFFFD6BE)

/**
 * The soft shadow at the cloth's foot, black at 22% raised 3 dp and blurred over 6 dp: a Gaussian falling off across a band 9 dp
 * high, from 84% of its strength at the foot to nothing at the top of the band.
 */
private val FOOT_HEIGHT = 9.dp
private val FOOT_SHADOW =
    arrayOf(
        0f to Color.Transparent,
        1f / 3 to Color.Black.copy(alpha = 0.035f),
        2f / 3 to Color.Black.copy(alpha = 0.11f),
        1f to Color.Black.copy(alpha = 0.185f),
    )

/**
 * Fills with the cloth behind the content: padded oxblood leather lit from above, its ground darkening from top to foot, with a
 * soft shadow along its foot and a 1 dp line of warm light along its top.
 */
internal fun Modifier.cloth(): Modifier = drawWithCache {
    val ground = Brush.verticalGradient(*PADDING, startY = 0f, endY = size.height)
    val foot = minOf(FOOT_HEIGHT.toPx(), size.height)
    val shadow = Brush.verticalGradient(*FOOT_SHADOW, startY = size.height - foot, endY = size.height)
    val line = 1.dp.toPx()
    onDrawBehind {
        drawRect(ground)
        drawRect(shadow, Offset(0f, size.height - foot), Size(size.width, foot))
        drawRect(LIGHT.copy(alpha = 0.14f), size = Size(size.width, line))
    }
}

/**
 * A bar's edge where it meets the paper, along its top, or along its bottom if not [top]: a 1 dp line of black at 30%, and 4 dp
 * inside it a 1 dp fillet of gilt at 85%, the width of the bar. Along a top edge, the padding catches the light just under the
 * fillet, in a 1 dp line 6 dp from the edge.
 */
private fun Modifier.barEdge(gilt: Color, top: Boolean = true): Modifier = drawBehind {
    val line = 1.dp.toPx()
    val inset = 4.dp.toPx()
    val edge = if (top) 0f else size.height - line
    val fillet = if (top) inset else size.height - line - inset
    drawRect(IMPRESSION, Offset(0f, edge), Size(size.width, line))
    drawRect(gilt.copy(alpha = 0.85f), Offset(0f, fillet), Size(size.width, line))
    if (top) drawRect(LIGHT.copy(alpha = 0.16f), Offset(0f, 6.dp.toPx()), Size(size.width, line))
}

/** The locals of what is on the cloth: what it says is in cream, and what is pressed on it sinks. */
@Composable
private fun OnCloth(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalContentColor provides LocalRuneColours.current.onCloth, LocalIndication provides sinkPress(), content = content)
}

/**
 * The top of a screen: cloth, with its edge and fillet along its bottom, at least [TOP_HEIGHT] high below the status bar, which the
 * cloth runs behind, and [below], if given, under it, on the same cloth and above the edge, as the editor's tabs are. What it says is
 * in cream, and what is pressed on it sinks.
 */
@Composable
internal fun ClothTop(below: (@Composable () -> Unit)? = null, content: @Composable RowScope.() -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .cloth()
            .barEdge(LocalRuneColours.current.gilt, top = false)
            .windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top)),
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = TOP_HEIGHT), verticalAlignment = Alignment.CenterVertically) {
            OnCloth { content() }
        }
        if (below != null) OnCloth(below)
    }
}

/**
 * A bar at the bottom of a screen: cloth, with its edge and fillet along its top, [height] high above the navigation handle, which
 * the cloth runs behind, or above the keyboard while it is up. What the bar says is in cream, and what is pressed on it sinks.
 */
@Composable
internal fun ClothBar(height: Dp, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    Box(
        modifier.fillMaxWidth().cloth().barEdge(LocalRuneColours.current.gilt).navigationBarsPadding().height(height),
        contentAlignment = Alignment.CenterStart,
    ) {
        OnCloth { content() }
    }
}

/** What a bar says, with figures all one width, so that a count does not shift as it changes. */
@Composable
internal fun barTextStyle(): TextStyle = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum")

/**
 * A tooled button, as Open and New are on Home's bar: its label stamped in gilt inside a 1 dp gilt border, stamped too, with no
 * fill, at least 48 dp high. Disabled, both are stamped in burnished, and it keeps its place.
 */
@Composable
internal fun ToolButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val colours = LocalRuneColours.current
    val colour = if (enabled) colours.gilt else colours.burnished
    val shape = MaterialTheme.shapes.extraSmall
    Box(
        modifier
            .heightIn(min = 48.dp)
            .clickable(interactionSource = null, indication = sinkPress(shape), enabled = enabled, role = Role.Button, onClick = onClick)
            .stampedBorder(colour, shape)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Capitals(label, style = MaterialTheme.typography.labelLarge.stamped(), colour = colour)
    }
}

/**
 * A cloth button, as Sign in is in Settings: a piece of cloth 40 dp high, in a 48 dp target, casting a shadow on the paper, with its
 * label stamped in gilt, or in burnished while disabled.
 */
@Composable
internal fun ClothButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val colours = LocalRuneColours.current
    val shape = MaterialTheme.shapes.extraSmall
    Box(
        modifier
            .minimumInteractiveComponentSize()
            .height(40.dp)
            .dropShadow(shape, BoxShadow(radius = 2.dp, color = colours.shadow, offset = DpOffset(0.dp, 1.dp)))
            .clip(shape)
            .cloth()
            .clickable(interactionSource = null, indication = sinkPress(shape), enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Capitals(label, style = MaterialTheme.typography.labelLarge.stamped(), colour = if (enabled) colours.gilt else colours.burnished)
    }
}

/**
 * A text button, as the editor's Cancel and Resolve are on its bar: its label stamped in gilt, or in burnished while disabled, with
 * no border, 48 dp high. On the snackbar, which is not cloth, it is in [colour] and not [stamped].
 */
@Composable
internal fun BarTextButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    colour: Color = LocalRuneColours.current.gilt,
    stamped: Boolean = true,
    enabled: Boolean = true,
) {
    val shape = MaterialTheme.shapes.extraSmall
    val shown = if (enabled) colour else LocalRuneColours.current.burnished
    Box(
        modifier
            .heightIn(min = 48.dp)
            .clickable(interactionSource = null, indication = sinkPress(shape), enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        val style = MaterialTheme.typography.labelMedium
        Capitals(label, style = if (stamped) style.stamped() else style, colour = shown)
    }
}

/** A stamped icon button, as Back and the editor's bar's are: a 24 dp icon stamped in gilt, or in burnished while disabled, in a 48 dp target. */
@Composable
internal fun StampedIconButton(icon: ImageVector, description: String, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colours = LocalRuneColours.current
    Box(
        modifier.size(48.dp).clickable(interactionSource = null, indication = sinkPress(CircleShape), enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        StampedIcon(icon, description, if (enabled) colours.gilt else colours.burnished)
    }
}

/**
 * Segmented buttons, as Settings' Theme is: [options] side by side, sharing the width they are given, one of them [chosen], in a 1 dp
 * border of outline that also divides them, with corners of 2 dp at the ends, 40 dp high in 48 dp targets. The chosen segment is
 * cloth, with its label and a check stamped in gilt; the others are paper, with their labels in ink. Every segment keeps room
 * for the check, so that no label moves when it is chosen. A pressed segment sinks if it is cloth, and is drawn on shade if it is
 * paper. [segment] adds to each segment's modifier, as for a test tag.
 */
@Composable
internal fun <T> SegmentedButtons(
    options: List<T>,
    chosen: T,
    label: (T) -> String,
    onChoose: (T) -> Unit,
    modifier: Modifier = Modifier,
    segment: (T) -> Modifier = { Modifier },
) {
    val colours = MaterialTheme.colorScheme
    val runeColours = LocalRuneColours.current
    val shape = MaterialTheme.shapes.extraSmall
    Row(modifier.minimumInteractiveComponentSize().height(40.dp).clip(shape).border(1.dp, colours.outline, shape).selectableGroup()) {
        options.forEachIndexed { index, option ->
            if (index > 0) Box(Modifier.fillMaxHeight().width(1.dp).background(colours.outline))
            val selected = option == chosen
            Box(
                segment(option)
                    .weight(1f)
                    .fillMaxHeight()
                    .then(if (selected) Modifier.cloth() else Modifier)
                    .selectable(
                        selected,
                        interactionSource = null,
                        indication = if (selected) sinkPress() else shadePress(),
                        role = Role.RadioButton,
                        onClick = { onChoose(option) },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(CHECK_SIZE)) { if (selected) StampedIcon(Icons.Check, null, runeColours.gilt, CHECK_SIZE) }
                    Spacer(Modifier.width(8.dp))
                    val style = MaterialTheme.typography.labelLarge
                    Capitals(label(option), style = if (selected) style.stamped() else style, colour = if (selected) runeColours.gilt else colours.onSurface)
                }
            }
        }
    }
}

/** The check in a chosen segment. */
private val CHECK_SIZE = 18.dp

/** How far a save has got, from 0 to 1: a 3 dp track in burnished, filled with gilt from its start. */
@Composable
internal fun SaveProgress(fraction: Float, modifier: Modifier = Modifier) {
    val colours = LocalRuneColours.current
    val done = fraction.coerceIn(0f, 1f)
    Canvas(modifier.fillMaxWidth().height(3.dp).semantics { progressBarRangeInfo = ProgressBarRangeInfo(done, 0f..1f) }) {
        drawRect(colours.burnished)
        val filled = size.width * done
        drawRect(colours.gilt, Offset(if (layoutDirection == LayoutDirection.Ltr) 0f else size.width - filled, 0f), Size(filled, size.height))
    }
}

/** The room a menu's popup leaves around the menu for its shadow, which falls 8 dp down, blurred over 22 dp. */
private val MENU_SIDES = 22.dp
private val MENU_TOP = 14.dp
private val MENU_BOTTOM = 30.dp

/**
 * A menu, drawn whole at once while [expanded]: paper lifted above the page, with a 1 dp edge and a shadow, below what it
 * is anchored to, or above it where there is no room below, with its end at the anchor's end. Unless [focusable], it leaves focus
 * where it is, as the editor's menu must, so that the keyboard stays up.
 */
@Composable
internal fun Menu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    focusable: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (!expanded) return
    val density = LocalDensity.current
    val position =
        remember(density) {
            with(density) { MenuPosition(IntRect(MENU_SIDES.roundToPx(), MENU_TOP.roundToPx(), MENU_SIDES.roundToPx(), MENU_BOTTOM.roundToPx())) }
        }
    val colours = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.extraSmall
    val shadow = BoxShadow(radius = 22.dp, color = LocalRuneColours.current.shadow, offset = DpOffset(0.dp, 8.dp))
    Popup(popupPositionProvider = position, onDismissRequest = onDismiss, properties = PopupProperties(focusable = focusable)) {
        // The popup takes the locals of where it is anchored, which on a bar are the cloth's, so a menu sets the paper's itself.
        CompositionLocalProvider(LocalIndication provides shadePress(), LocalContentColor provides colours.onSurface) {
            Column(
                modifier
                    .padding(start = MENU_SIDES, top = MENU_TOP, end = MENU_SIDES, bottom = MENU_BOTTOM)
                    .dropShadow(shape, shadow)
                    .clip(shape)
                    .background(colours.surfaceContainer)
                    .border(1.dp, colours.outlineVariant, shape)
                    .widthIn(min = 112.dp, max = 280.dp)
                    .width(IntrinsicSize.Max)
                    // A menu taller than the window, as the editor's list of tabs can be, scrolls.
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 8.dp),
                content = content,
            )
        }
    }
}

/**
 * An item in a [Menu]: [text] in ink, 48 dp high, drawn on shade while pressed. Disabled, it keeps its place and its text is in
 * `outline`, which clears 3:1 on the menu's paper, so that it can still be found.
 */
@Composable
internal fun MenuItem(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val colours = MaterialTheme.colorScheme
    Box(
        modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(text, style = MaterialTheme.typography.bodyLarge, color = if (enabled) colours.onSurface else colours.outline, maxLines = 1)
    }
}

/** Places a menu whose popup leaves [margins] around it, as [Menu] says. */
private class MenuPosition(private val margins: IntRect) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val width = popupContentSize.width - margins.left - margins.right
        val height = popupContentSize.height - margins.top - margins.bottom
        // The menu's left edge, such that its end is at the anchor's end, within the window.
        val aligned = if (layoutDirection == LayoutDirection.Ltr) anchorBounds.right - width else anchorBounds.left
        val left = aligned.coerceIn(0, maxOf(0, windowSize.width - width))
        val top = if (anchorBounds.bottom + height <= windowSize.height) anchorBounds.bottom else maxOf(0, anchorBounds.top - height)
        return IntOffset(left - margins.left, top - margins.top)
    }
}
