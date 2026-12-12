# Rune's appearance

Rune's look is Cloth and Paper: the text sits on cream paper, and the bars that hold the controls sit on oxblood cloth stamped in gold, after the launcher icon's oxblood, gold, and cream. This document specifies it as tokens, foundations, and components, so that implementing it is a matter of mapping them onto Compose's `MaterialTheme` and the editor view's paints.

The rules about appearance that concern behaviour rather than the look, such as the size of text, the size of touch targets, nothing moving as state changes, and the font following the file type, are in the Appearance section of [`design.md`](design.md).

## Principles

* Paper is for reading and writing, and cloth for pressing. The text and the lists are paper; the bars at the top and the bottom of each screen are cloth, and everything on them that can be pressed is stamped in gold.
* The document reads at least as well as it would in a plain editor: it sits on flat paper, and nothing decorative crosses the text.
* Depth appears only where it explains something: the cloth is padded and lit from above, a press sinks into it, a menu lies above the page, and a swiped row lifts off the cloth beneath it.
* Nothing animates. Every state is drawn in its final form in a single frame.
* The two themes share the binding and differ in the paper. The light theme is cream paper printed in ink; the dark theme is black paper written in cream and gold. The cloth, its gold, and its stamping are the same in both.

## Foundations

### Colour

Colours are tokens named by their role. Most are roles of Material 3's `ColorScheme`, so that the theme is a pair of `ColorScheme`s passed to `MaterialTheme`. The rest are Rune's own, for roles no Material role fits; they are provided beside the `ColorScheme`, as `RuneColours` in the `CompositionLocal` `LocalRuneColours`, and the editor view's `EditorColours` and `HighlightColours` take their values from both.

Each token gives its light value, then its dark value, with the contrast of the role on the ground it sits on. Contrast on the cloth is given against `cloth`, the middle of its padding, and then against #7C0A06, its lightest.

#### Paper and ink

* `background` and `surface`: the paper. Light #F2EBDC, dark #1C1614.
* `surfaceContainer`: paper lifted above the page, for menus. Light #F9F5EC, dark #28201D. Ink on it is 14.6:1 and 11.5:1.
* `onSurface`: the ink, for text. Light #2A201B, 13.4:1; dark #E4DAC6, 12.9:1.
* `onSurfaceVariant`: muted ink, for details, line numbers, and the picker's icons. Light #6B5D52, 5.3:1; dark #A29483, 6.0:1.
* `outline`: the switch when it is off, the scrollbar's thumb, and the border of a type chip not chosen. Light #8A7B6E, 3.4:1; dark #7E7062, 3.7:1.
* `paperFieldBorder`, one of Rune's own: the border of a text field on the paper. Light is `outline`, #8A7B6E, 3.4:1; dark is `onSurfaceVariant`, #A29483, 6.0:1.
* `outlineVariant`: hairlines that only divide, such as the edge of a menu. Light #DCD0BB, dark #3A302B. They are decorative, and held to no contrast.
* `primary`: headings, links, section labels, a document's state on Home, the caret, and the selection handles. Light oxblood #7F0000, 9.3:1; dark gold #D4A843, 8.1:1. `onPrimary` is the paper, at the same contrasts.
* `secondary`: list and quote markers, HTML and JSX tags, MDX's `import` and `export` lines, and `{expressions}`. Light bronze #7A5612, 5.6:1; dark rose #D98D7D, 6.9:1.
* `tertiary`: code, in manuscript blue. Light #2E4374, 8.1:1; dark #A2B4DD, 8.6:1.
* `error`: light vermilion #A8301C, 5.7:1; dark #EE8C72, 7.3:1. `onError` is the paper.
* `inverseSurface`, `inverseOnSurface`, and `inversePrimary`: the snackbar. Light #2A201B, with #ECE4D2 at 12.6:1 and #D4A843 at 7.2:1; dark #E4DAC6, with #2A201B at 11.5:1 and #7F0000 at 8.0:1.

#### Cloth

These are the same in both themes.

