mkdir -p shots
adb shell wm size 1080x2340; adb shell wm density 450
adb install -g android/app/build/outputs/apk/release/app-release.apk
adb logcat -c
python3 tools/ui_test.py "$(cat tools/start.txt)" 2>&1 | tee shots/out.txt
adb logcat -d > shots/logcat.txt
grep -n "FATAL\|AndroidRuntime" -A14 shots/logcat.txt | head -60 || true
exit 0
