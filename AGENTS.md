# AGENTS.md

Rune is an Android text editor for Markdown and MDX, built to open very large files. Read `docs/design.md` for the design and architecture.

## Repository Guidance

- `state/todo.md` lists known issues and wishes, and `state/investigation.md` records completed investigations. Keep them current if your change relies on them.
- `:core` holds the storage and keyboard-window code, pure Kotlin. `:app` holds the editor view (`editor/`), the open documents and their files (`documents/`), and the Compose screens. `:prototype` is the earlier emulator harness for `:core`.
- The editor view never reads storage on the main thread while it draws: it lays out inside `PagedSource.whileDrawing`, where a page not yet read throws `PageNotReadyException`, and lays out again when the page arrives. Code that reads the document to draw or move must go through the view's `reading` guard.
- The `prod` flavour is `com.rkeelan.rune`; the `dev` flavour, `com.rkeelan.rune.dev` ("Rune dev"), installs alongside it. Only `dev` reads the launch extras (`LaunchExtras.kt`) and answers the debug receiver (`app/src/dev/.../DebugReceiver.kt`), whose comments list the extras and commands. To open files by path, grant it `adb shell appops set com.rkeelan.rune.dev MANAGE_EXTERNAL_STORAGE allow`.
- The app logs to logcat with tag `Rune`, each line prefixed `RUNE`. `adb shell setprop log.tag.RuneIC DEBUG` logs every call the keyboard makes.
- `prototype/scripts/` drives the emulator over adb: `make-test-files.sh` builds the large test files in `/sdcard/Download/rune-test`, `gboard.sh` taps Gboard's keys, and `measure-open.sh` and `measure-scroll.sh` time opening and scrolling. `glide.ps1` glides through the emulator console, which leaves Gboard in handwriting mode until the emulator restarts.
- Test on the `Rune_Pixel10ProXL` AVD, which matches the phone's display. Its SDK root is `C:\Users\<user>\Android-Play`, so set `ANDROID_HOME` and `ANDROID_SDK_ROOT` to it before starting the emulator. Set `ANDROID_SERIAL` before any adb command, and never install on a physical phone without the maintainer's agreement.

## Build Commands

```powershell
./gradlew check                           # ktlint, unit tests, and Android Lint, with warnings as errors
./gradlew ktlintFormat                    # Fix formatting
$env:ANDROID_SERIAL = "emulator-5554"; ./gradlew installDevRelease   # Install the dev flavour, minified as measurements need
```

Run `./gradlew check` before handing work off. Unit tests run in `devDebug` only; those that need Android run under Robolectric.

## CI

`.github/workflows/ci.yml` runs `./gradlew check` on Linux for pull requests, except those that change only documentation, `state/`, or scripts. It restores Gradle User Home from an entry saved by a run on `main`, which runs only when the build scripts, `gradle.properties`, the version catalogue, the wrapper, or the workflow change. GitHub evicts a cache entry unused for a week; after that, or after a failed run on `main`, run the workflow by hand on `main` (`gh workflow run ci.yml --ref main`) to save a new one.