* `cloth`, which is also `primaryContainer`, `secondaryContainer`, `tertiaryContainer`, and `errorContainer`: oxblood, #730603, the middle of the padded leather that Materials describes. Material components that fill with a container colour, such as `FilledTonalButton` and the background of a swiped row, are therefore cloth.
* `gilt`, which is also `onPrimaryContainer`, `onSecondaryContainer`, `onTertiaryContainer`, and `onErrorContainer`: gold leaf, #D4A843, for whatever on the cloth can be pressed. 5.4:1, and at least 5.0:1.
* `onCloth`: cream, #ECE4D2, for what a bar says as distinct from what it does, such as a screen's title or "Saving… 3 s". 9.4:1, and at least 8.7:1.
* `burnished`: dusty rose, #B9877B, for a control on the cloth that cannot be used now. 3.9:1, and at least 3.6:1. It is only 1.4:1 from gilt in lightness, and is told from it by hue, rose rather than yellow, and by having half gilt's saturation.

#### Marks in the text

These are Rune's own.

* `marginRule`: the double rule beside the line numbers. Light `primary` at 34% opacity; dark `secondary` at 30%. It is decorative.
* `selection`: the ground of selected text. Light `primary` at 22%, on which ink is 8.6:1; dark gilt at 30%, 7.0:1.
* `match`: the ground of a search match. Gilt at 32% in light, on which ink is 11.1:1, and at 26% in dark, 7.7:1.
* `currentMatch` and `onCurrentMatch`: the match the search is on. Light gilt at 70% under ink, 8.7:1; dark solid gilt under text in the paper's colour, 8.1:1.
* `matchTick`: the marks beside the scrollbar that show where a search's matches are. Light `secondary` at 55%, dark at 60%. The current match's mark is `primary`.
* `errorGround`: the tint over a text field's paper while what it holds is refused. `error` at 30% over the paper: light #DCB3A2, on which ink is 8.3:1; dark #5B3930, on which cream ink is 7.3:1.
* `shade`: the ground of a row that is pressed, or that is being opened or listed. `onSurface` at 8%, on which muted ink is 4.6:1 in light and 5.0:1 in dark.
* `shadow`: the colour shadows are drawn in. Light #28140A at 24%, dark black at 50%.
* `yours`: the ground of the user's lines in a conflict still to settle. Light `primary` at 7%, dark at 9%.
* `theirs`: the ground of the other side's lines beside them. Light `tertiary` at 12%, dark at 10%.

#### Highlighting and the editor

The six colours of `HighlightColours` map onto the scheme: `heading` and `link` are `primary`, `code` is `tertiary`, `marker` and `markup` are `secondary`, and `muted` is `onSurfaceVariant`.

`EditorColours` maps the same way: the text is `onSurface` on `surface`; the caret and handles are `primary`; the selection is `selection`; the scrollbar's thumb is `outline`; line numbers are `onSurfaceVariant`, and the number of the cursor's line `onSurface`; and the margin rule is `marginRule`.

### Typography

Three families, each under the SIL Open Font License 1.1, are bundled in the APK. The files come from the google/fonts repository:

* Source Serif 4, a book face whose x-height keeps 16 sp legible: `ofl/sourceserif4/SourceSerif4[opsz,wght].ttf` and `SourceSerif4-Italic[opsz,wght].ttf`, used at weights 400 and 600, roman and italic, with the optical size set to the text's size.
* Crimson Pro, the launcher icon's face: `ofl/crimsonpro/CrimsonPro[wght].ttf`, used at weight 600.
* IBM Plex Mono: `ofl/ibmplexmono/IBMPlexMono-Regular.ttf`, `IBMPlexMono-Italic.ttf`, and `IBMPlexMono-SemiBold.ttf`.

The variable files are bundled whole. The licence requires every copy of a font to carry it, so each family's `OFL.txt`, from the same directory, ships with its files. CJK and emoji fall back to the system's Noto fonts.

The type scale maps onto Material 3's `Typography`; roles not listed are unused.

