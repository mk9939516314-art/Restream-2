#!/usr/bin/env bash
# Runs inside the emulator job: install, stream to a local RTMP server, record evidence.
set -x
mkdir -p out
PKG=com.restream.app
adb install -r -g android/app/build/outputs/apk/debug/app-debug.apk
adb shell appops set $PKG PROJECT_MEDIA allow
adb shell appops set $PKG SYSTEM_ALERT_WINDOW allow
if [ -f ci/seed.sh ]; then bash ci/seed.sh; fi
adb shell settings put global hide_error_dialogs 1
sleep 45
adb logcat -c
: > out/runs.txt
for run in 1 2 3 4; do
  adb shell am force-stop $PKG
  timeout 150 ffmpeg -nostdin -y -listen 1 -i rtmp://0.0.0.0:1935/live/test -t 30 -c copy out/stream.flv > out/ffmpeg.log 2>&1 &
  FF=$!
  sleep 3
  adb shell am start -n $PKG/.E2eActivity --es url rtmp://10.0.2.2:1935/live/test --ei long 2560 --ei fps 60
  sleep 22
  adb exec-out screencap -p > out/device.png
  wait $FF
  echo "run $run: video frames = $(ffprobe -v error -select_streams v -count_packets -show_entries stream=nb_read_packets -of csv=p=0 out/stream.flv)" >> out/runs.txt
done
ffprobe -v error -show_entries stream=codec_name,width,height -show_entries format=duration out/stream.flv > out/probe.txt 2>&1
ffmpeg -nostdin -y -sseof -2 -i out/stream.flv -frames:v 1 -vf scale=540:-2 out/frame.png >/dev/null 2>&1
# floating controls, opened
adb shell input tap 120 300; sleep 1; adb exec-out screencap -p > out/panel.png
adb shell am startservice -n $PKG/.StreamService -a com.restream.app.STOP || true
adb shell am force-stop $PKG
# record without going live
adb shell am start -n $PKG/.E2eActivity --ei long 1280
sleep 10
adb shell am start -n $PKG/.E2eActivity --es screen stop
sleep 4
adb shell am force-stop $PKG
adb shell ls -l /sdcard/Android/data/$PKG/files/Movies > out/recordings.txt 2>&1
mkdir -p rec && adb pull /sdcard/Android/data/$PKG/files/Movies rec/ || true
for f in $(find rec -name '*.mp4'); do ffprobe -v error -show_entries stream=codec_name,width,height -show_entries format=duration $f >> out/recordings.txt 2>&1; done
for s in home setup studio videos; do
  adb shell am force-stop $PKG
  adb shell am start -n $PKG/.E2eActivity --es screen $s; sleep 5
  adb exec-out screencap -p > out/$s.png
done
adb logcat -d | grep -iE " RESTREAM|AndroidRuntime|pedro|MainRender|GlStream|SurfaceManager|eglCreate|EGL_emulation|GL error|shader|compositor" | grep -v "at android\." | tail -250 > out/logcat.txt
rm -f out/stream.flv
true
