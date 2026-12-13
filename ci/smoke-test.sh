#!/usr/bin/env bash
# Installs NaoTube on the CI emulator, drives it with remote-control keys and takes
# screenshots of each screen, so every build can be checked visually.
set -x
mkdir -p shots

shot() {
  adb exec-out screencap -p > "shots/$1.png"
}

key() {
  adb shell input keyevent "$1"
  sleep "${2:-1.5}"
}

adb install -r NaoTube.apk
adb logcat -c
adb shell am start -W -n com.naotube.tv/.MainActivity
sleep 30
shot 01-accueil

key KEYCODE_DPAD_DOWN 3
shot 02-rangee
key KEYCODE_DPAD_RIGHT 3
shot 03-focus
key KEYCODE_DPAD_CENTER 15
shot 04-fiche-video
key KEYCODE_DPAD_CENTER 30
shot 05-lecteur
key KEYCODE_DPAD_UP 2
shot 06-controles
key KEYCODE_BACK 2
key KEYCODE_BACK 4
shot 07-retour

# Other screens, opened directly (debug extra understood by MainActivity)
for screen in search subscriptions library settings; do
  adb shell am force-stop com.naotube.tv
  adb shell am start -W -n com.naotube.tv/.MainActivity --es naotube.screen "$screen"
  sleep 8
  shot "08-$screen"
done


# Search typed with the remote, like on the TV: field -> keyboard -> "search" key, then arrows.
adb shell am force-stop com.naotube.tv
adb shell am start -W -n com.naotube.tv/.MainActivity --es naotube.screen search
sleep 8
key KEYCODE_DPAD_CENTER 2
adb shell input text squeezie
sleep 4
shot 10-search-typed
key KEYCODE_ENTER 12
shot 11-search-submitted
key KEYCODE_DPAD_RIGHT 2
shot 12-search-right
key KEYCODE_DPAD_RIGHT 2
key KEYCODE_DPAD_DOWN 2
shot 13-search-down
key KEYCODE_DPAD_LEFT 2
key KEYCODE_DPAD_LEFT 2
key KEYCODE_DPAD_LEFT 2
shot 14-search-rail
key KEYCODE_DPAD_RIGHT 2
shot 15-search-back-right

# Same, but picking a suggestion chip ("recherche rapide").
adb shell am force-stop com.naotube.tv
adb shell am start -W -n com.naotube.tv/.MainActivity --es naotube.screen search
sleep 8
key KEYCODE_DPAD_CENTER 2
adb shell input text squeez
sleep 4
key KEYCODE_BACK 2
key KEYCODE_DPAD_DOWN 2
shot 16-chip-focus
key KEYCODE_DPAD_CENTER 12
shot 17-chip-results
key KEYCODE_DPAD_RIGHT 2
shot 18-chip-right
key KEYCODE_DPAD_DOWN 2
shot 19-chip-down
key KEYCODE_DPAD_UP 2
key KEYCODE_DPAD_UP 2
key KEYCODE_DPAD_UP 2
shot 20-back-to-field
key KEYCODE_DPAD_RIGHT 2
shot 21-field-right-mic

# YouTube account: sign-in screen, then ask Google for a code (nobody enters it).
adb shell am force-stop com.naotube.tv
adb shell am start -W -n com.naotube.tv/.MainActivity --es naotube.screen account
sleep 8
shot 22-account
key KEYCODE_DPAD_CENTER 12
shot 23-account-code

adb logcat -d > shots/logcat.txt
adb logcat -d -b crash > shots/crash.txt || true
grep -E "AndroidRuntime|FATAL EXCEPTION|NaoTube" shots/logcat.txt > shots/errors.txt || true
exit 0