* `titleLarge`: Home's title. Crimson Pro 600, 27 sp on a 30 sp line.
* `titleMedium`: every other screen's title. Crimson Pro 600, 21 sp on 25 sp.
* `bodyLarge`: the names in list rows, menu items, a field's text, and Settings' rows. Source Serif 4 400, 16 sp on 22 sp.
* `bodyMedium`: what a bar says, the snackbar's message, and Settings' OneDrive status. Source Serif 4 400, 14 sp on 20 sp.
* `bodySmall`: the details in list rows, and, in italic, the subtitle under a title. Source Serif 4 400, 13 sp on 18 sp.
* `labelLarge`: the labels of cloth buttons and of segmented buttons. Crimson Pro 600, 15 sp, in capitals spaced 0.14 em.
* `labelMedium`: text buttons on a bar, the snackbar's action, and Close behind a swiped row. Crimson Pro 600, 14 sp, in capitals spaced 0.12 em.
* `labelSmall`: section labels. Crimson Pro 600, 13 sp on 18 sp, in capitals spaced 0.16 em.

The editor's text is drawn by its own paints rather than by `Typography`:

* Markdown and MDX are set in Source Serif 4 at 16 sp, with bold at 600, on rows 24 sp high, so that a row is the same height whatever its spans hold.
* Code within them, spans and fences alike, is IBM Plex Mono at 0.9 of the text's size, 14.4 sp, at which it looks the same size as the serif beside it; bold code is SemiBold.
* Every other file is IBM Plex Mono at 16 sp, on rows 22 sp high.
* Line numbers have tabular lining figures (`tnum`, `lnum`), so that every digit is as wide as the others.

### Shape

* Buttons, fields, menus, and the snackbar have corners of 2 dp, which is `Shapes.extraSmall`. Material's buttons are otherwise fully rounded, so they take this shape explicitly.
* Bars, rows, and the editor are square. The switch's track and thumb, and the discs of the cursor's and the selection's handles, are fully round.

### Depth

The paper is flat, and the cloth padded, as Materials describes. Nothing uses Material's tonal elevation, and the only shadows are these, each in `shadow` unless it says otherwise:

* A menu casts a shadow 8 dp down, blurred over 22 dp.
* The snackbar casts a shadow 2 dp down, blurred over 6 dp.
* A cloth button on the paper casts a shadow 1 dp down, blurred over 2 dp.
* A swiped row's trailing edge has a 1 dp line of black at 12%, and a shadow 3 dp across, blurred over 6 dp.
* A pressed control on the cloth sinks: its ground darkens with black at 22%, and an inner shadow of black at 40% falls 1 dp down, blurred over 3 dp. On the paper, a pressed control is drawn on `shade` instead.

### Iconography

* Icons are Material Icons' paths, under the Apache License 2.0, as `Icons.kt` draws them: 24 dp, in 48 dp targets. Open line, which Material has no icon for, is drawn in the same grid: a pilcrow, with 2 dp stems and a solid bowl, above `expand_more`'s chevron, for a line break that goes in below.
* On the paper, icons are in `onSurfaceVariant`, as in the picker's rows. On the cloth they are stamped in `gilt`, or in `burnished` when they cannot be used.

### Materials

The paper is flat `surface`, with no texture. It is the window's background, so neither the screens nor the editor draw any of their own.

The cloth is padded oxblood leather, raised above the paper and lit from above, with no texture. Every piece of cloth, whether a bar, a cloth button, a chosen segment, or the cloth beneath a swiped row, is drawn the same way, whatever its height:

* Its ground darkens from top to foot: #7C0A06 at the top, #770804 at 35% of its height, #6A0503 at 80%, and #5C0402 at the foot.
* A soft shadow lies along its foot, as an inner shadow of black at 22% raised 3 dp and blurred over 6 dp would cast.
* A 1 dp line of warm light, #FFD6BE at 14%, runs along its top.
* A bottom bar's padding also catches the light just under the fillet: a 1 dp line of #FFD6BE at 16%, 6 dp from the bar's edge.

A pressed control sinks into the padding by darkening it, as Depth describes, so the padding shows through the press.

Gold is applied by stamping.

* A stamped icon or label is drawn in `gilt` over a copy of itself in black at 30%, 1 dp higher, so that the leaf sits in a shallow impression.
* A control that cannot be used is stamped the same way in `burnished`, the cloth pressed without leaf.
* A bar's edge, where its cloth meets the paper, has a 1 dp line of black at 30%, and 4 dp inside it a 1 dp fillet of `gilt` at 85% opacity, the width of the screen.

### Motion

