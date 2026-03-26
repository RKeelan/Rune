# AGENTS.md

This repository does not yet have a `README.md`, so start here and then read `docs/Plan.md` for the product direction.

## Repository Guidance

- `state/todo.md`, `state/work.md`, and `state/investigation.md` track active work; keep them current if your change relies on them.
- Use `docs/deployment-verification.md` for end-to-end install and deployment checks.
- The Android app code lives under `app/src/main/java/com/rkeelan/rune/`, with major areas split across `ui/`, `editor/`, `file/`, `data/`, `search/`, and `viewmodel/`.
- Run the appropriate Gradle checks before handing work off:
  - `./gradlew testDebugUnitTest`
  - `./gradlew lintDebug`
  - `./gradlew connectedDebugAndroidTest` when the change touches device behaviour and an emulator or device is available
