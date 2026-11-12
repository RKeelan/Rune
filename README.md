# Rune

A text editor for Android focused on Markdown and MDX files. It opens text files of several gigabytes without reading them whole into memory, and it keeps unsaved edits in its own storage until they are saved, rather than writing them to the file. It is built for one phone and one user, so it has no store listing.

`docs/design.md` holds the design: the goals, the storage and editing model, the screens, the speed requirements, and what is planned but not built. Read it before changing anything substantial.

## Modules

* `:core` is pure Kotlin on the JVM and never depends on Android. It holds the file reading and page cache, the piece tree, the line index, the journal, saving, and the Markdown and MDX highlighter.
* `:app` is the Android app: the editor view, which draws Markdown and MDX with the highlighter's spans, the open documents and their files, and the Compose screens.

The `prod` flavour is `com.rkeelan.rune`. The `dev` flavour, `com.rkeelan.rune.dev` ("Rune dev"), installs alongside it. Only `dev` reads launch extras and answers debug commands over adb; the comments in `LaunchExtras.kt` and `app/src/dev/.../DebugReceiver.kt` list them. Only `dev` has `SlowProvider`, a document provider that is slow to open, read, or write its files, or never does, whose comment says how to use it.

## Building

```powershell
./gradlew check          # ktlint, unit tests, and Android Lint, with warnings as errors
./gradlew ktlintFormat   # Fix formatting
```

Unit tests run in the `devDebug` variant only; those that need Android run under Robolectric. CI runs `./gradlew check`.

## Installing

Builds are installed with adb, not from a store. Set `ANDROID_SERIAL` first, so that adb knows which device you mean:

```powershell
$env:ANDROID_SERIAL = "emulator-5554"
./gradlew installDevRelease
```

`installProdRelease` installs the prod flavour. To open files by path in the dev flavour, grant it storage access with `adb shell appops set com.rkeelan.rune.dev MANAGE_EXTERNAL_STORAGE allow`.

## Signing

Release builds are signed with one stable key, so that each installs over the last without losing Rune's data. The key lives in a keystore kept in 1Password, attached to the Secure Note "Rune" in the Private vault. Gradle reads the keystore's location and passwords from the first of these that exists:

- `keystore.properties` at the repository's root, which Git ignores. It serves that one checkout.
- `~/.android/rune-keystore.properties`, which every checkout and worktree on the PC shares, so a worktree signs with the release key without anything copied into it.

Without either, release builds are signed with the debug key, which is how CI builds them. Debug builds are always signed with the debug key.

The keystore and its properties file are kept in `~/.android`, outside any checkout. To create the keystore once, with the JDK's `keytool`:

```powershell
& "$env:JAVA_HOME\bin\keytool.exe" -genkeypair -v -keystore $HOME\.android\rune-release.jks -alias rune -keyalg RSA -keysize 4096 -validity 36500 -dname "CN=RKeelan"
```

Then write `~/.android/rune-keystore.properties`. A PKCS12 keystore, keytool's default, uses its password for the key too. `storeFile` is absolute, with forward slashes, since a backslash is an escape in a properties file:

```properties
storeFile=C:/Users/<user>/.android/rune-release.jks
storePassword=<the keystore's password>
keyAlias=rune
keyPassword=<the keystore's password>
```

A relative `storeFile` is relative to the repository's root. On another PC, download the keystore from the 1Password item into `~/.android` and write the properties file again.

Android refuses to install a build over one signed with a different key. A device holding such a build must have it uninstalled first, which deletes Rune's unsaved edits, open and recent files, settings, and folder permissions.

## A fake OneDrive

`./gradlew :core:fakeGraph` runs a fake of Microsoft Graph and its sign-in on the PC, at port 18787 (`-Pport=` for another), with a small drive of folders and files. It listens on the loopback address only, which the emulator reaches at `10.0.2.2`, and prints each request it is sent. Point the dev flavour at it, and back at Microsoft's, with the debug receiver:

```powershell
adb shell am broadcast -p com.rkeelan.rune.dev -a com.rkeelan.rune.dev.DEBUG --es cmd graph --es origin http://10.0.2.2:18787
adb shell am broadcast -p com.rkeelan.rune.dev -a com.rkeelan.rune.dev.DEBUG --es cmd graph
```

Android counts `10.0.2.2` as the local network, which an app reaches only with a permission. Grant it to Rune once after installing, with `adb shell pm grant com.rkeelan.rune.dev android.permission.ACCESS_LOCAL_NETWORK`, and allow Chrome when it asks. Settings then names the fake in place of OneDrive. Sign in there, and tap Sign in on the fake's page, and Open on Home then lists the fake's drive as OneDrive, whose files open and save as OneDrive's do. The choice lasts until Rune's process ends, so send the command again after installing or restarting the app. The fake's sign-in is kept apart from Microsoft's, as are the listings the picker keeps of each, so no real token reaches the fake, and pointing back at Microsoft deletes the fake's sign-in and listings. Only `dev` may reach the fake, since only it allows plain HTTP, and only to `10.0.2.2`. Its downloads send as many bytes as they can, or `-Prate=` bytes a second, as over a slow network; the emulator's own network speed setting does not slow the fake. Change the rate while it runs, with 0 for as many as it can:

```powershell
curl.exe -X POST "http://127.0.0.1:18787/fake/download-rate?bytesPerSecond=20000"
```

Change a file as another device might, by its path from the drive's root, or delete it, to try a save that finds the file changed or gone. Holding the answer to each save's last fragment for a while, once the file has taken it, gives time to try Cancel at the end of a save:

```powershell
curl.exe -X POST --data-binary "Changed elsewhere" "http://127.0.0.1:18787/fake/write?path=Notes/Log.md"
curl.exe -X POST "http://127.0.0.1:18787/fake/delete?path=Notes/Log.md"
curl.exe -X POST "http://127.0.0.1:18787/fake/answer-delay?millis=5000"
```

Stop the Gradle task to stop the fake.

## Scripts

`scripts/` drives the emulator or the phone over adb, and each script's header describes its use.

* `make-test-files.sh` builds large Markdown test files on the device.
* `measure-open.sh` times opening a file, and `measure-scroll.sh` drags the scrollbar through one.
* `measure-copy.sh` times the copy of a file that opening makes into Rune's storage.
* `round.sh` runs a round of timings for one build: opening, scrolling, and typing. `summarise.py` pools the rounds by build, and `typing-frames.sh` shows the frame rate and each frame's work while typing. `common.sh` holds what `round.sh` and `typing-frames.sh` share.
* `gboard.sh` taps Gboard's keys, and `glide.ps1` glide-types through the emulator console.
