#!/usr/bin/env bash
# Installs the app on the running emulator, walks through it, runs the self-test, and collects
# screenshots, logs and photos in emulator-artifacts/. `am instrument` always exits 0, so the
# verdict comes from its output.
set -u
OUT=emulator-artifacts
APP=app.sightline
mkdir -p "$OUT"

adb install -r -t phones/app-debug.apk || exit 1
adb install -r -t phones/app-debug-androidTest.apk || exit 1
# A computer that draws the screen in software is not a phone: fewer pixels for the slower ones, and
# no "isn't responding" boxes about the system itself. A frozen Sightline is still looked for below.
sdk=$(adb shell getprop ro.build.version.sdk | tr -d '\r')
if [ "$sdk" -ge 29 ] && [ "$sdk" -lt 34 ]; then adb shell wm size 720x1600; adb shell wm density 320; fi
adb shell settings put global hide_error_dialogs 1
# A phone that has just started is busy with itself.
for i in $(seq 1 12); do
  load=$(adb shell dumpsys cpuinfo | grep -m1 '^Load' | sed 's/[^0-9]*\([0-9]*\).*/\1/'); echo "load $load"; [ "${load:-0}" -lt 4 ] && break; sleep 10
done
# A photo with more than one good photo in it (COCO val2017), only for this test: it is not kept in the repository.
curl -fsS --retry 4 --max-time 60 -o several.jpg https://s3.amazonaws.com/images.cocodataset.org/val2017/000000356261.jpg \
  || { echo "EMULATOR CHECK FAILED: no test photo"; exit 1; }