Screens replace one another in a single frame, as `design.md` requires, and nothing within a screen animates either.

* Menus, the snackbar, the switch's thumb, and a segment's check appear in their final state at once. Menus, the snackbar, and segmented buttons are Rune's own, which do not animate, and Compose runs with an animation duration scale of 0, which finishes each animation in the frame it starts, the switch's thumb and a swiped row's settling among them.
* A press shows at once, as Depth describes. A custom `Indication` takes the place of Material's ripple.
* Scrolling and flinging move the text and the lists as in any Android list.

### Layout

* The top bar's cloth runs behind the status bar, whose icons are light on it in both themes. A bottom bar's cloth runs behind the navigation handle, which is light on it. Settings has no bottom bar, so its paper runs behind the handle, which is dark on the light paper and light on the dark.
* The top bar is 56 dp high below the status bar, or taller if the font scale makes its title and subtitle need more. The editor's bottom bar is 56 dp high, and Home's, the picker's, and the snippets' screens' are 72 dp, holding 48 dp buttons 12 dp from the edges and from each other.
* With line numbers on, 16 dp separate the gutter's numbers from the text, and hold the margin rule.

## Components

### Top bar

* The top bar is cloth, with the bar's edge and fillet along its bottom. It holds Back, as a stamped icon button; the title, in `titleMedium` and `onCloth`, on one line, cut short with an ellipsis; and the subtitle under it, in `bodySmall` italic and `onCloth`, which is always present.
* The picker's top bar, on its top level and every folder, ends with Close: the tab's ×, as a stamped icon button, after the title and subtitle, which are cut short before it. It is the same whatever the picker's bar holds.
* Home's top bar has no Back. Its title is in `titleLarge`, and it ends with the overflow menu's stamped icon button, after Update while Google Play has a newer version. Update is a text button whose label sits on the title's baseline, and the menu's dots are centred on the middle of Update's capitals, whether or not Update is shown, so that both read as part of the title's line and neither moves when the subtitle says something.

### Bottom bars

* A bottom bar is cloth, with the bar's edge and fillet along its top.
* The editor's bar holds nine stamped icon buttons, spaced evenly, their 48 dp targets side by side with no overlap. Home's and the picker's hold tooled buttons.
* What takes a bar's place, such as the progress of a save, a conflict, a slow open, the search field, or the field that names a new file, is drawn on the same cloth at the same height. What it says is in `bodyMedium` and `onCloth`, on one line cut short with an ellipsis, or on two where a message such as "Changed on OneDrive since opened" needs them beside its buttons. Its actions are tooled buttons or text buttons. Counts, such as "2 of 3", have tabular figures.
* A save's progress is a 3 dp track in `burnished`, filled with `gilt` as the save proceeds.

### Buttons

* A tooled button is how a `FilledTonalButton` looks on a bar: its label in `labelLarge` and `gilt`, inside a 1 dp `gilt` border, with no fill, at least 48 dp high. Open, New, Tabs, Create, New file here, the picker's Sign in, the Cancel beside a slow open, and the snippets' Add, Delete, Cancel, and Save are tooled buttons. Home's bar holds three, Open, New, and Tabs, sharing its width, as a snippet's edit screen holds Delete, Cancel, and Save.
* A cloth button is how a `FilledTonalButton` looks on the paper: a piece of cloth 40 dp high, in a 48 dp target, with its label in `labelLarge` and `gilt`, and a shadow. Settings' Sign in, Sign out, and Check, and a snippet's Cursor here, Date here, and the Add beside its field for another type, are cloth buttons.
* A text button is how a `TextButton` looks on a bar: its label in `labelMedium` and `gilt`, with no border, 48 dp high. Home's Update, and the editor's Cancel, Save as, Reload, Resolve, Save anyway, and Done, which appear in place of its bar, are text buttons, as is the snackbar's Undo, in `inversePrimary`. A text button that cannot be used now, as Resolve can be, keeps its place, its label stamped in `burnished`.
* Pressed, a button sinks. Disabled, its label and border are stamped in `burnished`, and it keeps its place.

### Stamped icon buttons

