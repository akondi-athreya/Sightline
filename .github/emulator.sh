#!/usr/bin/env bash
# Installs the app on the running emulator, walks through it, runs the self-test, and collects
# screenshots, logs and photos in emulator-artifacts/. `am instrument` always exits 0, so the
# verdict comes from its output.
set -u
OUT=emulator-artifacts
APP=app.sightline
mkdir -p "$OUT"

adb install -r -t app/build/outputs/apk/debug/app-debug.apk || exit 1
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk || exit 1
adb logcat -G 16M
adb logcat -c
timeout 900 adb shell am instrument -w -r \
  -e class "$APP.WalkTest,$APP.SelfTestInstrumentedTest" \
  "$APP.test/androidx.test.runner.AndroidJUnitRunner" | tee "$OUT/instrument.txt"

adb logcat -d -v threadtime > "$OUT/logcat.txt"
adb shell dumpsys gfxinfo "$APP" > "$OUT/gfxinfo.txt"
adb shell dumpsys media.camera > "$OUT/camera.txt"
for part in walk originals selftest session; do
  adb exec-out run-as "$APP" tar c "files/$part" 2>/dev/null | tar x -C "$OUT" 2>/dev/null
done

echo "== self-test"; cat "$OUT"/files/selftest/* 2>/dev/null | cut -c1-600 | head -200
echo "== app log"; grep -E "AndroidRuntime|Sightline|FATAL|ANR in app.sightline" "$OUT/logcat.txt" | cut -c1-400 | tail -300
echo "== frames"; head -40 "$OUT/gfxinfo.txt"

if grep -q 'FAILURES!!!\|INSTRUMENTATION_FAILED\|Process crashed' "$OUT/instrument.txt" || ! grep -q 'OK (' "$OUT/instrument.txt"; then
  echo "EMULATOR CHECK FAILED"
  exit 1
fi
echo "EMULATOR CHECK PASSED"
