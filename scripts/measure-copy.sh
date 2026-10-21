#!/usr/bin/env bash
# Times the copy that opening makes of a file into the dev flavour's own storage, from its `RUNE copy` log line, and prints each
# run's time and rate and the median of each file's. Cold-starts the app on each file in turn, with the copyLimit launch extra
# raised so that files over the default limit are copied too. The app needs MANAGE_EXTERNAL_STORAGE to open files by path:
# adb shell appops set com.rkeelan.rune.dev MANAGE_EXTERNAL_STORAGE allow
#
# A name is a file in /sdcard/Download/rune-test (see make-test-files.sh); a name such as 64mb.md that is missing there is cut
# from the start of 500mb.md. A content URI is opened as it is, which needs the app to hold a grant for it that survives a
# restart, as a file picked with Open has; that is how to time a copy from OneDrive's provider. As measure-open.sh explains, on
# an unrooted phone a file read since the phone started comes from the page cache.
#
# Usage: ANDROID_SERIAL=emulator-5554 scripts/measure-copy.sh [runs, default 5] [file name or content URI...]
set -euo pipefail

adb="${ADB:-adb}"
export MSYS_NO_PATHCONV=1
pkg=com.rkeelan.rune.dev
dir=/sdcard/Download/rune-test

if [[ -z "${ANDROID_SERIAL:-}" ]]; then
    echo "Set ANDROID_SERIAL to the serial of the device to use, so that adb never picks one by itself." >&2
    exit 1
fi

runs="${1:-5}"
shift || true
files=("$@")
if [[ ${#files[@]} -eq 0 ]]; then files=(10mb.md 64mb.md 256mb.md); fi

# Cuts a file named <n>mb.md from 500mb.md on the device, unless it is there already.
cut_from_500mb() {
    local name="$1"
    [[ "$name" =~ ^([0-9]+)mb\.md$ ]] || return 0
    $adb shell "cd $dir && { [ -f $name ] || head -c ${BASH_REMATCH[1]}000000 500mb.md > $name; }"
}

for file in "${files[@]}"; do
    if [[ "$file" == content:* ]]; then
        target=(--es uri "$file")
    else
        cut_from_500mb "$file"
        target=(--es path "$dir/$file")
    fi
    times=()
    for ((run = 1; run <= runs; run++)); do
        # A cold start, with no document restored, opens the file afresh, so that it is copied again.
        $adb shell am force-stop $pkg
        $adb logcat -c
        $adb shell am start -W -n $pkg/com.rkeelan.rune.MainActivity "${target[@]}" --el copyLimit 1000000000000 > /dev/null
        line=""
        for ((waited = 0; waited < 120; waited++)); do
            line=$($adb logcat -d -s Rune:* | tr -d '\r' | grep -m1 -E "RUNE copy |changed on disk" || true)
            [[ -n "$line" ]] && break
            sleep 1
        done
        if [[ "$line" =~ RUNE\ copy\ name=.*\ bytes=([0-9]+)\ ms=([0-9]+)\ from=(.*) ]]; then
            bytes="${BASH_REMATCH[1]}"
            ms="${BASH_REMATCH[2]}"
            from="${BASH_REMATCH[3]}"
            times+=("$ms")
            rate=$(awk -v b="$bytes" -v ms="$ms" 'BEGIN { if (ms > 0) printf "%.0f", b / 1048576 / (ms / 1000); else print "-" }')
            echo "$file run $run: $ms ms, $rate MB/s, from $from"
        else
            echo "$file run $run: not copied: ${line:-no copy within 120 s}"
        fi
    done
    if [[ ${#times[@]} -gt 0 ]]; then
        median=$(printf "%s\n" "${times[@]}" | sort -n | awk '{ t[NR] = $1 } END { print (NR % 2) ? t[(NR + 1) / 2] : (t[NR / 2] + t[NR / 2 + 1]) / 2 }')
        echo "$file: median $median ms over ${#times[@]} copies"
    fi
done
$adb shell am force-stop $pkg
