#!/usr/bin/env bash
set -euo pipefail

adb install -r app/build/outputs/apk/debug/*.apk
adb install -r app/build/outputs/apk/androidTest/debug/*.apk
adb shell pm grant app.clearsms android.permission.READ_SMS
adb shell pm grant app.clearsms android.permission.RECEIVE_SMS
adb shell pm grant app.clearsms android.permission.SEND_SMS
adb shell cmd role set-bypassing-role-qualification true || true

assigned=0
for attempt in 1 2 3 4 5 6; do
  if adb shell cmd role add-role-holder --user 0 android.app.role.SMS app.clearsms; then
    assigned=1
    break
  fi
  echo "RoleManager not ready yet (attempt $attempt), retrying..."
  sleep 5
done

if [ "$assigned" != "1" ]; then
  adb logcat -d > "$RUNNER_TEMP/sms-restore-logcat.txt" || true
  exit 1
fi

adb shell cmd role get-role-holders --user 0 android.app.role.SMS
adb logcat -c
adb shell am instrument -w -r \
  -e class app.clearsms.data.backup.SmsRestoreProviderInstrumentedTest,app.clearsms.ui.settings.DriveBackupProgressInstrumentedTest \
  app.clearsms.test/androidx.test.runner.AndroidJUnitRunner | tee "$RUNNER_TEMP/instrument-output.txt"
adb logcat -d -s SmsRestoreProviderTest:V TestRunner:V AndroidRuntime:E > "$RUNNER_TEMP/sms-restore-logcat.txt"
grep -q "OK (" "$RUNNER_TEMP/instrument-output.txt"
