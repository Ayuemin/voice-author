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
for file in mechanism.png geometry.json; do
  adb exec-out run-as io.github.ayuemin.voiceauthor cat "files/evidence/$file" > "app/build/device-evidence/$file" || true
done
exit "$result"
