# AGENTS.md

Rune is an Android text editor for Markdown and MDX, built to open very large files. Read `docs/design.md` for the design and architecture.

## Repository Guidance

- `:core` holds the storage and keyboard-window code, pure Kotlin. `:app` holds the editor view (`editor/`), the open documents and their files (`documents/`), and the Compose screens.
- The editor view never reads storage on the main thread while it draws: it lays out inside `PageCache.whileDrawing`, where a page not yet read, of any original, throws `PageNotReadyException`, and lays out again when the page arrives. Code that reads the document to draw or move must go through the view's `reading` guard.
- `README.md` describes the flavours and how to install `dev` and open files by path. Only `dev` reads the launch extras (`LaunchExtras.kt`) and answers the debug receiver (`app/src/dev/.../DebugReceiver.kt`), whose comments list the extras and commands.
- The app logs to logcat with tag `Rune`, each line prefixed `RUNE`. `adb shell setprop log.tag.RuneIC DEBUG` logs every call the keyboard makes.
- `scripts/publish.ps1` publishes prod to Google Play (see README). The rest of `scripts/` drives the emulator over adb: `make-test-files.sh` builds the large test files in `/sdcard/Download/rune-test`, `gboard.sh` taps Gboard's keys, `measure-open.sh` and `measure-scroll.sh` time opening and scrolling, and `measure-copy.sh` times the copy that opening makes. `glide.ps1` glides through the emulator console, which leaves Gboard in handwriting mode until the emulator restarts.
- Test on the `Rune_Pixel10ProXL` AVD, which matches the phone's display. Its SDK root is `C:\Users\<user>\Android-Play`, so set `ANDROID_HOME` and `ANDROID_SDK_ROOT` to it before starting the emulator. Always start the emulator with `-no-audio`, headless or not: without it the emulator opens an audio stream to the host, which makes the PC's speakers pop. Set `ANDROID_SERIAL` before any adb command, and never install on a physical phone without the maintainer's agreement.
- Never run `scripts/publish.ps1`, or anything else that talks to Google Play, without the maintainer's agreement.

## Build Commands

`README.md` has the build, check, and install commands. Measurements need the minified `installDevRelease`. Run `./gradlew check` before handing work off.

## CI

`.github/workflows/ci.yml` runs `./gradlew check` on Linux for pull requests, except those that change only documentation or scripts. It restores Gradle User Home from an entry saved by a run on `main`, which runs only when the build scripts, `gradle.properties`, the version catalogue, the wrapper, or the workflow change. GitHub evicts a cache entry unused for a week; after that, or after a failed run on `main`, run the workflow by hand on `main` (`gh workflow run ci.yml --ref main`) to save a new one.
