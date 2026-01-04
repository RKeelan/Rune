# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## About Rune

Rune is an Android text expansion app. Users define abbreviations that expand into longer text when typed in any app. It uses Android's Accessibility Service to monitor text input and perform expansions.

## Build Commands

```bash
# Build debug APK
./gradlew.bat assembleDebug

# Run unit tests
./gradlew.bat testDebugUnitTest

# Run a single unit test class
./gradlew.bat testDebugUnitTest --tests "com.rkeelan.rune.data.SnippetRepositoryTest"

# Run instrumented tests (requires emulator/device)
./gradlew.bat connectedDebugAndroidTest

# Lint check
./gradlew.bat lintDebug
```

## Deployment

For detailed deployment verification steps (building, installing, and verifying the app on an emulator or device), see [docs/deployment-verification.md](docs/deployment-verification.md).

## Architecture

**Layer Structure:**
- `data/` - Snippet model and JSON-based file repository (stores to `snippets.json` in app files directory)
- `service/` - AccessibilityService implementation for text monitoring and expansion
- `ui/` - Jetpack Compose screens and theme
- `viewmodel/` - SnippetViewModel connecting UI to repository
- `util/` - Escape sequence parsing utilities

**Key Components:**
- `RuneAccessibilityService`: Listens for TYPE_VIEW_TEXT_CHANGED events, checks for abbreviation matches at text end, replaces with expansion
- `TextExpansionMatcher`: Pure functions extracted for testability; finds matching snippets and performs text replacement
- `SnippetRepository`: Singleton managing snippets.json; exposes snippets via StateFlow
- Navigation uses simple sealed class (`Screen`) with state hoisting rather than Navigation Compose

**Testing:**
- Unit tests use MockK, Robolectric, and Turbine (for Flow testing)
- Instrumented tests in `androidTest/` cover repository persistence, UI interactions, and end-to-end flows

## Snippet Format

Snippets support escape sequences (`\t`, `\n`, `\r`) in expansions. The `EscapeSequenceUtils` object handles conversion between display notation and actual characters.