* A stamped icon button is a 24 dp icon stamped in `gilt`, in a 48 dp target. Back, the picker's Close, Home's overflow menu, the editor's bar's actions, the + after its tabs, and the previous and next arrows beside a search are stamped icon buttons.
* Pressed, it sinks within a 48 dp circle. Disabled, it is stamped in `burnished`, in its place.

### List rows

* A row on Home has the name, in `bodyLarge` and `onSurface`, over the detail, in `bodySmall` and `onSurfaceVariant`. A document's state within the detail, such as Unsaved edits or Saving…, is in `primary` italic, so that it stands apart from the folder. A file open in a tab has Open after its name, 12 dp from it, in capitals in `labelSmall` and `primary`; a long name is cut short before it, so that Open always shows.
* A row in the picker has a 24 dp icon in `onSurfaceVariant`, then the name over a detail of up to two lines. A recent folder's row on Home is drawn the same way, with a folder icon for a folder in OneDrive and a phone for one on the phone, and a detail of one line.
* A snippet's row has its trigger, in `bodyLarge` and `onSurface` in IBM Plex Mono; below it its text, on one line cut short with an ellipsis, in `bodySmall` and `onSurfaceVariant` in IBM Plex Mono, with its marks drawn as a snippet's marks are (see Text field); and below that its file types, in `bodySmall` and `onSurfaceVariant`.
* Settings' Snippets row has its name over the triggers, in `bodySmall` and `onSurfaceVariant` in IBM Plex Mono, and ends with a 24 dp chevron pointing to the end, in `onSurfaceVariant`, since it opens a screen of its own. A row with a switch, such as Line numbers, may have a detail below its name in `bodySmall` and `onSurfaceVariant`, as Only at the start of a line has.
* Rows have no dividers. A pressed row, and a row being opened or listed, is drawn on `shade`.

### Tabs

* The editor's tabs are a row 48 dp high under its title, on the same cloth, above the cloth's edge. The tab shown is paper: from 8 dp below the top of the row to the page, with corners of 3 dp at its top and a 1 dp border in `onSurfaceVariant` along its top and sides, and no edge between it and the page. Its name is in `onSurface`, its mark in `primary`, and its × in `onSurfaceVariant`, or `outline` while disabled. Every other tab is cloth, with its name, mark, and × stamped in `gilt`, its × `burnished` while disabled, and a 1 dp hairline of `gilt` at 32%, 16 dp high, between two such tabs.
* A tab has, from its start, 8 dp in, a mark 14 dp wide whether or not there is one: a dot 7 dp across for unsaved edits, a diamond 6 dp across drawn in a 1.5 dp line for edits to check, or a 14 dp hourglass while the document opens or reloads. Then the name, in `bodyMedium`, at most 136 dp wide and cut short with an ellipsis, in italic for a document not yet opened again after Android killed Rune; then an 18 dp ×, centred in the tab's face, in a target 48 dp square, the full height of the row.
* A tab whose document is being saved has a 3 dp line along its top, 11 dp below the top of the row and 10 dp in from each side: on cloth, `burnished` filled with `gilt` as far as the save has come; on the tab shown, `outlineVariant` filled with `primary`.
* After the tabs, fixed at the row's end while the tabs scroll beside it, + is a stamped icon button, the 24 dp plus stamped in `gilt` in a 48 dp target.

### Section labels

* Home's section labels, Recent files and Recent folders, and the labels above the parts of a snippet's edit screen, Trigger, Text, and File types, are in `labelSmall` and `primary`. The kept journals above them have no label, since each row says "Edits not put back".
* Recent files and Recent folders can be collapsed, so a tap anywhere along the label's row, at least 48 dp high, collapses or shows the section. The row ends with a 24 dp chevron in `onSurfaceVariant`, pointing up while the section is shown and down while it is collapsed. A collapsed section's label is followed by its count, 6 dp after it, in `labelSmall` and `onSurfaceVariant`, with lining figures and without the label's letter spacing. A pressed label's row is drawn on `shade`.

### Text field

