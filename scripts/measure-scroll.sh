#!/usr/bin/env bash
# With a file open in the dev flavour, drags the scrollbar thumb to the middle and then the end of the document, and reports memory
# and a screenshot after each. Coordinates suit a 1080x2404 screen.
#
# Usage: ANDROID_SERIAL=emulator-5554 scripts/measure-scroll.sh <output directory>
set -euo pipefail

adb="${ADB:-adb}"
export MSYS_NO_PATHCONV=1
out="$1"
mkdir -p "$out"

if [[ -z "${ANDROID_SERIAL:-}" ]]; then
    echo "Set ANDROID_SERIAL to the serial of the device to use, so that adb never picks one by itself." >&2
    exit 1
fi

snapshot() {
    sleep 2
    $adb shell screencap -p /data/local/tmp/rune.png
    $adb pull /data/local/tmp/rune.png "$out/$1.png" > /dev/null
    echo "== $1"
    $adb shell dumpsys meminfo com.rkeelan.rune.dev | grep -E "Java Heap|TOTAL PSS"
}

$adb shell input swipe 1060 400 1060 1342 1500
snapshot middle
$adb shell input swipe 1060 1342 1060 2340 1500
snapshot end
$adb logcat -d -s Rune:* AndroidRuntime:E | grep -E "changed on disk|FATAL|Exception" || true
