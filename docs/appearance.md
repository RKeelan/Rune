# Rune's appearance

Rune's look is Cloth and Paper: the text sits on cream paper, and the controls the thumb uses sit on oxblood bookcloth stamped in gold, after the launcher icon's oxblood, gold, and cream. This document specifies it as tokens, foundations, and components, so that implementing it is a matter of mapping them onto Compose's `MaterialTheme` and the editor view's paints.

Rune does not draw this look yet: it still uses Material 3's dynamic colours and Roboto.

The rules about appearance that concern behaviour rather than the look, such as the size of text, the size of touch targets, nothing moving as state changes, and the font following the file type, are in the Appearance section of [`design.md`](design.md).

## Principles

* Paper is for reading and writing, and cloth for pressing. The text, the lists, and the top of each screen are paper; the bars at the bottom, where the thumb works, are cloth, and everything on them is stamped in gold.
* The document reads at least as well as it would in a plain editor. Textures are faint enough to stop being noticed after a minute of reading, and nothing decorative crosses the text.
* Depth appears only where it explains something: a press sinks into the cloth, a menu lies above the page, and a swiped row lifts off the cloth beneath it.
* Nothing animates. Every state is drawn in its final form in a single frame.
* The two themes share the binding and differ in the paper. The light theme is cream paper printed in ink; the dark theme is black paper written in cream and gold. The cloth, its gold, and its stamping are the same in both.

## Foundations

### Colour

Colours are tokens named by their role. Most are roles of Material 3's `ColorScheme`, so that the theme is a pair of `ColorScheme`s passed to `MaterialTheme`. The rest are Rune's own, for roles no Material role fits; they are provided beside the `ColorScheme`, for instance as a `RuneColours` class in a `CompositionLocal`, and the editor view's `EditorColours` and `HighlightColours` take their values from both.

Each token gives its light value, then its dark value, with the contrast of the role on the ground it sits on. Contrast on the cloth is measured on the cloth as drawn, with its weave: first against the weave's average colour, then against its lightest twentieth of threads.

#### Paper and ink

* `background` and `surface`: the paper. Light #F2EBDC, dark #1C1614.
* `surfaceContainer`: paper lifted above the page, for menus. Light #F9F5EC, dark #28201D. Ink on it is 14.6:1 and 11.5:1.
* `onSurface`: the ink, for text and for the icons in the top bar. Light #2A201B, 13.4:1; dark #E4DAC6, 12.9:1.
* `onSurfaceVariant`: muted ink, for subtitles, details, line numbers, and the picker's icons. Light #6B5D52, 5.3:1; dark #A29483, 6.0:1.
* `outline`: the switch when it is off, and the scrollbar's thumb. Light #8A7B6E, 3.4:1; dark #7E7062, 3.7:1.
* `outlineVariant`: hairlines that only divide, such as the rule under the top bar and the edge of a menu. Light #DCD0BB, dark #3A302B. They are decorative, and held to no contrast.
* `primary`: headings, links, section labels, a document's state on Home, the caret, and the selection handles. Light oxblood #7F0000, 9.3:1; dark gold #D4A843, 8.1:1. `onPrimary` is the paper, at the same contrasts.
* `secondary`: list and quote markers, HTML and JSX tags, MDX's `import` and `export` lines, and `{expressions}`. Light bronze #7A5612, 5.6:1; dark rose #D98D7D, 6.9:1.
* `tertiary`: code, in manuscript blue. Light #2E4374, 8.1:1; dark #A2B4DD, 8.6:1.
* `error`: light vermilion #A8301C, 5.7:1; dark #EE8C72, 7.3:1. `onError` is the paper.
* `inverseSurface`, `inverseOnSurface`, and `inversePrimary`: the snackbar. Light #2A201B, with #ECE4D2 at 12.6:1 and #D4A843 at 7.2:1; dark #E4DAC6, with #2A201B at 11.5:1 and #7F0000 at 8.0:1.

#### Cloth

These are the same in both themes.

* `cloth`, which is also `primaryContainer`, `secondaryContainer`, and `errorContainer`: oxblood bookcloth, #730603. Material components that fill with a container colour, such as `FilledTonalButton` and the background of a swiped row, are therefore cloth.
* `gilt`, which is also `onPrimaryContainer`, `onSecondaryContainer`, and `onErrorContainer`: gold leaf, #D4A843, for whatever on the cloth can be pressed. 5.3:1, and 4.7:1 on the lightest threads.
* `onCloth`: cream, #ECE4D2, for what a bar says as distinct from what it does, such as "Saving… 3 s". 9.3:1, and 8.1:1 on the lightest threads.
* `burnished`: dusty rose, #B9877B, for a control on the cloth that cannot be used now. 3.8:1, and 3.3:1 on the lightest threads. It is only 1.4:1 from gilt in lightness, and is told from it by hue, rose rather than yellow, and by having half gilt's saturation.

