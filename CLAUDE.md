# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## About Rune

Rune is an Android text editor app focused on Markdown and MDX files. See [docs/Plan.md](docs/Plan.md) for the implementation roadmap.

## Current Working State

The `state/` directory contains current working documents:

- [state/todo.md](state/todo.md) - Current todo list and known issues
- [state/work.md](state/work.md) - Current work plan and implementation strategy
- [state/investigation.md](state/investigation.md) - Completed investigations and findings

## Build Commands

```bash
# Build debug APK
./gradlew.bat assembleDebug

# Run unit tests
./gradlew.bat testDebugUnitTest

# Run instrumented tests (requires emulator/device)
./gradlew.bat connectedDebugAndroidTest

# Lint check
./gradlew.bat lintDebug
```

## Deployment

For detailed deployment verification steps (building, installing, and verifying the app on an emulator or device), see [docs/deployment-verification.md](docs/deployment-verification.md).

## Architecture

**Current Structure (in development):**
- `ui/` - Jetpack Compose screens and theme
- `ui/theme/` - Material3 theming with dark mode support

**Planned Structure:**
- `data/` - Editor state, preferences, recent files
- `editor/` - Editor composables, line numbers, button bar, undo manager
- `editor/syntax/` - Syntax highlighting for Markdown/MDX
- `file/` - Storage Access Framework file operations
- `search/` - Search and replace functionality
- `viewmodel/` - EditorViewModel for state management

**Testing:**
- Unit tests use MockK, Robolectric, and Turbine (for Flow testing)
- Instrumented tests in `androidTest/` cover UI interactions
