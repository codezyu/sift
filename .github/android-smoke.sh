#!/usr/bin/env bash
set -euo pipefail
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/emulator:$ANDROID_HOME/platform-tools:$PATH"
mkdir -p diagnostics
image='system-images;android-34;default;x86_64'
timeout 200 sdkmanager 'emulator' 'platform-tools' "$image"
export ANDROID_AVD_HOME="$HOME/.android/avd"
mkdir -p "$ANDROID_AVD_HOME"
echo no | avdmanager create avd --force -n sift -k "$image" -d pixel_6
if [[ ! -f "$ANDROID_AVD_HOME/sift.ini" ]]; then
    ini=$(find "$HOME" "$RUNNER_TEMP" -name sift.ini -print -quit)
    test -n "$ini"
    export ANDROID_AVD_HOME="$(dirname "$ini")"
fi
emulator -list-avds | grep -Fx sift
config="$ANDROID_AVD_HOME/sift.avd/config.ini"
sed -i '/^disk.dataPartition.size/d' "$config"
echo 'disk.dataPartition.size=2048M' >> "$config"
adb start-server
emulator -avd sift -partition-size 2048 -no-window -no-snapshot -no-audio -no-boot-anim -gpu swiftshader -cores 2 -memory 2048 > diagnostics/emulator.log 2>&1 &
pid=$!
function collect_logs() {
    timeout 10 adb logcat -d -t 800 > diagnostics/logcat.txt || true
    kill "$pid" || true
}
trap collect_logs EXIT
for _ in {1..60}; do
    kill -0 "$pid" || { tail -30 diagnostics/emulator.log; exit 1; }
    if adb devices | grep -q '^emulator-'; then break; fi
    sleep 2
done
timeout 180 bash -c 'until adb shell getprop sys.boot_completed | grep -q 1; do sleep 3; done'
adb shell input keyevent 82
adb shell wm dismiss-keyguard
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0
timeout 45 adb install -r -t Sift-debug.apk
timeout 45 adb install -r -t app-debug-androidTest.apk
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell input keyevent KEYCODE_BACK
adb shell input keyevent KEYCODE_HOME
adb shell dumpsys window | grep mCurrentFocus > diagnostics/focus.txt || true
timeout 60 adb shell am instrument -w app.sift.reader.test/androidx.test.runner.AndroidJUnitRunner | tee diagnostics/bridge.txt
grep -E '^OK \([1-9][0-9]* tests?\)' diagnostics/bridge.txt
for phase in write restore empty; do
    adb shell am force-stop app.sift.reader
    timeout 45 adb shell am instrument -w -e cookiePhase "$phase" -e class 'app.sift.reader.ZhihuSessionTest#acrossProcesses' app.sift.reader.test/androidx.test.runner.AndroidJUnitRunner | tee "diagnostics/session-$phase.txt"
    grep -F 'OK (1 test)' "diagnostics/session-$phase.txt"
done
adb shell am start -W -n app.sift.reader/.ReaderActivity
sleep 4
for attempt in 1 2 3; do
    adb shell uiautomator dump /sdcard/sift.xml
    adb pull /sdcard/sift.xml diagnostics/reader.xml
    # A slow emulator boot sometimes leaves a launcher ANR covering Sift.
    # Only dismiss that specific system dialog, never an app failure.
    if ! grep -q 'Quickstep isn.t responding' diagnostics/reader.xml; then break; fi
    cp diagnostics/reader.xml "diagnostics/launcher-$attempt.xml"
    adb shell input keyevent KEYCODE_BACK
    adb shell am start -W -n app.sift.reader/.ReaderActivity
    sleep 3
done
adb exec-out screencap -p > diagnostics/reader.png
for tab in 主页 书库 设置; do
    grep -q "text=\"$tab\"" diagnostics/reader.xml
done
grep -q 'content-desc="搜索"' diagnostics/reader.xml