#### Marks in the text

These are Rune's own.

* `marginRule`: the double rule beside the line numbers. Light `primary` at 34% opacity; dark `secondary` at 30%. It is decorative.
* `selection`: the ground of selected text. Light `primary` at 22%, on which ink is 8.6:1; dark gilt at 30%, 7.0:1.
* `match`: the ground of a search match. Gilt at 32% in light, on which ink is 11.1:1, and at 26% in dark, 7.7:1.
* `currentMatch` and `onCurrentMatch`: the match the search is on. Light gilt at 70% under ink, 8.7:1; dark solid gilt under text in the paper's colour, 8.1:1.
* `shade`: the ground of a row that is pressed, or that is being opened or listed. `onSurface` at 8%, on which muted ink is 4.6:1 in light and 5.0:1 in dark.
* `shadow`: the colour shadows are drawn in. Light #28140A at 24%, dark black at 50%.

#### Highlighting and the editor

The six colours of `HighlightColours` map onto the scheme: `heading` and `link` are `primary`, `code` is `tertiary`, `marker` and `markup` are `secondary`, and `muted` is `onSurfaceVariant`.

`EditorColours` maps the same way: the text is `onSurface` on `surface`, with the paper's grain; the caret and handles are `primary`; the selection is `selection`; the scrollbar's thumb is `outline`; line numbers are `onSurfaceVariant`, and the number of the cursor's line `onSurface`; and the margin rule is `marginRule`.

### Typography

Three families, each under the SIL Open Font License 1.1, are bundled in the APK. The files come from the google/fonts repository:

* Source Serif 4, a book face whose x-height keeps 16 sp legible: `ofl/sourceserif4/SourceSerif4[opsz,wght].ttf` and `SourceSerif4-Italic[opsz,wght].ttf`, used at weights 400 and 600, roman and italic, with the optical size set to the text's size.
* Crimson Pro, the launcher icon's face: `ofl/crimsonpro/CrimsonPro[wght].ttf`, used at weight 600.
* IBM Plex Mono: `ofl/ibmplexmono/IBMPlexMono-Regular.ttf`, `IBMPlexMono-Italic.ttf`, and `IBMPlexMono-SemiBold.ttf`.

The variable files may be bundled whole or instanced to the weights used. The licence requires every copy of a font to carry it, so each family's `OFL.txt`, from the same directory, ships with its files. CJK and emoji fall back to the system's Noto fonts.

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
* Bars, rows, and the editor are square. The switch's track and thumb, and the discs of the selection handles, are fully round.

### Depth

Paper and cloth are flat. Nothing uses Material's tonal elevation, and the only shadows are these, each in `shadow` unless it says otherwise:

* A menu casts a shadow 8 dp down, blurred over 22 dp.
* The snackbar casts a shadow 2 dp down, blurred over 6 dp.
* A cloth button on the paper casts a shadow 1 dp down, blurred over 2 dp.
* A swiped row's trailing edge has a 1 dp line of black at 12%, and a shadow 3 dp across, blurred over 6 dp.
* A pressed control on the cloth sinks: its ground darkens with black at 22%, and an inner shadow of black at 40% falls 1 dp down, blurred over 3 dp. On the paper, a pressed control is drawn on `shade` instead.

### Iconography

* Icons are Material Icons' paths, under the Apache License 2.0, as `Icons.kt` draws them: 24 dp, in 48 dp targets.
* On the paper, icons are in `onSurface` in the top bar and in `onSurfaceVariant` in the picker's rows. On the cloth they are stamped in `gilt`, or in `burnished` when they cannot be used.

### Materials

The paper has a grain, drawn as a tiled bitmap behind every screen and behind the editor's text, which costs the editor one rectangle a frame.

* The tile is 220 dp square, of fractal noise in two octaves at a base frequency of 0.85 per dp. For a noise value n, a speck's opacity is 1.3n − 0.55, clamped to between 0 and 1 and scaled by 0.26, in light, and 1.3n − 0.58, clamped and scaled by 0.10, in dark. The specks are #52381F in light and #FFEDD9 in dark.

The cloth is woven, drawn as one tiled bitmap 180 dp square, the length at which its parts all repeat.

