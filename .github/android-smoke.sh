#!/usr/bin/env bash
set -euo pipefail
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/emulator:$ANDROID_HOME/platform-tools:$PATH"
mkdir -p diagnostics
image='system-images;android-34;default;x86_64'
timeout 200 sdkmanager 'emulator' 'platform-tools' "$image"
echo no | avdmanager create avd --force -n sift -k "$image" -d pixel_6
adb start-server
emulator -avd sift -no-window -no-snapshot -no-audio -no-boot-anim -gpu swiftshader_indirect -cores 2 -memory 2048 > diagnostics/emulator.log 2>&1 &
pid=$!
function collect_logs() {
    timeout 10 adb logcat -d -t 800 > diagnostics/logcat.txt || true
    kill "$pid" || true
}
trap collect_logs EXIT
timeout 90 adb wait-for-device
timeout 180 bash -c 'until adb shell getprop sys.boot_completed | grep -q 1; do sleep 3; done'
adb shell input keyevent 82
timeout 45 adb install -r -t Sift-debug.apk
timeout 45 adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
timeout 60 adb shell am instrument -w app.sift.reader.test/androidx.test.runner.AndroidJUnitRunner | tee diagnostics/bridge.txt
grep -F 'OK (1 test)' diagnostics/bridge.txt
adb shell am start -W -n app.sift.reader/.ReaderActivity
sleep 4
adb exec-out screencap -p > diagnostics/reader.png
adb shell uiautomator dump /sdcard/sift.xml
adb pull /sdcard/sift.xml diagnostics/reader.xml
grep -q '咖啡为什么能提神' diagnostics/reader.xml
