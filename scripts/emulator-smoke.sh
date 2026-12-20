#!/usr/bin/env bash
set -euo pipefail
apk="$1"
# A release build is not debuggable; seed synthetic data in the signed debug build first.
seed_apk="${2:-$apk}"
adb shell cmd uimode night yes
adb logcat -c
adb install -r "$seed_apk"
# A private, synthetic safety copy for UI testing on this disposable emulator.
python3 - <<'ARCHIVE'
import hashlib, json, os, zipfile
messages = json.dumps({'formatVersion': 1, 'createdAt': 1700000000000, 'messages': [{'id': 1, 'threadId': 1, 'sender': 'TEST', 'normalizedSender': 'TEST', 'body': 'Synthetic UI test message', 'timestamp': 1700000000000, 'isRead': False, 'isArchived': False, 'category': 'PERSONAL'}]}).encode()
settings = json.dumps({'type': 'clearsms-settings', 'settings': {'theme': 'DARK'}}).encode()
manifest = ('ClearSMS-Drive-Backup-v1\n' + hashlib.sha256(messages).hexdigest() + '  messages.json\n' + hashlib.sha256(settings).hexdigest() + '  settings.json\n').encode()
with zipfile.ZipFile(os.environ['RUNNER_TEMP'] + '/synthetic-recovery.zip', 'w', zipfile.ZIP_DEFLATED) as z:
    z.writestr('messages.json', messages); z.writestr('settings.json', settings); z.writestr('checksums.txt', manifest)
ARCHIVE
adb push "$RUNNER_TEMP/synthetic-recovery.zip" /data/local/tmp/clearsms-test-recovery.zip >/dev/null
adb shell "run-as app.clearsms sh -c 'mkdir -p files && cat /data/local/tmp/clearsms-test-recovery.zip > files/pre-drive-restore.zip'"
adb shell rm /data/local/tmp/clearsms-test-recovery.zip
if [ "$seed_apk" != "$apk" ]; then
    # Verify that the release can update the existing signed debug install in place.
    adb install -r "$apk"
fi
adb shell monkey -p app.clearsms -c android.intent.category.LAUNCHER 1
sleep 15
adb shell pidof app.clearsms >/dev/null
adb shell screencap -p /sdcard/clearsms-launch.png
adb pull /sdcard/clearsms-launch.png "$RUNNER_TEMP/clearsms-launch.png" >/dev/null
# Navigate through the app as a user; the Drive activity is private.
python3 scripts/emulator-navigation.py
adb shell pidof app.clearsms >/dev/null
adb shell dumpsys activity activities > "$RUNNER_TEMP/activities.txt"
grep -q 'app.clearsms/.ui.settings.DriveBackupActivity' "$RUNNER_TEMP/activities.txt"
adb shell screencap -p /sdcard/clearsms-drive.png
adb pull /sdcard/clearsms-drive.png "$RUNNER_TEMP/clearsms-drive.png" >/dev/null
adb shell cmd uimode night no
sleep 5
adb shell screencap -p /sdcard/clearsms-drive-light.png
adb pull /sdcard/clearsms-drive-light.png "$RUNNER_TEMP/clearsms-drive-light.png" >/dev/null
adb logcat -d -t 10000 > "$RUNNER_TEMP/clearsms-logcat.txt"

