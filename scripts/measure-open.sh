#!/usr/bin/env bash
# Cold-starts the dev flavour on a test file and prints its timings: the first frame of text, the line index, and memory. The
# app needs MANAGE_EXTERNAL_STORAGE to open files by path: adb shell appops set com.rkeelan.rune.dev MANAGE_EXTERNAL_STORAGE allow
#
# It drops the page cache first, so that the file is read from storage rather than memory, but that needs root. On an unrooted
# phone the file comes from the page cache whenever it has been read or written since the phone started, which includes every
# open after the first.
#
# Usage: ANDROID_SERIAL=emulator-5554 scripts/measure-open.sh 2gb.md [seconds to wait, default 20] [extra am args...]
set -euo pipefail

adb="${ADB:-adb}"
export MSYS_NO_PATHCONV=1
file="$1"
wait="${2:-20}"
shift 2 || shift $#

if [[ -z "${ANDROID_SERIAL:-}" ]]; then
    echo "Set ANDROID_SERIAL to the serial of the device to use, so that adb never picks one by itself." >&2
    exit 1
fi

$adb shell am force-stop com.rkeelan.rune.dev
# Fails quietly without root.
$adb shell "echo 3 > /proc/sys/vm/drop_caches" 2>/dev/null || true
$adb logcat -c
$adb shell am start -W -n com.rkeelan.rune.dev/com.rkeelan.rune.MainActivity --es path "/sdcard/Download/rune-test/$file" "$@" | grep -E "TotalTime|LaunchState"
sleep "$wait"
$adb logcat -d -s Rune:* AndroidRuntime:E | grep -v beginning
$adb shell dumpsys meminfo com.rkeelan.rune.dev | grep -E "Java Heap|Native Heap|TOTAL PSS|TOTAL RSS" || true
