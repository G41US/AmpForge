#!/bin/sh
# Installs the debug build, grants the mic, and screenshots each tab.
mkdir -p shots
apk=$(find app/build -name "app-debug.apk" | head -1)
echo "apk: $apk" > shots/log.txt
adb install -r -t -g "$apk" >> shots/log.txt 2>&1

sleep 20
adb shell am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS >/dev/null 2>&1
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
# Tab bar: 5 equal tabs, centred ~2265 px down on a 1080x2400 Pixel 6.
tab() { adb shell am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS >/dev/null 2>&1; adb shell input tap $(( 108 + 216 * $1 )) 2265; sleep 3; }
shot 1_rig
adb shell input swipe 540 1700 540 900 600; sleep 1; shot 1b_amp
adb shell input swipe 900 1100 150 1100 300; sleep 2; shot 1c_amp_swiped
adb shell input swipe 540 1700 540 700 600; sleep 1; shot 1d_cab_pedals
adb shell input swipe 540 1700 540 700 600; sleep 1; tap NOISE; shot 1e_pedal_editor
adb shell input swipe 540 1700 540 700 600; sleep 1; shot 1f_looper
adb shell input swipe 540 1700 540 500 300; sleep 1; shot 1g_bottom
tab 1; shot 2_tuner
tab 2; sleep 4; shot 3_presets_songs
adb shell input tap 894 958; sleep 12; shot 6_preset_backing
adb shell input swipe 540 1700 540 700 400; sleep 2; shot 6b_preset_backing_scrolled
tab 2; sleep 3
tap Styles;   shot 3b_presets_styles
tap Stage; sleep 2; shot 7_stage
adb shell input keyevent KEYCODE_BACK; sleep 1
tab 3; shot 5_backing
adb shell input tap 540 640; sleep 1
adb shell input text "Wonderwall%sOasis"; sleep 1
adb shell input keyevent KEYCODE_ENTER; sleep 12
shot 5b_backing_results
adb shell input swipe 540 1700 540 700 400; sleep 2
shot 5c_backing_scrolled
tab 4; shot 4_settings
tab 0; sleep 2; tap Video; sleep 6; shot 8_video
adb shell input keyevent KEYCODE_BACK; sleep 1
adb logcat -d | grep -iE "AmpForge|FATAL|AndroidRuntime" | tail -80 >> shots/log.txt
exit 0
