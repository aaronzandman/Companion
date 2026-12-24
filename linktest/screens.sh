#!/bin/bash
# Opens the app on an emulator, runs the pretend-van demo and takes pictures. Used by linktest.yml.
P=com.aaronzandman.linktest; mkdir -p shots
adb install -r -g linktest-debug.apk
adb shell am start -W -n $P/.MainActivity; sleep 4; adb exec-out screencap -p > shots/1-start.png
adb shell am broadcast -n $P/.DemoReceiver; sleep 3; adb exec-out screencap -p > shots/2-running.png
sleep 60; adb exec-out screencap -p > shots/3-result.png
adb shell input swipe 500 1800 500 700 300; sleep 2; adb exec-out screencap -p > shots/4-below.png
adb shell input swipe 500 1800 500 300 300; sleep 2; adb exec-out screencap -p > shots/5-bottom.png
adb shell am broadcast -n $P/.DemoReceiver --ez silent true; sleep 45; adb exec-out screencap -p > shots/6-silent.png
adb shell "run-as $P sh -c 'cat files/reports/*'" > shots/reports.txt
adb logcat -d -b crash > shots/crash.txt; adb logcat -d | grep -E "AndroidRuntime|FATAL" > shots/fatal.txt
adb shell pidof $P > shots/alive.txt
# Say in the log what happened, so a failure can be understood. The check itself is the last line.
echo "== app process: $(cat shots/alive.txt)"; echo "== crash buffer:"; cat shots/crash.txt; echo "== lines the check matched:"; head -40 shots/fatal.txt
echo "== saved reports:"; head -c 9000 shots/reports.txt
test ! -s shots/fatal.txt