* The weft is a horizontal line 1 dp thick every 3 dp, in black at 14%, and the warp a vertical line 1 dp thick every 3 dp, in #FFCDB9 at 5.5%.
* Over them lies a noise tile in two octaves, at a base frequency of 0.55 per dp across and 0.9 down, whose specks are #FFDBC7 at (1.4n − 0.62) × 0.16.
* Its average colour is #720D0A. The contrasts given for the cloth are measured against that and against its lightest twentieth.

Gold is applied by stamping.

* A stamped icon or label is drawn in `gilt` over a copy of itself in black at 30%, 1 dp higher, so that the leaf sits in a shallow impression.
* A control that cannot be used is stamped the same way in `burnished`, the cloth pressed without leaf.
* A bar's top edge has a 1 dp line of black at 30%, and 4 dp below it a 1 dp fillet of `gilt` at 85% opacity, the width of the screen.

### Motion

Screens replace one another in a single frame, as `design.md` requires, and nothing within a screen animates either.

* Menus, the snackbar, the switch's thumb, and a segment's check appear in their final state at once. `DropdownMenu`'s and `Switch`'s animations are turned off.
* A press shows at once, as Depth describes. A custom `Indication` takes the place of Material's ripple.
* Scrolling and flinging move the text and the lists as in any Android list.

### Layout

* The paper runs behind the status bar, whose icons are dark on the light paper and light on the dark. A bottom bar's cloth runs behind the navigation handle, which is light on it.
* The top bar is 56 dp high. The editor's bottom bar is 56 dp high, and Home's and the picker's are 72 dp, holding 48 dp buttons 12 dp from the edges and from each other.
* With line numbers on, 16 dp separate the gutter's numbers from the text, and hold the margin rule.

## Components

### Top bar

* The top bar is paper. It holds Back, as an icon button in `onSurface`; the title, in `titleMedium` and `onSurface`, on one line, cut short with an ellipsis; and the subtitle under it, in `bodySmall` italic and `onSurfaceVariant`, which is always present. A 1 dp rule in `outlineVariant` runs along its bottom.
* Home's top bar has no Back. Its title is in `titleLarge`, and it ends with the overflow menu's icon button.
* A pressed icon button is drawn on `shade` within a 48 dp circle.

### Bottom bars

* A bottom bar is cloth, with the bar's edge and fillet along its top.
* The editor's bar holds seven stamped icon buttons, spaced evenly. Home's and the picker's hold tooled buttons.
* What takes a bar's place, such as the progress of a save, a conflict, a slow open, the search field, or the field that names a new file, is drawn on the same cloth at the same height. What it says is in `bodyMedium` and `onCloth`, on one line cut short with an ellipsis, or on two where a message such as "Changed on OneDrive since opened" needs them beside its buttons. Its actions are tooled buttons or text buttons. Counts, such as "2 of 3", have tabular figures.
* A save's progress is a 3 dp track in `burnished`, filled with `gilt` as the save proceeds.

### Buttons

* A tooled button is how a `FilledTonalButton` looks on a bar: its label in `labelLarge` and `gilt`, inside a 1 dp `gilt` border, with no fill, at least 48 dp high. Open, New, Create, New file here, the picker's Sign in, and the Cancel beside a slow open are tooled buttons.
* A cloth button is how a `FilledTonalButton` looks on the paper: a piece of cloth 40 dp high, in a 48 dp target, with its label in `labelLarge` and `gilt`, and a shadow. Settings' Sign in and Sign out are cloth buttons.
* A text button is how a `TextButton` looks on a bar: its label in `labelMedium` and `gilt`, with no border, 48 dp high. The editor's Cancel, Overwrite, Save anyway, and Done, which appear in place of its bar, are text buttons, as is the snackbar's Undo, in `inversePrimary`.
* Pressed, a button sinks. Disabled, its label and border are stamped in `burnished`, and it keeps its place.

### Stamped icon buttons

* A stamped icon button is a 24 dp icon stamped in `gilt`, in a 48 dp target. The bar's actions, and the previous and next arrows beside a search, are stamped icon buttons.
* Pressed, it sinks within a 48 dp circle. Disabled, it is stamped in `burnished`, in its place.

### List rows

* A row on Home has the name, in `bodyLarge` and `onSurface`, over the detail, in `bodySmall` and `onSurfaceVariant`. A document's state within the detail, such as Unsaved edits or Saving…, is in `primary` italic, so that it stands apart from the folder.
* A row in the picker has a 24 dp icon in `onSurfaceVariant`, then the name over a detail of up to two lines.
* Rows have no dividers. A pressed row, and a row being opened or listed, is drawn on `shade`.

### Section labels

* Home's section labels, Open and Recent, are in `labelSmall` and `primary`.

### Text field

