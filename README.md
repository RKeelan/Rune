# Rune

A text editor for Android focused on Markdown and MDX files. It opens text files of several gigabytes without reading them whole into memory, and it keeps unsaved edits in its own storage until they are saved, rather than writing them to the file. It is built for one phone and one user, so it has no public store listing: the phone gets it from Google Play's internal testing track.

`docs/design.md` holds the design: the goals, the storage and editing model, the screens, the speed requirements, and what is planned but not built. Read it before changing anything substantial.

## Modules

* `:core` is pure Kotlin on the JVM and never depends on Android. It holds the file reading and page cache, the piece tree, the line index, the journal, saving, the three-way merge, the keyboard window's arithmetic, Microsoft Graph's client, the Markdown and MDX highlighter, and search.
* `:app` is the Android app: the editor view, which draws Markdown and MDX with the highlighter's spans, the open documents and their files, the sign-in to OneDrive, and the Compose screens, Rune's file picker among them.

The `prod` flavour is `com.rkeelan.rune`. The `dev` flavour, `com.rkeelan.rune.dev` ("Rune dev"), installs alongside it. Only `dev` reads launch extras and answers debug commands over adb; the comments in `LaunchExtras.kt` and `app/src/dev/.../DebugReceiver.kt` list them. Only `dev` has `SlowProvider`, a document provider that is slow to open, read, or write its files, or never does, whose comment says how to use it.

## Building

```powershell
./gradlew check          # ktlint, unit tests, and Android Lint, with warnings as errors
./gradlew ktlintFormat   # Fix formatting
```

Unit tests run in the `devDebug` variant only; those that need Android run under Robolectric. CI runs `./gradlew check`.

## Installing

The phone gets the prod flavour from Google Play (see Publishing). Every other build, and any build on the emulator, is installed with adb. Set `ANDROID_SERIAL` first, so that adb knows which device you mean:

```powershell
$env:ANDROID_SERIAL = "emulator-5554"
./gradlew installDevRelease
```

`installProdRelease` installs the prod flavour. To open files by path in the dev flavour, grant it storage access with `adb shell appops set com.rkeelan.rune.dev MANAGE_EXTERNAL_STORAGE allow`.

## Signing

Release builds are signed with one stable key, so that each installs over the last without losing Rune's data. The key lives in a keystore, with a copy kept in 1Password. Gradle reads the keystore's location and passwords from the first of these that exists:

* `keystore.properties` at the repository's root, which Git ignores. It serves that one checkout.
* `~/.android/rune-keystore.properties`, which every checkout and worktree on the PC shares, so a worktree signs with the release key without anything copied into it.

Without either, release builds are signed with the debug key, which is how CI builds them. Debug builds are always signed with the debug key.

The keystore and its properties file are kept in `~/.android`, outside any checkout. To create the keystore once, with the JDK's `keytool`:

```powershell
& "$env:JAVA_HOME\bin\keytool.exe" -genkeypair -v -keystore $HOME\.android\rune-release.jks -alias rune -keyalg RSA -keysize 4096 -validity 36500 -dname "CN=<name>"
```

Then write `~/.android/rune-keystore.properties`. A PKCS12 keystore, keytool's default, uses its password for the key too. `storeFile` is absolute, with forward slashes, since a backslash is an escape in a properties file:

```properties
storeFile=C:/Users/<user>/.android/rune-release.jks
storePassword=<the keystore's password>
keyAlias=rune
keyPassword=<the keystore's password>
```

A relative `storeFile` is relative to the repository's root. On another PC, download the keystore from 1Password into `~/.android` and write the properties file again.

Android refuses to install a build over one signed with a different key. A device holding such a build must have it uninstalled first, which deletes Rune's unsaved edits, open and recent files, settings, and folder permissions.

## Publishing

The phone gets Rune's prod flavour from Google Play's internal testing track, which offers each release to the track's testers as soon as it is rolled out, without review. Play re-signs what it delivers with Rune's release key through Play App Signing, and the same key is the upload key, so a copy installed with adb and one installed from Play are the same app and update each other without losing data.

Rune's version is Major.Minor.Revision, set as `rune.version` in `version.properties` at the repository's root. Settings shows it. It is kept out of `gradle.properties`, which keys CI's Gradle cache, so that a new version neither invalidates the cache nor runs CI on `main` to save a new one. The version code is major × 1,000,000 + minor × 1,000 + revision, so a newer version always has the greater code; the build refuses a minor or revision above 999.

