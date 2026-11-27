#!/bin/sh
# Installs the debug build, grants the mic, and screenshots each tab.
mkdir -p shots
apk=$(find app/build -name "app-debug.apk" | head -1)
echo "apk: $apk" > shots/log.txt
adb install -r -t -g "$apk" >> shots/log.txt 2>&1

adb shell am start -n com.g41us.ampforge/.MainActivity
sleep 8
shot() { adb exec-out screencap -p > "shots/$1.png"; }
tap() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  adb pull /sdcard/ui.xml /tmp/ui.xml >/dev/null 2>&1
  b=$(grep -o "text=\"$1\"[^>]*bounds=\"[^\"]*\"" /tmp/ui.xml | head -1 | sed 's/.*bounds="\[\([0-9]*\),\([0-9]*\)\]\[\([0-9]*\),\([0-9]*\)\]"/\1 \2 \3 \4/')
  [ -z "$b" ] && { echo "not found: $1" >> shots/log.txt; return 0; }
  set -- $b
  adb shell input tap $(( ($1 + $3) / 2 )) $(( ($2 + $4) / 2 ))
  sleep 2
}
shot 1_rig
adb shell input swipe 540 1800 540 900 500; sleep 1
shot 1b_rig_scrolled
tap Neural
shot 1c_neural_sheet
adb shell input keyevent KEYCODE_BACK; sleep 1
adb shell input swipe 540 1900 540 200 300; sleep 1
adb shell input swipe 540 1900 540 200 300; sleep 1
shot 1d_rig_bottom
tap Tuner;    shot 2_tuner
tap Presets;  shot 3_presets
tap Settings; shot 4_settings
tap Input;    shot 5_input_picker
adb logcat -d | grep -iE "AmpForge|FATAL|AndroidRuntime" | tail -80 >> shots/log.txt
exit 0
