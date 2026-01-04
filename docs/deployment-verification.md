# Deployment Verification

This document describes the steps to verify that the Rune app builds correctly, installs on a device/emulator, and runs without errors.

## Prerequisites

- Android SDK installed
- Android emulator configured (or physical device connected)
- Gradle wrapper present in project root

## Verification Steps

### 1. Build Debug APK

Build the debug APK to verify the app compiles without errors:

```bash
./gradlew.bat assembleDebug
```

**Expected result:** Build completes successfully, APK created at `app/build/outputs/apk/debug/app-debug.apk`

### 2. Run Lint Checks

Verify code quality and identify potential issues:

```bash
./gradlew.bat lintDebug
```

**Expected result:** Lint completes with no critical issues (warnings are acceptable)

### 3. Start Android Emulator

If using an emulator, start it before installing the app:

```bash
# List available AVDs
"$ANDROID_HOME/emulator/emulator" -list-avds

# Start emulator (replace 'Pixel' with your AVD name)
"$ANDROID_HOME/emulator/emulator" -avd Pixel &
```

**Alternative:** Use Android Studio to start the emulator, or connect a physical device via USB with developer mode enabled.

### 4. Verify Device Connection

Confirm the emulator or device is connected:

```bash
adb devices
```

**Expected result:** At least one device listed with status "device"

### 5. Install the App

Install the debug APK on the connected device:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

**Expected result:** "Success" message displayed

### 6. Launch the App

Start the app via ADB:

```bash
adb shell am start -n com.rkeelan.rune/.MainActivity
```

**Expected result:** App launches without crashing

### 7. Verify UI Rendering

Take a screenshot to verify the UI is rendering correctly:

```bash
adb exec-out screencap -p > screenshot.png
```

**Expected result:** Screenshot shows:
- "Rune" title in top bar
- Accessibility service warning (if service not enabled)
- Default snippet or empty state
- Floating action button (FAB) for adding snippets

### 8. Verify Data Persistence

Check that the app creates its data file correctly:

```bash
adb shell run-as com.rkeelan.rune cat files/snippets.json
```

**Expected result:** Valid JSON file containing snippet data (or empty array if no snippets)

### 9. Check Logs for Errors

Review logcat output for any crashes or errors:

```bash
adb logcat -d | findstr "com.rkeelan.rune"
```

**Expected result:** No crash reports or unhandled exceptions

## Troubleshooting

**Build fails:**
- Run `./gradlew.bat clean` and try again
- Check that all dependencies are downloaded
- Verify Java/Kotlin versions are compatible

**Installation fails:**
- Ensure device is connected (`adb devices`)
- Try `adb uninstall com.rkeelan.rune` first
- Check device storage space

**App crashes on launch:**
- Review logcat output for stack traces
- Verify minimum SDK version compatibility
- Check for missing permissions in manifest

## Automation

These steps can be automated in a deployment script. See the test plan implementation for examples of running these commands programmatically.