To publish, run `./scripts/publish.ps1` on the publishing PC, from a clean working tree where only Markdown files at the root (such as `TODO.md`) and `.claude/` may be untracked. It builds the prod flavour's release App Bundle, which is signed with the release key and carries R8's mapping file, and uploads it through the [Gradle Play Publisher](https://github.com/Triple-T/gradle-play-publisher) plugin's `:app:publishProdReleaseBundle` task, as a completed release on the internal track. The dev flavour is never published: the build disables publishing for it, and Play knows only `com.rkeelan.rune`. Measurements use the dev flavour, so no build that is measured reaches Play.

Play accepts each version code only once, so each upload needs a greater `rune.version` than the last. The script tags each version it publishes `play/<version>` and pushes the tag to origin. Before building anything, it fetches origin's tags and refuses a `rune.version` that is not above every such tag. It also refuses uncommitted changes and any other untracked file, so each tag names the commit uploaded, and a missing release key's properties file (see Signing), without which the bundle would be signed with the debug key. Should a version reach Play without its tag, Play refuses the upload, and the plugin fails with "Version code is too low or has already been used".

Play does not update an app from the internal testing track on its own, so Rune asks Play itself, through Play's in-app update API, each time it comes into view. When Play has a greater version code than the one installed, Home's top bar shows Update, which starts Play's immediate update: it downloads and installs the new version full-screen and restarts Rune. An update interrupted part way, as when Rune is killed during one, resumes the next time Rune comes into view. Only a copy that Play installed asks, so a copy installed with adb never shows Update. The dev flavour's `fakeUpdate` launch extra shows it all the same, with Play's fake in Play's place, so that it can be seen on the emulator. The Play Store app on the phone can take hours after a rollout to learn of the new version, and Play's answer comes from it. Check, in Settings, starts the update if Play has one, and otherwise opens Rune's page in the Play Store, which hurries that along.

The script uploads as a Google Cloud service account, whose JSON key is attached to the "Google Play Publisher" item in 1Password's Private vault, in its `play-service-account` section. One service account publishes all of the maintainer's apps. The script hands the key to Gradle in the `ANDROID_PUBLISHER_CREDENTIALS` environment variable, taking it from the first of these that is present:

* `-Credentials <file>`, a key file, which Gradle reads through `-Prune.playCredentials=<file>` instead of the variable.
* `ANDROID_PUBLISHER_CREDENTIALS`, if it is already set.
* `%LOCALAPPDATA%\RunePublish\play-service-account.dpapi`, a copy of the key encrypted with Windows DPAPI. The script decrypts it into the variable for the Gradle run alone and clears the variable afterwards.
* 1Password: the script runs Gradle under `op run` with the variable set to `op://Private/Google Play Publisher/play-service-account/json`, so 1Password asks for approval and hands the key to Gradle alone.

The DPAPI copy exists so that the script can publish while the maintainer is away from the publishing PC, with nobody there to approve a 1Password prompt. DPAPI ties the encryption to the Windows account that saved the copy, on the PC where it was saved, so only processes running as that account on that PC can decrypt the file. To create the file, or refresh it after the key changes in 1Password, run `./scripts/publish.ps1 -SaveCredentials`. It fetches the key through `op run` once, checks that its `client_email` is a service account's address, saves the encrypted copy, and publishes nothing.

The script never writes the decrypted key to disk or prints it, and Gradle runs without a daemon, so the key does not outlive the build. Building and `./gradlew check` need neither the key nor the keystore.

### Setting up Play

This is done once, in Play Console, in Google Cloud, and on the publishing PC.

* In [Play Console](https://play.google.com/console), choose Create app. Name it Rune, make it an app rather than a game and free, and accept the declarations. Once a bundle has been uploaded, the package name, `com.rkeelan.rune`, cannot change.
* Under Test and release > Testing > Internal testing, on the Testers tab, select the email list holding the testers' Google accounts, creating it if it does not exist, and save.
* Before uploading any bundle, make Rune's release key the app signing key. Play Console generates a key of its own when the app is created, and App signing shows it in use; a release signed with it would not install over a copy installed with adb. Under Test and release > App integrity, on the App signing tab, choose Change key, then "Export and upload a key from Java keystore". Download `pepk.jar` and the encryption public key it offers into `~\Downloads`, then run PEPK with JDK 17, since a newer JDK fails with "NoSuchAlgorithmException: RSA/NONE/OAEPWithSHA1AndMGF1Padding". Gradle's toolchain JDK 17 is under `~/.gradle/jdks`. The keystore's password is `storePassword` in `~/.android/rune-keystore.properties`, and the key's password defaults to it:

  ```powershell
  $java = (Get-ChildItem $HOME\.gradle\jdks -Directory -Filter 'eclipse_adoptium-17-*' | Select-Object -First 1).FullName + '\bin\java.exe'
  $password = ((Get-Content $HOME\.android\rune-keystore.properties) -match '^storePassword=')[0] -replace '^storePassword=', ''
  & $java -jar $HOME\Downloads\pepk.jar --keystore=$HOME\.android\rune-release.jks --alias=rune --keystore-pass=$password --output=$HOME\Downloads\rune-signing-key.zip --include-cert --rsa-aes-encryption --encryption-key-path=$HOME\Downloads\encryption_public_key.pem
  ```

  Upload `rune-signing-key.zip`, then delete it, since it holds the private key, though encrypted. Register no separate upload key, so the release key stays the upload key. Play Console shows the PEPK command itself; if its flags differ from these, use its.
* Under Policy and programs > App content, answer No to Advertising ID: Rune does not declare the `AD_ID` permission. Play warns about the release until this is answered.
* Under Test and release > Testing > Internal testing, create a new release. Build its bundle with `./gradlew :app:bundleProdRelease` from a clean working tree at the version in `version.properties`, upload `app/build/outputs/bundle/prodRelease/app-prod-release.aab`, and roll it out to internal testing. Play warns that the bundle contains native code without debug symbols, which is harmless. This first release must be made by hand: the Play Developer API cannot create an app, and creates only draft releases for an app that has never had a release rolled out. Then tag the commit that sets that version with `git tag play/<version>` and push the tag with `git push origin play/<version>`, so that the script asks for a greater version.
* On the Testers tab, copy the opt-in link, open it on the phone, and accept. Play does not update an internal-track app on its own: a release with a greater version code reaches the phone through Rune's Update, or from Rune's page in the Play Store (see Publishing).
* The service account needs a Google Cloud project with the [Google Play Android Developer API](https://console.cloud.google.com/apis/api/androidpublisher.googleapis.com/) enabled, and its key in 1Password. These serve every app, so if Lore's setup has made them, skip this step. Otherwise, in [Google Cloud](https://console.cloud.google.com/projectcreate), create a project and enable the API in it; Play no longer needs the project linked to the developer account. Under IAM & Admin > Service accounts, create a service account, which needs no roles in the project. On its Keys tab, choose Add key > Create new key > JSON. Attach the file it downloads to a "Google Play Publisher" item in 1Password's Private vault, labelled `play-service-account.json` (which 1Password files as field `json` in section `play-service-account`), then delete the download.
* In Play Console, under Users and permissions, give the service account "Release apps to testing tracks" for Rune. If the account is already a user there, open it, and under App permissions choose Add app, select Rune, and save. Otherwise, choose Invite new users, enter its email address, add Rune under App permissions with that permission, and choose Invite user.
* On the publishing PC, run `./scripts/publish.ps1 -SaveCredentials` to save the DPAPI-encrypted copy of the key.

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

`scripts/` holds the script that publishes Rune, and those that drive the emulator or the phone over adb. Each script's header describes its use.

* `make-test-files.sh` builds large Markdown test files on the device.
* `measure-open.sh` times opening a file, and `measure-scroll.sh` drags the scrollbar through one.
* `measure-copy.sh` times the copy of a file that opening makes into Rune's storage.
* `round.sh` runs a round of timings for one build: opening, scrolling, and typing. `summarise.py` pools the rounds by build, and `typing-frames.sh` shows the frame rate and each frame's work while typing. `common.sh` holds what `round.sh` and `typing-frames.sh` share.
* `gboard.sh` taps Gboard's keys, and `glide.ps1` glide-types through the emulator console.
* `publish.ps1` publishes the prod flavour to Google Play's internal testing track (see Publishing).
