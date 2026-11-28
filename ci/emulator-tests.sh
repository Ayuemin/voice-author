#!/usr/bin/env bash
set -euo pipefail
mkdir -p app/build/device-evidence
gradle --no-daemon assembleDebug assembleDebugAndroidTest
adb shell wm density 420
adb shell wm size
adb shell wm density
adb shell screenrecord --time-limit 160 /data/local/tmp/voice-author-test.mp4 &
recorder=$!
set +e
gradle --no-daemon connectedDebugAndroidTest
result=$?
adb shell pkill -INT screenrecord
wait "$recorder"
adb pull /data/local/tmp/voice-author-test.mp4 app/build/device-evidence/smoke.mp4
adb exec-out screencap -p > app/build/device-evidence/final.png
adb logcat -d -s SyntheticNativeTest:I AndroidRuntime:E > app/build/device-evidence/logcat.txt
adb pull /sdcard/Download/VoiceAuthorTest/geometry.json app/build/device-evidence/geometry.json || true
adb pull /sdcard/Pictures/VoiceAuthorTest/mechanism.png app/build/device-evidence/mechanism.png || true
exit "$result"
