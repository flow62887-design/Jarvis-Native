#!/usr/bin/env bash
# Smoke test for Jarvis 5.0 on a booted emulator.
# Runs inside the emulator-test workflow (adb is already connected).
# Bar: the APK installs, the app launches and stays alive, and logcat
# shows no FATAL EXCEPTION. Deep UI driving (voice commands, Live
# sessions) is out of scope here — that is phone testing.
#
# Usage: bash scripts/emu-smoke.sh <api-level>
# Output: emu-out-<api>/ (screenshots + logcat + android-version.txt)
#
# Note: the debug APK's package is com.jarvisvoice.app.debug (the
# applicationIdSuffix in app/build.gradle.kts), so it installs alongside
# the old 4.21.7 (com.jarvisvoice.app) without conflict.
set -u
API="$1"
OUT="emu-out-$API"
mkdir -p "$OUT"

APK=$(ls apk/*.apk | head -n 1)
echo "Installing $APK ..."
adb install -r "$APK" || { echo "install failed"; adb logcat -d > "$OUT/logcat.txt"; exit 1; }

# Grant the dangerous permissions up front so the first launch does not
# stall on permission dialogs (failures are ignored: POST_NOTIFICATIONS
# does not exist as a runtime permission before API 33).
adb shell pm grant com.jarvisvoice.app.debug android.permission.RECORD_AUDIO || true
adb shell pm grant com.jarvisvoice.app.debug android.permission.CAMERA || true
adb shell pm grant com.jarvisvoice.app.debug android.permission.CALL_PHONE || true
adb shell pm grant com.jarvisvoice.app.debug android.permission.READ_CONTACTS || true
adb shell pm grant com.jarvisvoice.app.debug android.permission.POST_NOTIFICATIONS || true

adb logcat -c

echo "Launching Jarvis ..."
adb shell am start -W -n com.jarvisvoice.app.debug/com.jarvisvoice.app.MainActivity \
  || { echo "launch failed"; adb logcat -d > "$OUT/logcat.txt"; exit 1; }

# First launch renders the conversation screen; give it time.
sleep 15

adb exec-out screencap -p > "$OUT/home.png"

# The app must still be alive (process present) and in the foreground.
if ! adb shell pidof com.jarvisvoice.app.debug > "$OUT/pid.txt"; then
  echo "APP NOT RUNNING after launch"
  adb logcat -d > "$OUT/logcat.txt"
  exit 1
fi
adb shell dumpsys window windows | grep -i "mCurrentFocus" > "$OUT/focus.txt" || true
adb shell getprop ro.build.version.release > "$OUT/android-version.txt"

adb logcat -d > "$OUT/logcat.txt"

if grep -q "FATAL EXCEPTION" "$OUT/logcat.txt"; then
  echo "CRASH FOUND in logcat"
  grep -A 20 "FATAL EXCEPTION" "$OUT/logcat.txt" | head -60
  exit 1
fi

echo "Smoke OK on API $API"
