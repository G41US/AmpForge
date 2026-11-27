#!/bin/sh
# Installs the debug build, grants the mic, and screenshots each tab.
set -x
apk=$(find app/build -name "app-debug.apk" | head -1)
adb install -r -g "$apk"
mkdir -p shots
adb shell am start -n com.g41us.ampforge/.MainActivity
sleep 8
adb exec-out screencap -p > shots/1_rig.png
tap() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null
  adb pull /sdcard/ui.xml /tmp/ui.xml >/dev/null
  b=$(grep -o "text=\"$1\"[^>]*bounds=\"[^\"]*\"" /tmp/ui.xml | head -1 | sed 's/.*bounds="\[\([0-9]*\),\([0-9]*\)\]\[\([0-9]*\),\([0-9]*\)\]"/\1 \2 \3 \4/')
  set -- $b
  adb shell input tap $(( ($1 + $3) / 2 )) $(( ($2 + $4) / 2 ))
  sleep 2
}
adb shell input swipe 540 1800 540 500 400; sleep 1
adb exec-out screencap -p > shots/1b_rig_scrolled.png
adb shell input swipe 540 1800 540 300 400; sleep 1
adb exec-out screencap -p > shots/1c_rig_bottom.png
tap Neural
adb exec-out screencap -p > shots/1d_neural.png
tap Tuner;    adb exec-out screencap -p > shots/2_tuner.png
tap Presets;  adb exec-out screencap -p > shots/3_presets.png
tap Settings; adb exec-out screencap -p > shots/4_settings.png
tap Input;    adb exec-out screencap -p > shots/5_input_picker.png
adb logcat -d | grep -iE "AmpForge|FATAL|AndroidRuntime" | tail -80 > shots/log.txt
exit 0