* A text field is a paper label set into the cloth: `surface` with the paper's grain, with an inner shadow along its top, of black at 35% falling 1 dp and blurred over 2 dp, and a 1 dp light edge below it, of #FFD6BE at 17%.
* In the dark theme the label also has a 1 dp border in `onSurfaceVariant`, at 4.0:1 on the cloth, since black paper is only 1.5:1 against it.
* Its text is in `bodyLarge` and `onSurface`, 12 dp in from its start, with the caret in `primary` and selected text on `selection`. It is 40 dp high in the search bar and 48 dp in the bar that names a new file.
* A name the field refuses gives it a 2 dp border in `error`, inside its edge.

### Switch

* The switch is Material's `Switch`. On, its track is `cloth` and its thumb `gilt`; off, its track is `surface`, with its border and thumb in `outline`. It moves from one to the other at once.

### Segmented buttons

* A segmented button is Material's `SingleChoiceSegmentedButtonRow`: segments side by side, one of them chosen, in a 1 dp border of `outline` that also divides them, at 3.4:1 and 3.7:1 on the paper. Settings' Theme is one, below its label and as wide as the row, so that labels in capitals have room.
* The chosen segment is a flat fill of `cloth`, with its label and a check stamped in `gilt`, at 5.4:1. The others are paper, with their labels in `onSurface`. Labels are in `labelLarge`. The row is 40 dp high, in 48 dp targets, with corners of 2 dp at its ends.
* Every segment keeps room for the check, so that no label moves when it is chosen. The check is needed in the dark theme, where the cloth is only 1.5:1 against the paper.
* A pressed segment sinks if it is cloth, and is drawn on `shade` if it is paper.

### Menus

* A menu is `surfaceContainer` with the paper's grain, a 1 dp edge in `outlineVariant`, and a shadow. Its items are in `bodyLarge` and `onSurface`, each 48 dp high, and a pressed item is drawn on `shade`.

### Snackbar

* The snackbar is `inverseSurface`, with a shadow, 8 dp above the bottom bar and 12 dp in from each side. Its message is in `bodyMedium` and `inverseOnSurface`, and its action a text button in `inversePrimary`.

### Swiped row

* A row swiped aside slides off the cloth beneath it: the background is `errorContainer`, with Close in `labelMedium` and `onErrorContainer`, 16 dp from the end. The row keeps its paper and grain, has the swiped row's shadow along its trailing edge, and carries its text with it, clipped at the edge of the screen.

### The editor's text

* The text is drawn on the paper, with its grain, in `onSurface`, in the faces and rows that Typography gives.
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

* The caret is 2 dp wide, the full height of its row, in `primary`.
* Selected text is drawn on `selection`. Each selection handle is a 2 dp stem 10 dp long below the row, ending in a 20 dp disc, in `primary`.
* A search match is drawn on `match`, and the current match on `currentMatch`, with its text in `onCurrentMatch`.
* The scrollbar's thumb is `outline`.

## Accessibility

* Text has a contrast of at least 4.5:1 on its ground, and icons and other user interface, such as a button's border, the switch, and the scrollbar's thumb, at least 3:1. A disabled control is held to 3:1 too, so that a control that cannot be used now can still be found.
* On the cloth, contrast is measured against the cloth as drawn, including its lightest threads, not against its flat colour.
* A disabled control differs from a live one in hue, not only in lightness. A tone that clears 3:1 on the cloth is close to gilt in lightness, so `burnished` is rose where `gilt` is yellow.
* File names keep 1, l, and I, and 0 and O, distinct: Source Serif 4 at 16 sp in rows, Crimson Pro at 600 and 21 sp in titles, and IBM Plex Mono. A face that replaces any of them must pass the same test with "Ch1-Seq1.mdx Il1 0O" at the size it is used.
* Where two highlight colours are close, a second cue separates them: comments are italic, and headings bold.
* A control that has focus from a hardware keyboard shows it with a 2 dp outline, in `gilt` on the cloth and in `primary` on the paper.
* Touch targets are at least 48 dp square, as `design.md` requires.

## Themes

* Settings' Theme chooses the light theme, the dark theme, or System, the default, which follows the phone. The launcher icon, and its copy on the splash screen, follow the phone whatever Rune's setting, since Android draws them.
* The light theme is cream paper printed in ink, with headings and links in oxblood. The dark theme is black paper written in cream, with headings and links in gold, and markers in a red lifted for the black paper, so that a long log reads in cream at 12.9:1 on warm black.
* The cloth, its gold and cream, `burnished`, the stamping, and the cloth's weave are the same in both themes. The paper's grain is darker specks on the cream paper and lighter specks on the black.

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
