# What round.sh and typing-frames.sh share, sourced by both: the ANDROID_SERIAL guard, installing a build of the dev flavour, and
# typing in 2gb.md at 1.5 GB and closing it afterwards. The functions write to the directory named by $out. The coordinates suit a
# 1080x2404 screen, and the test files come from make-test-files.sh.

adb="${ADB:-adb}"
export MSYS_NO_PATHCONV=1
pkg=com.rkeelan.rune.dev
dir=/sdcard/Download/rune-test
scripts="$(dirname "${BASH_SOURCE[0]}")"

if [[ -z "${ANDROID_SERIAL:-}" ]]; then
    echo "Set ANDROID_SERIAL to the serial of the device to use, so that adb never picks one by itself." >&2
    exit 1
fi

# The package's lastUpdateTime, or nothing if it is not installed.
last_update() {
    $adb shell dumpsys package $pkg | sed -n 's/^ *lastUpdateTime=//p' | head -1 | tr -d '\r'
}

# Installs an APK of the dev flavour, lets it open files by path, and compiles it from the baseline profiles it carries, as
# background dexopt does once an app has been on the phone a while. An install can wait on Play Protect's "Send app for a
# security check?" dialog on the device, and does not happen if nobody answers it, so this stops if the package's
# lastUpdateTime has not changed.
install_apk() {
    local apk="$1" before
    before=$(last_update)
    # adb on Windows needs a Windows path, and MSYS_NO_PATHCONV stops Git Bash converting it.
    if command -v cygpath > /dev/null; then apk=$(cygpath -w "$apk"); fi
    $adb install -r "$apk"
    if [[ "$(last_update)" == "$before" ]]; then
        echo "$apk was not installed. If the device asks \"Send app for a security check?\", answer it there, then run this again." >&2
        exit 1
    fi
    $adb shell appops set $pkg MANAGE_EXTERNAL_STORAGE allow
    $adb shell am broadcast -a androidx.profileinstaller.action.INSTALL_PROFILE -f 0x20 \
        $pkg/androidx.profileinstaller.ProfileInstallReceiver | tail -1
    $adb shell cmd package compile -f -m speed-profile $pkg
    $adb shell dumpsys package $pkg | grep -E "lastUpdateTime|status=" | tee "$out/package.txt"
}

# Cold-starts the app on 2gb.md at 1.5 GB, keeping am start's output in $out/<name>.am.txt, and waits for the line index and the
# highlighter's idle pass, which finish well within the wait.
open_at_1_5gb() {
    $adb shell am force-stop $pkg
    $adb logcat -c
    $adb shell am start -W -n $pkg/com.rkeelan.rune.MainActivity --es path "$dir/2gb.md" --el offset 1500000000 > "$out/$1.am.txt"
    sleep 25
}

# Taps the text, which places the cursor and raises the keyboard.
raise_keyboard() {
    $adb shell input tap 540 700
    sleep 2
}

# Types 90 keys through Gboard.
type_keys() {
    bash "$scripts/gboard.sh" "type:the quick brown fox jumps over the lazy dog. " sleep:1 "type:the quick brown fox jumps over the lazy dog. "
}

# Closes 2gb.md, so that the typing leaves no journal for the next open to replay. Back closes the keyboard and then the editor,
# and Home lists the document under Open, where a swipe closes it. Keeps the debug dump of the journals in $out/after-close.txt.
close_document() {
    $adb shell input keyevent BACK
    sleep 1
    $adb shell input keyevent BACK
    sleep 1
    $adb shell uiautomator dump /data/local/tmp/rune-ui.xml > /dev/null
    $adb shell cat /data/local/tmp/rune-ui.xml > "$out/home-ui.xml"
    local bounds y
    bounds=$(grep -oE 'text="2gb.md"[^>]*bounds="\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]"' "$out/home-ui.xml" |
        grep -oE '\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]' | head -1)
    y=$(echo "$bounds" | sed -E 's/\[[0-9]+,([0-9]+)\]\[[0-9]+,([0-9]+)\]/\1 \2/' | awk '{print int(($1 + $2) / 2) + 20}')
    if [[ -z "$y" ]]; then
        echo "WARNING: 2gb.md not found on Home; the document is still open"
        return 1
    fi
    $adb shell input swipe 150 "$y" 1000 "$y" 250
    sleep 7
    $adb shell am broadcast -p $pkg -a com.rkeelan.rune.dev.DEBUG --es cmd dump | tail -1 | tee "$out/after-close.txt"
}
