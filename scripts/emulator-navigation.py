import os, re, subprocess, time, xml.etree.ElementTree as ET

def adb(*args):
    return subprocess.check_output(['adb', *args], text=True, stderr=subprocess.STDOUT)

def snapshot():
    adb('shell', 'uiautomator', 'dump', '/sdcard/window.xml')
    data = adb('shell', 'cat', '/sdcard/window.xml')
    open(os.environ['RUNNER_TEMP'] + '/clearsms-window.xml', 'w').write(data)
    root = ET.fromstring(data)
    print('Visible:', ' | '.join((n.get('text') or n.get('content-desc') or '') for n in root.iter() if n.get('text') or n.get('content-desc')), flush=True)
    return root

def tap_text(root, wanted, exact=False):
    for node in root.iter():
        if (wanted.lower() == (node.get('text') or node.get('content-desc') or '').strip().lower()) if exact else (wanted.lower() in ((node.get('text') or '') + ' ' + (node.get('content-desc') or '')).lower()):
            nums = list(map(int, re.findall(r'\d+', node.get('bounds', ''))))
            if len(nums) == 4:
                adb('shell', 'input', 'tap', str((nums[0]+nums[2])//2), str((nums[1]+nums[3])//2))
                time.sleep(2)
                return True
    return False

for _ in range(12):
    root = snapshot()
    if tap_text(root, 'Get started') or tap_text(root, 'Skip for now') or tap_text(root, 'Done'):
        continue
    if tap_text(root, 'Settings'):
        break
    time.sleep(2)
else:
    raise SystemExit('Could not reach settings')

for target in ('Backup & restore', 'Google Drive backup'):
    for _ in range(9):
        root = snapshot()
        if tap_text(root, target):
            break
        adb('shell', 'input', 'swipe', '150', '540', '150', '200', '400')
        time.sleep(1)
    else:
        raise SystemExit('Could not find ' + target)
root = snapshot()
if not any('Connect Google Drive' in (n.get('text') or '') for n in root.iter()):
    raise SystemExit('Drive screen did not appear')
adb('shell', 'screencap', '-p', '/sdcard/clearsms-backup-top.png')
adb('pull', '/sdcard/clearsms-backup-top.png', os.environ['RUNNER_TEMP'] + '/clearsms-backup-top.png')
for target in ('Schedule', 'Recovery copy on phone'):
    for _ in range(8):
        root = snapshot()
        if any(target.lower() in (n.get('text') or '').lower() for n in root.iter()):
            break
        adb('shell', 'input', 'swipe', '150', '540', '150', '200', '400')
        time.sleep(1)
    else:
        raise SystemExit('Could not find Drive section: ' + target)
# Entering Restore from Drive must show the finding screen without starting a search.
root = snapshot()
if not tap_text(root, 'Restore from Drive', exact=True):
    raise SystemExit('Could not open Restore from Drive')
root = snapshot()
if not any((n.get('text') or '') == 'Find Drive backup' for n in root.iter()):
    raise SystemExit('Finding screen was not shown before searching')
adb('shell', 'screencap', '-p', '/sdcard/clearsms-find-drive.png')
adb('pull', '/sdcard/clearsms-find-drive.png', os.environ['RUNNER_TEMP'] + '/clearsms-find-drive.png')
adb('shell', 'input', 'keyevent', 'KEYCODE_BACK')
time.sleep(2)
# Schedule selection is only a draft until saved.
adb('shell', 'input', 'swipe', '150', '200', '150', '650', '400')
root = snapshot()
if not tap_text(root, 'Schedule'):
    raise SystemExit('Could not open schedule')
root = snapshot()
for label in ('Off', 'Daily', 'Weekly', 'Save'):
    if not any(label.lower() in (n.get('text') or '').lower() for n in root.iter()):
        raise SystemExit('Schedule option missing: ' + label)
adb('shell', 'screencap', '-p', '/sdcard/clearsms-schedule.png')
adb('pull', '/sdcard/clearsms-schedule.png', os.environ['RUNNER_TEMP'] + '/clearsms-schedule.png')
tap_text(root, 'Daily')
root = snapshot()
if not tap_text(root, 'Cancel'):
    raise SystemExit('Schedule cancel missing')
for _ in range(8):
    root = snapshot()
    if tap_text(root, 'Recovery copy on phone'):
        break
    adb('shell', 'input', 'swipe', '150', '540', '150', '200', '400')
    time.sleep(1)
else:
    raise SystemExit('Safety copy review is missing')
root = snapshot()
if not any('Safety copy found' in (n.get('text') or '') for n in root.iter()):
    raise SystemExit('Recovery review did not appear')
adb('shell', 'screencap', '-p', '/sdcard/clearsms-restore-review.png')
adb('pull', '/sdcard/clearsms-restore-review.png', os.environ['RUNNER_TEMP'] + '/clearsms-restore-review.png')
if not tap_text(root, 'Restore safety copy'):
    raise SystemExit('Recovery restore action is missing')
for _ in range(45):
    time.sleep(2)
    root = snapshot()
    if any('Restore complete' in (n.get('text') or '') for n in root.iter()):
        break
else:
    raise SystemExit('Synthetic restore did not complete')
if not any('1 message restored' in (n.get('text') or '') for n in root.iter()):
    raise SystemExit('Synthetic restore result count is missing')
adb('shell', 'screencap', '-p', '/sdcard/clearsms-restore-result.png')
adb('pull', '/sdcard/clearsms-restore-result.png', os.environ['RUNNER_TEMP'] + '/clearsms-restore-result.png')
if not tap_text(root, 'Done'):
    raise SystemExit('Restore result Done button is missing')
root = snapshot()
if not tap_text(root, 'Restore from Drive', exact=True):
    raise SystemExit('Restore entry missing after restore')
root = snapshot()
if not any('Previous restore' in (n.get('text') or '') for n in root.iter()):
    raise SystemExit('Previous restore summary is missing')
if not any('1 message restored' in (n.get('text') or '') for n in root.iter()):
    raise SystemExit('Previous restore message count is missing')
adb('shell', 'screencap', '-p', '/sdcard/clearsms-restore-history.png')
adb('pull', '/sdcard/clearsms-restore-history.png', os.environ['RUNNER_TEMP'] + '/clearsms-restore-history.png')
adb('shell', 'input', 'keyevent', 'KEYCODE_BACK')
time.sleep(2)
for _ in range(8):
    root = snapshot()
    if tap_text(root, 'Google account', exact=True):
        break
    adb('shell', 'input', 'swipe', '150', '540', '150', '200', '400')
    time.sleep(1)
else:
    raise SystemExit('Could not open account page')
root = snapshot()
if not any('Google account and privacy' in (n.get('text') or '') for n in root.iter()):
    raise SystemExit('Account page did not appear')
adb('shell', 'screencap', '-p', '/sdcard/clearsms-account-page.png')
adb('pull', '/sdcard/clearsms-account-page.png', os.environ['RUNNER_TEMP'] + '/clearsms-account-page.png')


