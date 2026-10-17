# AGENTS.md

Rune is an Android text editor for Markdown and MDX, built to open very large files. Read `docs/design.md` for the design and architecture.

## Repository Guidance

- `state/todo.md` lists known issues and wishes, and `state/investigation.md` records completed investigations. Keep them current if your change relies on them.
- The code in `app/` predates `docs/design.md` and is being replaced by the `:core` and `:app` modules the design describes; do not extend its structure.
- Use `docs/deployment-verification.md` for end-to-end build, install, and verification checks on an emulator or device.

## Build Commands

```powershell
./gradlew assembleDebug                # Build the debug APK
./gradlew testDebugUnitTest            # Unit tests
./gradlew lintDebug                    # Android Lint
./gradlew connectedDebugAndroidTest    # Instrumented tests; needs an emulator or device
```

Run the unit tests and lint before handing work off, and the instrumented tests when the change touches device behaviour and an emulator or device is available.