* A text field is a paper label set into the cloth: `surface`, with an inner shadow along its top, of black at 35% falling 1 dp and blurred over 2 dp, and a 1 dp light edge below it, of #FFD6BE at 17%.
* In the dark theme the label also has a 1 dp border in `onSurfaceVariant`, at 4.0:1 on the cloth, since black paper is only 1.5:1 against it.
* Its text is in `bodyLarge` and `onSurface`, 12 dp in from its start, with the caret in `primary` and selected text on `selection`. It is 40 dp high in the search bar and 48 dp in the bar that names a new file.
* A name the field refuses tints its paper with `errorGround` and gives it a 2 dp border in `error`, inside its edge.
* A text field on the paper, as in a snippet's edit screen, is a well in the page: `surface`, with the same inner shadow along its top, and a 1 dp border in `paperFieldBorder`, which is `outline` in the light theme, at 3.4:1, and `onSurfaceVariant` in the dark, at 6.0:1, since `outline` there is only just clear of 3:1 against the black paper. Its text is IBM Plex Mono at 16 sp on 22 sp, since what it holds is typed into documents as it is, 12 dp in from each edge. A snippet's text field is at least 120 dp high and grows with its lines, and the field for another type is 160 dp wide, with Other type in `onSurfaceVariant` while it is empty.
* A snippet's marks are drawn in `primary` wherever they show: in its text field, its row, and the line below the field that explains them. The cursor's mark is kept and typed as `‸`, which no bundled font has, and which the system's fallback draws small and below the baseline. On screen each `‸` is drawn as `│` instead, one character for one, in IBM Plex Mono at 600: a bar the full height of the line, like the editor's caret, and a character that is rarely typed, unlike `|`, which Markdown tables use. Source Serif 4 has no `│`, so the bar is set in IBM Plex Mono even in serif text. Both marks keep the text's size and baseline, so a line holding one is no taller than any other.
* What a field on the paper is for is said below it, in `bodySmall` and `onSurfaceVariant`; what it refuses takes that line's place, in `error`, and the field has the 2 dp border in `error`.

### Search bar

* The search bar takes the editor's bar's place, on the same cloth. It holds the text field, 40 dp high, filling the width left by the rest; the count, at least 72 dp wide; Previous and Next, as up and down arrows; and Close, the ×. The arrows and Close are stamped icon buttons.
* Match Case, Whole Word, and Regular Expression are set into the end of the field, inside its edge: VS Code's labels, `Aa` and `ab` in Source Serif 4 at 500, `ab` over a 1.5 dp bracket, and `.*` in IBM Plex Mono at 600, each 30 dp square in a 48 dp target. Off, a label is `onSurfaceVariant`; on, it is `primary`, on `shade` inside a 1 dp border in `primary`.
* The count is in `bodyMedium` and `onCloth`, centred, with tabular figures. While the search is still going it is italic, at 80% opacity.
* While a file of 1 MB or more is being searched, a 3 dp line along the foot of the field shows how much: a track in `burnished` at 50%, filled with `primary`.
* A pattern that does not compile, or a search that stops short, tints the field with `errorGround` and gives it the 2 dp border in `error`, as a refused name does.

### Type chips

* A snippet's file types are chips that wrap onto as many lines as they need, 8 dp apart: each 40 dp high in a 48 dp target, at least 48 dp wide, with corners of 2 dp. A chip not chosen is paper with a 1 dp border of `outline`, its label in `onSurface`; a chosen chip is cloth, with its label and a 16 dp check stamped in `gilt`. Every chip keeps room for the check, so that no chip moves when one is chosen. A type's label is IBM Plex Mono at 15 sp, as it is typed; All files is in `labelLarge` capitals. A pressed chip sinks if it is cloth, and is drawn on `shade` if it is paper.

### Switch

* The switch is Material's `Switch`. On, its track is `cloth` and its thumb `gilt`; off, its track is `surface`, with its border and thumb in `outline`. It moves from one to the other at once.

### Segmented buttons

* A segmented button is Rune's own, drawn as its other buttons are: segments side by side, one of them chosen, in a 1 dp border of `outline` that also divides them, at 3.4:1 and 3.7:1 on the paper. Settings' Theme is one, below its label and as wide as the row, so that labels in capitals have room.
* The chosen segment is cloth, with its label and a check stamped in `gilt`, at 5.4:1. The others are paper, with their labels in `onSurface`. Labels are in `labelLarge`. The row is 40 dp high, in 48 dp targets, with corners of 2 dp at its ends.
* Every segment keeps room for the check, so that no label moves when it is chosen. The check is needed in the dark theme, where the cloth is only 1.5:1 against the paper.
* A pressed segment sinks if it is cloth, and is drawn on `shade` if it is paper.

