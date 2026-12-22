# PostBox public build

PostBox is based on Clear SMS. See LICENSE and NOTICE for attribution and licenses.

The manually triggered public GitHub Actions workflow runs selected tests and builds an unsigned release APK. An unsigned APK cannot be installed directly. Release signing uses a private key kept outside this repository. A build signed with a different key cannot update an installed APK signed by another key.

Google Drive backup is optional and requires an Android OAuth client configured for the app's package name and signing certificate. Drive authorization and access to existing backups must be verified for each signed build. Google account access depends on the Google Cloud project's OAuth configuration.

Back up important data and validate restoration before removing an installed app. Drive backup and restore are under development and have not been validated for production use.
