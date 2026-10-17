#!/usr/bin/env bash
# Cold-starts the prototype on a test file and prints its metrics: time to the first frame of text, line index time, and memory.
#
# Usage: ANDROID_SERIAL=emulator-5554 prototype/scripts/measure-open.sh 2gb.md [seconds to wait, default 20] [extra am args...]
set -euo pipefail

adb="${ADB:-adb}"
export MSYS_NO_PATHCONV=1
file="$1"
wait="${2:-20}"
shift 2 || shift $#

if [[ -z "${ANDROID_SERIAL:-}" ]]; then
    echo "Set ANDROID_SERIAL to the emulator's serial, so that nothing runs on a phone." >&2
    exit 1
fi

$adb shell am force-stop com.rkeelan.rune.prototype
# Drop the page cache, so that the file is read from storage rather than memory. Needs root; ignored if unavailable.
$adb shell "echo 3 > /proc/sys/vm/drop_caches" 2>/dev/null || true
$adb logcat -c
$adb shell am start -W -n com.rkeelan.rune.prototype/.MainActivity --es path "/sdcard/Download/rune-test/$file" "$@" | grep -E "TotalTime|LaunchState"
sleep "$wait"
$adb logcat -d -s RuneMetrics:* AndroidRuntime:E | grep -v beginning
$adb shell dumpsys meminfo com.rkeelan.rune.prototype | grep -E "Java Heap|Native Heap|TOTAL PSS|TOTAL RSS" || true
