#!/usr/bin/env bash
# Runs inside the emulator job: install, stream to a local RTMP server, record evidence.
set -x
mkdir -p out
PKG=com.restream.app
adb install -r -g android/app/build/outputs/apk/debug/app-debug.apk
adb shell appops set $PKG PROJECT_MEDIA allow
adb shell appops set $PKG SYSTEM_ALERT_WINDOW allow
if [ -f ci/seed.sh ]; then bash ci/seed.sh; fi
adb logcat -c
timeout 90 ffmpeg -nostdin -y -listen 1 -i rtmp://0.0.0.0:1935/live/test -t 20 -c copy out/stream.flv > out/ffmpeg.log 2>&1 &
FF=$!
sleep 3
adb shell am start -n $PKG/.E2eActivity --es url rtmp://10.0.2.2:1935/live/test --ei long 2560 --ei fps 60
sleep 20
adb exec-out screencap -p > out/device.png
wait $FF
ffprobe -v error -show_entries stream=codec_name,width,height -show_entries format=duration out/stream.flv > out/probe.txt 2>&1
ffmpeg -nostdin -y -sseof -2 -i out/stream.flv -frames:v 1 -vf scale=540:-2 out/frame.png >/dev/null 2>&1
adb shell am start -n $PKG/.MainActivity; sleep 4; adb exec-out screencap -p > out/home.png
if [ -f ci/tour.sh ]; then bash ci/tour.sh; fi
adb logcat -d | grep -E "RESTREAM|AndroidRuntime|FATAL|NullPointer|at com\.|Caused by" | head -150 > out/logcat.txt
rm -f out/stream.flv
true
