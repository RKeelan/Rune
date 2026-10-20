#!/usr/bin/env bash
# Builds Markdown test files on the device under /sdcard/Download/rune-test, without pushing gigabytes over adb: only a ~440 KB
# seed crosses adb, and the device concatenates copies of it. The files mix short and long lines and non-ASCII text, and each
# holds a 1 MB line; the 500 MB and larger files also hold a 20 MB line.
#
# Usage: ANDROID_SERIAL=emulator-5554 scripts/make-test-files.sh [--with-4gb]
set -euo pipefail

adb="${ADB:-adb}"
dir=/sdcard/Download/rune-test
export MSYS_NO_PATHCONV=1

if [[ -z "${ANDROID_SERIAL:-}" ]]; then
    echo "Set ANDROID_SERIAL to the serial of the device to use, so that adb never picks one by itself." >&2
    exit 1
fi

seed() {
    awk 'BEGIN {
        words = "the quick brown fox jumps over a lazy dog while café naïve résumé 日本語 テキスト 😀 emoji € price"
        n = split(words, w, " ")
        srand(42)
        for (s = 1; s <= 400; s++) {
            printf "# Section %d: %s %s\n\n", s, w[int(rand() * n) + 1], w[int(rand() * n) + 1]
            for (p = 0; p < 4; p++) {
                len = int(rand() * 60) + 5
                line = ""
                for (k = 0; k < len; k++) line = line w[int(rand() * n) + 1] " "
                print line
                print ""
            }
            print "- item one with `code`"
            print "- item two with **bold** and _italic_"
            print "  - nested item ünïcödé"
            print ""
            print "```kotlin"
            print "fun f(x: Int) = x * " s
            print "```"
            print ""
            # Now and then a line of a few kilobytes, longer than a screen but shorter than a layout block.
            if (s % 37 == 0) {
                line = ""
                for (k = 0; k < 600; k++) line = line w[int(rand() * n) + 1] " "
                print line
                print ""
            }
        }
    }'
}

$adb shell "mkdir -p $dir"
seed | $adb shell "cat > $dir/seed.md"

# A line of about the given number of bytes, ending in a newline.
long_line() {
    echo "yes 'a long line of words, with é and 日本 ' | head -c $1 | tr -d '\\n' > $dir/$2 && echo >> $dir/$2"
}

$adb shell "
set -e
cd $dir
$(long_line 1000000 long1m.txt)
$(long_line 20000000 long20m.txt)
cat seed.md seed.md seed.md seed.md > s1m
cat s1m s1m s1m s1m s1m s1m s1m s1m s1m s1m s1m s1m s1m s1m s1m s1m > s16m
cat s16m s16m s16m s16m s16m s16m s16m s16m s16m s16m s16m s16m s16m s16m s16m s16m > s256m

cat s1m s1m s1m s1m long1m.txt s1m s1m s1m s1m s1m > 10mb.md
truncate -s 10000000 10mb.md

# s16m is 28 MB and s256m 449 MB, so both long lines fall before the cut.
cat s16m s16m s16m s16m long1m.txt s16m s16m s16m s16m long20m.txt s256m > 500mb.md
truncate -s 500000000 500mb.md

# Larger than 2^31 bytes, so that any Int offset overflows. The long lines fall at about 0.9 and 1.35 GB.
cat s256m s256m long1m.txt s256m long20m.txt s256m s256m s256m > 2gb.md
truncate -s 2200000000 2gb.md
"

if [[ "${1:-}" == "--with-4gb" ]]; then
    # Larger than 2^32 bytes, so that any unsigned 32-bit offset overflows too.
    $adb shell "cd $dir && cat 2gb.md 2gb.md > 4gb.md && truncate -s 4400000000 4gb.md"
fi

$adb shell "cd $dir && rm -f s1m s16m s256m long1m.txt long20m.txt && ls -l"
