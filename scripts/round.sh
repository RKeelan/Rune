#!/usr/bin/env bash
# One round of timings for one build of the dev flavour. It waits for the device's thermal status to fall to 0, installs the APK
# and compiles it from its baseline profiles, cold-opens 10mb.md, 500mb.md and 2gb.md three times each, scrolls through 2gb.md at
# 1.5 GB by drags and flings, and types 90 keys there through Gboard. The output directory keeps the raw logs, meminfo, gfxinfo,
# thermal state and screenshots, which summarise.py reads. Alternating rounds of two builds, each in its own directory, and
# pooling them by build compares the builds.
#
# The opens do not drop the page cache, so a file read or written since the device started is read from memory. The test files
# come from make-test-files.sh, and the coordinates suit a 1080x2404 screen.
#
# Usage: ANDROID_SERIAL=<serial> scripts/round.sh <apk> <output directory, such as timings/r1-b58fa12>
set -uo pipefail
# Not -e: a grep that finds nothing to report should not end the round.

apk="$1"
out="$2"
source "$(dirname "$0")/common.sh"
mkdir -p "$out"

# Records the battery and thermal state. The sensors named are the Pixel 10 Pro XL's.
thermal() {
    {
        echo "== $1 $(date +%T)"
        $adb shell dumpsys battery | grep -E " level| temperature"
        $adb shell dumpsys thermalservice > "$out/thermal-$1.txt"
        grep "Thermal Status" "$out/thermal-$1.txt"
        sed -n '/Current temperatures from HAL/,/Current cooling/p' "$out/thermal-$1.txt" |
            grep -E "mType=3,|mName=soc_therm,|mName=BIG,|mName=MID,|mName=LITTLE," | tr -d '\t'
    } | tee -a "$out/thermal.txt"
}

# Waits up to 10 minutes for the thermal status to fall to 0.
cool() {
    for _ in $(seq 1 20); do
        status=$($adb shell dumpsys thermalservice | sed -n 's/^Thermal Status: //p' | tr -d '\r')
        [[ "$status" == "0" ]] && return
        echo "thermal status $status; cooling for 30 s"
        sleep 30
    done
}

open_file() {
    local file="$1" n="$2" wait="$3"
    $adb shell am force-stop $pkg
    $adb logcat -c
    $adb shell am start -W -n $pkg/com.rkeelan.rune.MainActivity --es path "$dir/$file" > "$out/open-$file-$n.am.txt"
    sleep "$wait"
    $adb logcat -d > "$out/open-$file-$n.logcat.txt"
    $adb shell dumpsys meminfo $pkg > "$out/open-$file-$n.meminfo.txt"
    echo "$file #$n: $(grep -E 'TotalTime' "$out/open-$file-$n.am.txt" | tr -d '\r') $(grep -oE 'first text frame .*|line index .*' "$out/open-$file-$n.logcat.txt" | tr -d '\r' | tr '\n' ' ')"
}

scroll() {
    open_at_1_5gb scroll
    # The editor's state before and after, whose notReady counts the layouts cut short by a page not yet read.
    $adb shell am broadcast -p $pkg -a com.rkeelan.rune.dev.DEBUG --es cmd dump > "$out/scroll-dump-before.txt"
    $adb shell dumpsys gfxinfo $pkg reset > /dev/null
    $adb shell '
        for i in 1 2 3 4; do input swipe 540 1900 540 700 1500; sleep 1; done
        for i in 1 2 3 4; do input swipe 540 1900 540 500 100; sleep 3; done
        for i in 1 2 3 4; do input swipe 540 500 540 1900 100; sleep 3; done
        for i in 1 2; do input swipe 540 700 540 1900 1500; sleep 1; done'
    $adb shell dumpsys gfxinfo $pkg > "$out/scroll-gfxinfo.txt"
    $adb shell am broadcast -p $pkg -a com.rkeelan.rune.dev.DEBUG --es cmd dump > "$out/scroll-dump-after.txt"
    $adb shell dumpsys meminfo $pkg > "$out/scroll-meminfo.txt"
    $adb logcat -d > "$out/scroll-logcat.txt"
    $adb exec-out screencap -p > "$out/scroll-end.png"
    grep -E "Total frames|Janky|percentile" "$out/scroll-gfxinfo.txt" | head -6
}

typing() {
    open_at_1_5gb typing
    raise_keyboard
    # The app's process, for summarise.py, since the log cleared below lacks the line that names it.
    $adb shell pidof $pkg | tr -d '\r' > "$out/typing-pid.txt"
    $adb logcat -c
    type_keys
    sleep 2
    $adb logcat -d > "$out/typing-logcat.txt"
    $adb exec-out screencap -p > "$out/typing-end.png"
    $adb shell am broadcast -p $pkg -a com.rkeelan.rune.dev.DEBUG --es cmd dump | tail -2 > "$out/typing-dump.txt"
    echo "typing: $(grep -c 'RUNE interaction' "$out/typing-logcat.txt") interactions"
    close_document
}

echo "#### $out: $apk"
cool
thermal start
install_apk "$apk"
for rep in 1 2 3; do
    open_file 10mb.md "$rep" 5
    open_file 500mb.md "$rep" 6
    open_file 2gb.md "$rep" 10
done
scroll
typing
$adb logcat -d -b crash > "$out/crash-buffer.txt"
thermal end
