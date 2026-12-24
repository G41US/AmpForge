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
tapd() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  adb pull /sdcard/ui.xml /tmp/ui.xml >/dev/null 2>&1
  b=$(grep -o "content-desc=\"$1\"[^>]*bounds=\"[^\"]*\"" /tmp/ui.xml | head -1 | sed 's/.*bounds="\[\([0-9]*\),\([0-9]*\)\]\[\([0-9]*\),\([0-9]*\)\]"/\1 \2 \3 \4/')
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
tap WAH; shot 1e2_wah_editor
tap OCTAVE; shot 1e3_octave_editor
adb shell input swipe 540 1700 540 700 600; sleep 1; shot 1f_looper
adb shell input swipe 540 1700 540 500 300; sleep 1; shot 1g_bottom
tab 1; shot 2_practice_tuner
tap Drums; shot 2b_practice_drums
tap Looper; shot 2c_practice_looper
tab 2; shot 9_studio
tab 3; sleep 4; shot 3_presets_songs
tapd "Stage mode"; sleep 2; shot 7_stage
tap Setlist; sleep 2; shot 7b_setlist
adb shell input keyevent KEYCODE_BACK; sleep 1
adb shell input keyevent KEYCODE_BACK; sleep 1
tap Mine; sleep 1; shot 3b_presets_mine
tap Songs; sleep 1
tab 4; shot 4_settings
tab 3; sleep 3
tap Backing; sleep 12; shot 6_play_along
tapd Record; sleep 1; shot 6c_record_choice
adb shell input keyevent KEYCODE_BACK; sleep 1
adb shell input swipe 540 1700 540 700 400; sleep 2; shot 6b_play_along_scrolled
adb shell input keyevent KEYCODE_BACK; sleep 1
adb shell input keyevent KEYCODE_BACK; sleep 1
tab 3; sleep 3
tap Songs; sleep 1; adb shell input tap 540 744; sleep 1
adb shell input text "Halo%sBeyonce"; sleep 1
tap "Search online"; sleep 8; shot 11_online_results
adb shell input swipe 540 1700 540 900 400; sleep 2; shot 11b_online_results_scrolled
adb shell input keyevent KEYCODE_BACK
tab 4; tab 3; sleep 2; shot 11c_search_kept
tap Clear; sleep 1; adb shell input tap 540 744; sleep 1
adb shell input text "kiss%sit%sbetter%sx%spurple%srain"; adb shell input keyevent KEYCODE_BACK; sleep 1
tap "Search online"; sleep 15; shot 11d_mashup
tap Clear; sleep 1; adb shell input tap 540 744; sleep 1
adb shell input text "what%sonce%swas%shers"; adb shell input keyevent KEYCODE_BACK; sleep 1
tap "Search online"; sleep 12; shot 11e_search_hers
tap "Play along"; sleep 30; shot 11f_matched_tone
adb shell input keyevent KEYCODE_BACK; sleep 2
# Large text check
adb shell settings put system font_scale 1.5; sleep 2
tab 0; sleep 2; shot 10_rig_large_text
tab 4; sleep 2; shot 10b_settings_large_text
adb shell settings put system font_scale 1.0
adb logcat -d | grep -iE "AmpForge|FATAL|AndroidRuntime" | tail -80 >> shots/log.txt
exit 0
