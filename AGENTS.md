# AGENTS.md

Rune is an Android text editor for Markdown and MDX, built to open very large files. Read `docs/design.md` for the design and architecture.

## Repository Guidance

- `state/todo.md` lists known issues and wishes, and `state/investigation.md` records completed investigations. Keep them current if your change relies on them.
- `:core` holds the storage and keyboard-window code, and `:prototype` is a test harness for it on the emulator. The `:app` module the design describes is not yet built.
- Test on the `Rune_Pixel10ProXL` AVD, which matches the phone's display. Its SDK root is `C:\Users\<user>\Android-Play`, so set `ANDROID_HOME` and `ANDROID_SDK_ROOT` to it before starting the emulator. Set `ANDROID_SERIAL` before any adb command, and never install on a physical phone without the maintainer's agreement.

## Build Commands

```powershell
./gradlew check                           # ktlint, unit tests, and Android Lint, with warnings as errors
./gradlew :prototype:assembleRelease      # Build the prototype APK
```

Run `./gradlew check` before handing work off.