### Menus

* A menu is `surfaceContainer`, with a 1 dp edge in `outlineVariant` and a shadow. Its items are in `bodyLarge` and `onSurface`, each 48 dp high, and a pressed item is drawn on `shade`. A disabled item keeps its place, in `outline`, at 3.8:1 and 3.3:1 on `surfaceContainer`, against the ink's 14.6:1 and 11.5:1.
* A menu lies below the button that opens it, or above it where there is no room below, as for the editor's bar, with its end at the button's end.

### Snackbar

* The snackbar is `inverseSurface`, with a shadow, 8 dp above the bottom bar and 12 dp in from each side. In the editor it lies over the foot of the text, which keeps its size, and on the snippets' list over the foot of the list. Settings has no bottom bar, so there it lies 8 dp above the foot of the screen, over the rows. Its message is in `bodyMedium` and `inverseOnSurface`, and its action a text button in `inversePrimary`, unstamped, which sinks when pressed as a button on the cloth does.

### Swiped row

* A row swiped aside slides off the cloth beneath it: the background is `errorContainer`, with what the swipe does, Close for a document or kept journal and Remove for a recent file or folder, in `labelMedium` and `onErrorContainer`, 16 dp from the end. The row keeps its paper, has the swiped row's shadow along its trailing edge, and carries its text with it, clipped at the edge of the screen.

### The editor's text

* The text is drawn on the paper, in `onSurface`, in the faces and rows that Typography gives.
* Headings keep the text's size, and are 600 in `heading`, with their `#` marks. Emphasis is italic, and strong emphasis 600.
* Code spans and fenced code are in `code` and IBM Plex Mono. A fence's backtick lines are in `muted`, and its language name in `code`.
* Links are in `link`, with their destinations in `muted`. List and quote markers are in `marker`; HTML and JSX tags, MDX's `import` and `export` lines, which are monospaced, and `{expressions}` are in `markup`.
* Front matter, table pipes and delimiter rows, thematic breaks, and comments are in `muted`, and HTML comments are also italic.
* `TokenStyles` maps each kind of token to its style.

### Gutter and margin rule

* Line numbers are in `onSurfaceVariant`. While the editor has focus, the number of the line holding the cursor is in `onSurface`.
* The margin rule is two vertical 1 dp lines in `marginRule`, 2 dp apart, starting 5 dp after the right edge of the numbers. It runs the full height of the text view, and does not scroll with the text.
* Without line numbers there is no gutter and no margin rule.

### Cursor, selection, and search matches

* The caret is 2 dp wide, the full height of its row, in `primary`. Its handle, shown after a tap, is a 2 dp stem 10 dp long below the row, ending in a 20 dp disc, in `primary`.
* Selected text is drawn on `selection`. Each selection handle is the same stem and disc, at its end of the selection.
* A search match is drawn on `match`, and the current match on `currentMatch`, with its text in `onCurrentMatch`.
* Beside the scrollbar, along the track the middle of its thumb runs on, each 2 dp of the track that holds a match has a 5 by 2 dp mark in `matchTick`, against the view's right edge, and the current match has a 6 by 3 dp mark in `primary`.
* The scrollbar's thumb is `outline`.
* The floating toolbar that offers Cut, Copy, and Paste over a selection is the system's, drawn in the system's colours, and so is the chip that offers snippets at the cursor.

### Conflicts

* A conflict's strip runs the width of the view, 48 dp high, on `surfaceContainer` between hairlines of `outlineVariant`. "Conflict 2" is in `onSurfaceVariant`, Source Serif 4 italic at 14 sp, where the text starts; Yours, Theirs, and Both end it, in `primary`, Crimson Pro 600 at 14 sp in capitals spaced 0.12 em, 9 dp either side of each. The strip the previous and next arrows last showed is shaded with `shade`, with a 3 dp bar of `primary` at its start.
* The user's lines are on `yours`, with a 3 dp bar of `primary` at the view's left edge. The other side's lines are on `theirs`, with a 3 dp bar of `tertiary`, under their caption, "On OneDrive", in `tertiary`, Crimson Pro 600 at 12 sp in capitals spaced 0.16 em, and set as the text is, in `onSurface`, without line numbers. 6 dp of paper follow them.
* A line a merge brought in has a 3 dp bar 2 dp from the view's left edge, in `tertiary`, and a line of a settled conflict one in `primary`, each 3 dp short of its row's top and bottom.
* The margin rule is drawn over the strip and the grounds.

