mkdir -p shots
adb shell wm size 1080x2340; adb shell wm density 450
if [ "$V" = arm ]; then adb install -g --abi arm64-v8a app.apk; else adb install -g app.apk; fi
adb logcat -c
timeout 1100 python3 -u tools/$V.py 2>&1 | tee shots/out-$V.txt
timeout 60 adb logcat -d > logcat.txt
grep -E "nawodzie|AndroidRuntime|FATAL|Notes|Parakeet|sherpa|libc  |DEBUG" logcat.txt | tail -500 > shots/lc-$V.txt
exit 0
