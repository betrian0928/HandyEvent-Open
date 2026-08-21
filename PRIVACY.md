# HandyEvent Privacy Notice

Status: pre-release policy for the planned `v0.1.0-alpha`.

HandyEvent is designed to operate locally. The current source does not include user accounts,
advertising, analytics, crash-reporting SDKs, or an application-operated cloud service.

## Data created by the app

Depending on the features used, HandyEvent may create:

- event-camera RAW recordings and session metadata;
- optional RGB video and IMU samples;
- calibration images, parameters, and quality measurements;
- local application settings and device compatibility diagnostics.

These files are stored in application-private storage unless the user explicitly exports or shares
them. Uninstalling the app normally removes application-private data.

## Network behavior

The app requests Internet/network permissions for its optional local WiFi file server. The server:

- starts only after the user enables it;
- listens on the local network on port 8080;
- places all routes behind a random per-session URL token;
- invalidates the token when the server stops;
- uses unencrypted HTTP, not HTTPS.

Anyone who obtains the active URL and can reach the phone may download exposed sessions. Do not
enable WiFi transfer on an untrusted or public network. HandyEvent does not upload these files to a
project-operated server.

## Permissions

| Permission/capability | Purpose |
|---|---|
| USB host | Connect to a supported event camera |
| Camera | Optional phone RGB capture and calibration |
| High-rate sensors | Optional IMU capture |
| Internet/network/WiFi state | User-started local file transfer |

## Android system backup

The pre-release manifest currently permits Android system backup. Depending on the Android version,
device vendor, and user settings, the operating system may back up eligible application-private data
to the user's configured backup provider. Before the first public APK, release configuration will
explicitly define whether recordings, calibration data, and settings are eligible for system backup.

## Reports and issues

Before attaching logs, screenshots, recordings, or compatibility reports to a public GitHub issue,
review them for sensitive scene content, paths, network addresses, and device identifiers. The built-in
compatibility report intentionally omits USB serial numbers.
