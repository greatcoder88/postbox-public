# PostBox public source snapshot

This repository contains a public source snapshot of the PostBox personal build,
derived from Clear SMS. See LICENSE and NOTICE for attribution and licenses.
Google Drive backup is optional and requires a Google Cloud project and an
Android OAuth client configured for the app's package and signing certificate.

The manually triggered GitHub Actions workflow runs tests and creates an
**unsigned** release APK. It does not have a signing key or upload credentials.
An unsigned APK cannot be installed directly. Sign releases in a separate,
trusted environment, using a key you control. A build signed with a different
key cannot update an installed APK signed by another key. Drive authorization
and access to an existing backup must be verified for the signed build.

The default branch is an earlier snapshot and does not include the newer Drive
restore work on `codex/sms-restore-fixes`. Do not assume it matches the latest
signed personal release. Back up important data and
validate restoration before removing an installed app.
