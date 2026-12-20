# Postbox

Postbox is a personal Android SMS organizer based on [Clear SMS](https://github.com/itsluminous/ClearSMS). It includes optional Google Drive backup and restore. The Drive feature is under development and is not validated for production use.

This repository contains a source snapshot of the personal Postbox build. It does not contain the private signing key or Google account credentials. Google Drive integration requires a Google Cloud project and an Android OAuth client configured for the package name and signing certificate.

The manually triggered public workflow runs tests and produces an **unsigned** release APK. It cannot be installed until signed. See [PUBLIC_BUILD.md](PUBLIC_BUILD.md) for setup, signing, and backup notes.

The upstream project and bundled artwork are credited in [NOTICE](NOTICE). The source is licensed under the [Apache License 2.0](LICENSE).
