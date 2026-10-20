#!/usr/bin/env bash
# Drives Gboard's English QWERTY layout on a 1080x2404 screen at 390 dpi, the emulator's or the phone's, with the keyboard
# raised, by tapping and swiping the keys' screen coordinates. Glide typing needs a denser touch path than `input` can make;
# see glide.ps1. Each argument is one action:
#
#   type:<text>        taps the keys for lowercase letters, space, comma and full stop
#   space:<dx>         a swipe along the spacebar by dx pixels (negative is left), to move the cursor
#   delswipe:<dx>      a swipe left from the backspace key, which selects words to delete
#   backspace:<n>      n taps on backspace
#   enter              the enter key
#   suggest:<1|2|3>    taps the left, middle or right suggestion
#   tap:<x>,<y>        taps a point
#   sleep:<seconds>
#
# The keys sit in different places on the emulator and on the Pixel 10 Pro XL, whose Gboard shows its number row. GBOARD_DEVICE
# chooses between them, `emulator` or `phone`. By default it is `phone` when the device reports itself as a Pixel 10 Pro XL
# (ro.product.device `mustang`), and `emulator` otherwise.
#
# GBOARD_DY shifts every key down by that many pixels. It defaults to 32 on the emulator, where Gboard's keyboard sits 32 px
# lower after a fresh boot than it does after some sessions, for reasons not established, and to 0 on the phone.
#
# Usage: ANDROID_SERIAL=emulator-5554 scripts/gboard.sh type:hello space:-300 enter
set -euo pipefail

adb="${ADB:-adb}"
export MSYS_NO_PATHCONV=1

if [[ -z "${ANDROID_SERIAL:-}" ]]; then
    echo "Set ANDROID_SERIAL to the serial of the device to use, so that adb never picks one by itself." >&2
    exit 1
fi

device="${GBOARD_DEVICE:-}"
if [[ -z "$device" ]]; then
    if [[ "$($adb shell getprop ro.product.device | tr -d '\r')" == mustang ]]; then device=phone; else device=emulator; fi
fi

declare -A x y
row() {
    local keys="$1" left="$2" step="$3" top="$4"
    for ((i = 0; i < ${#keys}; i++)); do
        x[${keys:i:1}]=$((left + i * step))
        y[${keys:i:1}]=$((top + dy))
    done
}
case "$device" in
    emulator)
        dy="${GBOARD_DY:-32}"
        row qwertyuiop 58 107 1764
        row asdfghjkl 112 107 1906
        row zxcvbnm 217 107 2052
        bottom=$((2196 + dy))
        x[" "]=592; y[" "]=$bottom
        x[","]=218; y[","]=$bottom
        x["."]=859; y["."]=$bottom
        backspace_x=994; backspace_y=$((2052 + dy))
        enter_x=994; enter_y=$bottom
        suggest_y=$((1636 + dy))
        ;;
    phone)
        dy="${GBOARD_DY:-0}"
        row qwertyuiop 60 107 1688
        row asdfghjkl 113 107 1844
        row zxcvbnm 218 107 2000
        bottom=$((2166 + dy))
        x[" "]=540; y[" "]=$bottom
        x[","]=217; y[","]=$bottom
        x["."]=860; y["."]=$bottom
        backspace_x=995; backspace_y=$((2000 + dy))
        enter_x=995; enter_y=$bottom
        # Unverified: the middle of Gboard's toolbar row, which the suggestions replace while typing, measured from a
        # screenshot. No suggestion has been tapped on the phone.
        suggest_y=$((1391 + dy))
        ;;
    *)
        echo "GBOARD_DEVICE must be emulator or phone, not $device." >&2
        exit 1
        ;;
esac
suggest_x=(0 242 536 829)

cmds=()
for action in "$@"; do
    case "$action" in
        type:*)
            text="${action#type:}"
            for ((i = 0; i < ${#text}; i++)); do
                c="${text:i:1}"
                cmds+=("input tap ${x[$c]} ${y[$c]}")
            done
            ;;
        space:*)
            # Starts at the end of the spacebar away from the swipe's direction; the finger may then leave the key.
            dx="${action#space:}"
            if ((dx < 0)); then start=780; else start=400; fi
            cmds+=("input swipe $start $bottom $((start + dx)) $bottom 1500")
            ;;
        delswipe:*)
            dx="${action#delswipe:}"
            cmds+=("input swipe $backspace_x $backspace_y $((backspace_x - dx)) $backspace_y 1200")
            ;;
        backspace:*)
            for ((i = 0; i < ${action#backspace:}; i++)); do cmds+=("input tap $backspace_x $backspace_y"); done
            ;;
        enter)
            cmds+=("input tap $enter_x $enter_y")
            ;;
        suggest:*)
            cmds+=("input tap ${suggest_x[${action#suggest:}]} $suggest_y")
            ;;
        tap:*)
            point="${action#tap:}"
            cmds+=("input tap ${point/,/ }")
            ;;
        sleep:*)
            cmds+=("sleep ${action#sleep:}")
            ;;
        *)
            echo "Unknown action $action" >&2
            exit 1
            ;;
    esac
done

# One adb shell for the lot, so that adb's own start-up does not sit between the actions.
script=""
for c in "${cmds[@]}"; do script+="$c; "; done
$adb shell "$script"
