# Security Policy

## Supported versions

Security fixes are made for the latest published Android APK release and the current browser userscript on the `main` branch. Update the Android app from GitHub Releases and the userscript from the official raw download link documented in `USERSCRIPT_EN.md`.

## Reporting a vulnerability

Please do not publish suspected security vulnerabilities in a public issue.

Use GitHub's **Report a vulnerability** feature to send a private report:
https://github.com/HAKOL-MILEMALA/TPLink-Battery-Alert/security/advisories/new

Include the affected app version, the Android version/device where relevant, the impact, and clear reproduction steps. Do not include router administrator passwords, Wi-Fi passwords, personal information, or other secrets. Please allow maintainers a reasonable opportunity to investigate and prepare a fix before publicly disclosing the issue.

There is no guaranteed response or remediation timeline.

## Security design notes

- The router administrator password is stored encrypted using Android Keystore-backed encryption.
- The app reads battery information from the router's local management interface. It does not upload the password or battery readings to the project maintainers.
- The router's local management interface may use HTTP, depending on the router firmware. Use the app only while connected to a trusted router network.
- Update checks retrieve public release metadata from GitHub over HTTPS. APK updates are downloaded by the app only from the project's official GitHub Releases assets.
- Downloaded APKs are verified against the SHA-256 digest published by GitHub before the system installer is opened. The user always confirms the installation in Android; the app cannot install silently.


## Browser userscript security notes

- The userscript stores the router administrator password in Tampermonkey's userscript storage. The script does **not** encrypt the saved password itself. Anyone with access to the browser profile or userscript-manager storage may be able to retrieve it; protect the device and browser profile accordingly.
- The script sends management requests to the locally configured router origin. The userscript code does not upload the password or battery readings to the project maintainers and does not include analytics or telemetry.
- The router management interface may use plain HTTP on the local network. Use the script only while connected to a trusted router network; do not expose the router's management interface to the public Internet.
- Do not include router administrator passwords, Wi-Fi passwords, or other secrets in public Issues. Report suspected vulnerabilities privately using GitHub's **Report a vulnerability** feature.
