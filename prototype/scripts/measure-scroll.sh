#!/usr/bin/env bash
# With a file open in the prototype, drags the scrollbar thumb to the middle and then the end of the document, and reports memory
# and a screenshot after each. Coordinates suit a 1080x2404 screen.
#
# Usage: ANDROID_SERIAL=emulator-5554 prototype/scripts/measure-scroll.sh <output directory>
set -euo pipefail

adb="${ADB:-adb}"
export MSYS_NO_PATHCONV=1
out="$1"
mkdir -p "$out"

if [[ -z "${ANDROID_SERIAL:-}" ]]; then
    echo "Set ANDROID_SERIAL to the emulator's serial, so that nothing runs on a phone." >&2
    exit 1
fi

snapshot() {
    sleep 2
    $adb shell screencap -p /data/local/tmp/rune.png
    $adb pull /data/local/tmp/rune.png "$out/$1.png" > /dev/null
    echo "== $1"
    $adb shell dumpsys meminfo com.rkeelan.rune.prototype | grep -E "Java Heap|TOTAL PSS"
}

$adb shell input swipe 1060 400 1060 1342 1500
snapshot middle
$adb shell input swipe 1060 1342 1060 2340 1500
snapshot end
$adb logcat -d -s RuneMetrics:* AndroidRuntime:E | grep -E "scrollbar|FATAL|Exception" || true
