adb shell wm size 1080x2340; adb shell wm density 450
adb install -g app.apk; [ -f appb.apk ] && adb install -g appb.apk
adb logcat -c
timeout 1500 python3 -u tools/$T.py 2>&1
exit 0