adb push several.jpg /data/local/tmp/several.jpg > /dev/null; adb shell chmod 644 /data/local/tmp/several.jpg
adb logcat -G 16M
adb logcat -c
# All of it, or only what TESTS names, like "WalkTest#firstVisit SidewaysTest": then no random taps and no update.
TESTS=${TESTS:-all}; TESTS=${TESTS//,/ }
ALL="WalkTest SidewaysTest SelfTestInstrumentedTest"
if [ "$TESTS" = all ]; then only=$ALL; else only=$TESTS; fi
for test in $only; do
  # Gravity along the phone's side: someone holds it sideways.
  if [ "${test%%#*}" = SidewaysTest ]; then timeout 30 adb emu sensor set acceleration 9.81:0:0; fi
  timeout 600 adb shell am instrument -w -r -e class "$APP.$test" \
    "$APP.test/androidx.test.runner.AndroidJUnitRunner" > "$OUT/instrument-$test.txt"
  if [ $? -eq 124 ]; then
    echo "INSTRUMENTATION_FAILED: $test was stuck" >> "$OUT/instrument-$test.txt"
    timeout 60 adb root > /dev/null; sleep 3; timeout 60 adb wait-for-device
    timeout 60 adb shell "debuggerd -j \$(pidof $APP)" > "$OUT/stuck-$test.txt" 2>&1
    echo "== $test is stuck here"
    grep -A45 -E '^"(main|Instr:|sightline|DefaultDispatcher|CameraX|pool-)' "$OUT/stuck-$test.txt" | head -400
    timeout 60 adb exec-out screencap -p > "$OUT/stuck-$test.png"
    timeout 60 adb shell am force-stop "$APP"
  fi
  if [ "${test%%#*}" = SidewaysTest ]; then timeout 30 adb emu sensor set acceleration 0:9.81:0; fi
  grep -v 'STATUS: \(class\|current\|id\|numtests\)' "$OUT/instrument-$test.txt"
done
cat "$OUT"/instrument-*.txt > "$OUT/instrument.txt"

timeout 60 adb logcat -d -v threadtime > "$OUT/logcat.txt"
timeout 60 adb logcat -c

if [ "$TESTS" = all ]; then
# Random taps and swipes: nothing may crash or freeze.
timeout 600 adb shell monkey -p "$APP" -s 7 --throttle 120 --pct-syskeys 0 --pct-rotation 0 -v 2000 > "$OUT/monkey.txt" 2>&1
echo "== random taps"; grep -E "CRASH|ANR|NOT RESPONDING|Short Msg|Long Msg|Events injected|finished|aborted|^// +at " "$OUT/monkey.txt" | head -40

timeout 60 adb logcat -d -v threadtime > "$OUT/logcat-taps.txt"
grep -A25 "FATAL EXCEPTION\|ANR in app.sightline" "$OUT/logcat-taps.txt" | cut -c1-250 | head -80
fi
timeout 60 adb shell dumpsys gfxinfo "$APP" > "$OUT/gfxinfo.txt"
timeout 60 adb shell dumpsys media.camera > "$OUT/camera.txt"
for part in walk originals selftest session; do
  timeout 60 adb exec-out run-as "$APP" tar c "files/$part" 2>/dev/null | tar x -C "$OUT" 2>/dev/null
done

# A real update to the next version, which ends the app and so the test too.
NEXT=phones/next/app-debug.apk
if [ "$TESTS" = all ] && [ -f "$NEXT" ]; then
  old=$(adb shell dumpsys package "$APP" | grep -o -m1 'versionCode=[0-9]*' | cut -d= -f2)
  want=$((old + 1))
  size=$(stat -c %s "$NEXT"); sum=$(sha256sum "$NEXT" | cut -d' ' -f1)
  bad=$(printf '0%.0s' $(seq 64))
  describe() { echo "{\"versionCode\":$want,\"versionName\":\"next\",\"file\":\"next.apk\",\"size\":$size,\"sha256\":\"$1\",\"notes\":[\"A test of the update\"]}"; }
  describe "$bad" > "$OUT/update-damaged.json"; describe "$sum" > "$OUT/update.json"
  adb push "$NEXT" /data/local/tmp/next.apk > /dev/null
  adb push "$OUT/update-damaged.json" "$OUT/update.json" /data/local/tmp/ > /dev/null
  adb shell chmod 644 /data/local/tmp/next.apk /data/local/tmp/update.json /data/local/tmp/update-damaged.json
  adb shell appops set "$APP" REQUEST_INSTALL_PACKAGES allow
  timeout 60 adb logcat -c
  for test in aDamagedFileIsRefused theUpdateGoesIn; do
    timeout 300 adb shell am instrument -w -r -e class "$APP.UpdateTest#$test" \
      "$APP.test/androidx.test.runner.AndroidJUnitRunner" > "$OUT/update-$test.txt"
    echo "== $test"; grep -v 'STATUS: \(class\|current\|id\|numtests\)' "$OUT/update-$test.txt" | head -30
  done
  sleep 5
  now=$(adb shell dumpsys package "$APP" | grep -o -m1 'versionCode=[0-9]*' | cut -d= -f2)
  echo "== update: from $old to $now, wanted $want"
  timeout 60 adb logcat -d -v threadtime | grep -i "update\.\|PackageInstaller\|SightlineWalk" | cut -c1-260 | tail -40
  grep -q 'OK (1' "$OUT/update-aDamagedFileIsRefused.txt" || echo "UPDATE FAILED: the damaged file" >> "$OUT/instrument.txt"
  [ "$now" = "$want" ] || echo "UPDATE FAILED: still $now" >> "$OUT/instrument.txt"
  timeout 60 adb exec-out run-as "$APP" tar c files/walk 2>/dev/null | tar x -C "$OUT" 2>/dev/null
  # The new version opens, with the photos still there.
  adb shell am start -W -n "$APP/.MainActivity" > /dev/null; sleep 5
  [ -n "$(adb shell pidof "$APP")" ] || echo "UPDATE FAILED: the new version does not open" >> "$OUT/instrument.txt"
fi

echo "== self-test"; cat "$OUT"/files/selftest/* 2>/dev/null | cut -c1-600 | head -200
echo "== walk"; grep "SightlineWalk" "$OUT/logcat.txt" | cut -c1-300
echo "== events"; grep -v "analysis.frame" "$OUT/files/walk/events.txt" 2>/dev/null | cut -c1-300 | tail -250
echo "== app log"; grep -E "AndroidRuntime|SightlineLib|SightlineSelf|FATAL|ANR in app.sightline" "$OUT/logcat.txt" | cut -c1-400 | tail -80
echo "== gallery"; timeout 60 adb shell "ls -l /sdcard/Pictures/Sightline /sdcard/DCIM/Sightline /sdcard/DCIM/Camera /sdcard/Pictures" 2>&1 | head -30
echo "== camera warnings"; grep -E " [EW] ([^ ]*[Cc]amera|CXCP|ImageCapture|BufferQueue)[^ ]* *:" "$OUT/logcat.txt" | cut -c1-260 | uniq | grep -v "Detaching \[\]\|stream use case" | head -120
echo "== camera log"; grep -E " (CXCP|CameraX|ImageCapture|CaptureSession|Camera3-|EmulatedCamera|CameraService|TakePicture)[^ ]* *:| [EW] [^ ]*[Cc]amera" "$OUT/logcat.txt" | cut -c1-330 | grep -v "^.*SightlineCapture.*	at" | grep -v "UseCaseCameraState\|RequestControlImpl\|UseCase \|resolveSpecs" | tail -200
echo "== frames"; head -40 "$OUT/gfxinfo.txt"

if [ "$TESTS" = all ] && ! grep -q "Monkey finished" "$OUT/monkey.txt"; then echo "RANDOM TAPS FAILED" >> "$OUT/instrument.txt"; fi
if grep -q "ANR in app.sightline" $(ls "$OUT"/logcat*.txt); then echo "RANDOM TAPS FAILED: Sightline froze" >> "$OUT/instrument.txt"; fi
if grep -q 'UPDATE FAILED\|RANDOM TAPS FAILED\|FAILURES!!!\|INSTRUMENTATION_FAILED\|Process crashed' "$OUT/instrument.txt" || [ "$(grep -c 'OK (' "$OUT/instrument.txt")" -ne "$(wc -w <<< "$only")" ]; then
  echo "EMULATOR CHECK FAILED"
  exit 1
fi
echo "EMULATOR CHECK PASSED"
