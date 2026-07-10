# FitQuestBridge

Helper Android app that watches a directory on your phone for new `.fit`
files (the FIT workout format exported by Garmin / Fitbit / Gadgetbridge)
and uploads them to your self-hosted FitQuest API's `/import/batch`
endpoint.

## Why a separate APK?

The FitQuest app is a Capacitor wrapper around the web app. It does not
have background file-watching or SAF-granted directory access, so it
can't poll Gadgetbridge's export folder in the background. FitQuestBridge
is a small standalone Android service that:

1. Watches a directory you grant via SAF (Storage Access Framework)
2. Uploads new `.fit` files to `POST /import/batch`
3. Sleeps between polls (15-min default) to save battery
4. Persists state so reboots don't re-upload historical files

## Setup

1. Install the APK from the [Releases](../../releases) page
2. Open the app, enter your FitQuest API URL + credentials (+ TOTP code
   if 2FA is on)
3. Grant SAF access to the directory Gadgetbridge's AutoExport writes to
4. Tap Start

## Companion apps

- [FitQuest](https://github.com/joshbowyer/fitquest) — the main app

## Auth

Uses the `DEVICE` session kind — login issues a 1-year bearer token
(via `POST /auth/device-login`) that the bridge stores in
`SharedPreferences`. Revoke from FitQuest → Settings → Active Devices.

## License

GPL-3.0-or-later. See [LICENSE](./LICENSE).