## Accessibility

* Text has a contrast of at least 4.5:1 on its ground, and icons and other user interface, such as a button's border, the switch, and the scrollbar's thumb, at least 3:1. A disabled control is held to 3:1 too, so that a control that cannot be used now can still be found.
* On the cloth, contrast is measured against `cloth`, the middle of its padding, and must also clear these minimums against the padding's lightest tone, #7C0A06.
* A disabled control differs from a live one in hue, not only in lightness. A tone that clears 3:1 on the cloth is close to gilt in lightness, so `burnished` is rose where `gilt` is yellow.
* File names keep 1, l, and I, and 0 and O, distinct: Source Serif 4 at 16 sp in rows, Crimson Pro at 600 and 21 sp in titles, and IBM Plex Mono. A face that replaces any of them must pass the same test with "Ch1-Seq1.mdx Il1 0O" at the size it is used.
* Where two highlight colours are close, a second cue separates them: comments are italic, and headings bold.
* A control that has focus from a hardware keyboard shows it with a 2 dp outline, in `gilt` on the cloth and in `primary` on the paper.
* Touch targets are at least 48 dp square, as `design.md` requires.

## Themes

* Settings' Theme chooses the light theme, the dark theme, or System, the default, which follows the phone. The launcher icon, and its copy on the splash screen, follow the phone whatever Rune's setting, since Android draws them.
* The light theme is cream paper printed in ink, with headings and links in oxblood. The dark theme is black paper written in cream, with headings and links in gold, and markers in a red lifted for the black paper, so that a long log reads in cream at 12.9:1 on warm black.
* The cloth, its gold and cream, `burnished`, and the stamping are the same in both themes.

## Code in fences (proposal)

None of this is built. Rune draws every fence's contents in `code`, whatever its language.

The proposal is that a fence in a language Rune knows, such as Python, Rust, or C#, is set on an ink base and highlighted by kind of token, while code spans, and fences with no language or one Rune does not know, stay in `code`. It needs a lexer for each language, run on the lines of a fence, which the line lexer already delimits. Two colours are added to Rune's own tokens: `verdigris`, a blue-green, and `murex`, a reddish purple.

Each kind of token, with its colour and its contrast on the paper, light then dark:

* Plain code, operators, and punctuation, and an interpolation within a string, such as `{name}` in a Python f-string or C#'s `$"…{x}…"`: `onSurface`, 13.4:1 and 12.9:1.
* Keywords: `primary`, 9.3:1 and 8.1:1.
* Strings and characters: `verdigris`, light #26736C, 4.7:1; dark #8AC7B7, 9.3:1.
* Numbers and constants, such as `True`, `None`, `true`, `null`, Rust's `Some` and `None`, and the names of constants: `tertiary`, 8.1:1 and 8.6:1.
* Function names, types, classes, traits, and structs: `secondary`, 5.6:1 and 6.9:1.
* Comments, including doc comments and Python's docstrings, in italic: `onSurfaceVariant`, 5.3:1 and 6.0:1.
* Decorators, attributes such as `#[derive(…)]` and `[Serializable]`, macros such as `println!`, lifetimes, and built-ins: `murex`, light #5D284B, 9.5:1; dark #B280A6, 5.6:1.

For normal vision, the closest pair is function names against comments in light, a CIEDE2000 difference of 16, which the comments' italic separates. `verdigris` and `murex` are a blue-green and a reddish purple so that, under deuteranopia, strings stay apart from comments and attributes from numbers. Under deuteranopia every pair then differs by at least 12, except two pairs among the colours the rest of the look already uses: keywords against function names in light, at 9.5, and function names against comments in dark, at 8.2, which italic again separates.
