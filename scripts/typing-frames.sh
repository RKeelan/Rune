#!/usr/bin/env bash
# Types the same 90 keys as round.sh, in 2gb.md at 1.5 GB, and keeps gfxinfo's frame stats for the typing alone. It prints how far
# apart the frames came, which gives the rate the app rendered at (8.33 ms is 120 Hz, 16.67 ms is 60 Hz), and how long each frame
# took from its vsync to completion, which is the app's work for a keystroke. Given an APK, it first installs it as round.sh does
# and lets the device settle for 20 s.
#
# Usage: ANDROID_SERIAL=<serial> scripts/typing-frames.sh <output directory> [apk]
set -uo pipefail

out="$1"
apk="${2:-}"
source "$(dirname "$0")/common.sh"
mkdir -p "$out"

if [[ -n "$apk" ]]; then
    install_apk "$apk"
    sleep 20
fi

open_at_1_5gb typing
raise_keyboard
$adb shell dumpsys gfxinfo $pkg reset > /dev/null
$adb logcat -c
type_keys
sleep 2
$adb shell dumpsys gfxinfo $pkg framestats > "$out/gfxinfo-framestats.txt"
$adb logcat -d > "$out/typing-logcat.txt"
echo "typing: $(grep -c 'RUNE interaction' "$out/typing-logcat.txt") interactions"

# Each frame's FrameInterval, and its IntendedVsync to FrameCompleted, in ms. Rows with flags set are outliers, such as a window's
# first frame, and are skipped.
awk -F, '/^---PROFILEDATA---/ { inside = !inside; next }
    inside && $1 == "0" { printf "%.2f %.2f\n", $12 / 1e6, ($20 - $3) / 1e6 }' "$out/gfxinfo-framestats.txt" > "$out/frames.txt"
echo "frames by interval (count, ms):"
cut -d' ' -f1 "$out/frames.txt" | sort -n | uniq -c
cut -d' ' -f2 "$out/frames.txt" | sort -n | awk '
    function rank(p, i) { i = int(p * NR); if (i < p * NR) i++; return i < 1 ? 1 : i }
    { v[NR] = $1 }
    END { if (NR) printf "frame work: median %s, p90 %s, max %s ms (n=%d)\n", v[rank(0.5)], v[rank(0.9)], v[NR], NR }'

close_document
