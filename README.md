# Pixel Hotspot Manager (PHM)

See who is connected to this phone's hotspot right now, with names, IP addresses,
vendors, join and leave history, alerts, and a block button that works without
changing the hotspot password.

## What it does

PHM lists the devices connected to your phone's Wi-Fi hotspot. Each device shows its
IP address, vendor (from its MAC address) and hostname when it offers one. You can
rename devices, see when they joined and left, get an alert when a new device joins,
and block a device so it is dropped and cannot rejoin until you unblock it. Everything
runs on the phone. There is no server, no account and no analytics.

## Requirements

- An Android phone with its own hotspot. Android 8.0 or newer to install (minimum SDK 26).
  Hotspot client listing and blocking need Android 11 or newer (the SoftAP callback API
  level) and degrade honestly below that. The app was developed and tested on a Pixel 10 XL
  running Android 17.
- The Shizuku app, running, with a one-time permission grant to PHM. Shizuku lets the
  app's small service read hotspot client lists at shell level, which normal apps
  cannot do on modern Android.
- The PHM APK, side-loaded (see Install).

Without Shizuku, or without the grant, the app still opens. It shows a degraded state
that names what is missing instead of a device list.

## Install

1. Download `app-release.apk` from the GitHub Releases page of this repository.
2. Install it on the phone (you may need to allow installs from the browser or file
   manager you downloaded it with).
3. Open Shizuku, make sure its service is running, then open PHM and follow the
   onboarding steps. Grant PHM permission when Shizuku asks.
4. Turn on the hotspot, join a second device, and watch it appear in the list.

Notifications are optional. You can allow them later in Settings.

## Features

- Live device list for the hotspot: IP address, vendor, hostname, first and last seen.
- Rename devices. Names survive restarts and carry across visits.
- History: every join and leave, with durations. Filter by device.
- Alerts: a notification when a device joins, and a separate one for unknown devices.
  With the background watch on, alerts also fire while the app is closed.
- Block and unblock a device from its detail screen. Blocking drops the device and
  bars its MAC address from rejoining until you unblock it. It does not change the
  hotspot password, and other devices are unaffected.
- Doctor screen: Shizuku status, full capabilities, re-probe, copyable diagnostics
  report, theme and polling settings, and clear-history.

## Permissions

From `aapt2 dump permissions` on the built APK:

| Permission | Why PHM asks for it |
| --- | --- |
| `INTERNET` | Declared in the manifest, but product code makes no network calls of its own. The only network-adjacent work is system reverse DNS for hostnames, done inside the Shizuku service. |
| `ACCESS_WIFI_STATE` | Reading hotspot state and client information. |
| `ACCESS_NETWORK_STATE` | Finding the hotspot network and its subnet. |
| `FOREGROUND_SERVICE` | Running the background watch service while the app is closed. |
| `FOREGROUND_SERVICE_SPECIAL_USE` | The watch service type declaration Android requires for this use. |
| `POST_NOTIFICATIONS` | Posting join and unknown-device alerts. Requested at runtime from Settings. |

Two library declarations also appear in the merged manifest (an app-internal
AndroidX permission and Shizuku's API permission). They are not user-facing grants.
Other permissions some libraries merge in by default (exact alarms, wake lock, boot
completed) are explicitly stripped in this app's manifest, so they are absent.

## Privacy

All data stays on the phone. Device names, history and settings live in the app's
local IndexedDB database. The plugin also keeps a small presence journal file
(`phm-journal.json`) in the app's private storage, used to reconcile sessions after
background periods. Android backup is disabled for this app (`allowBackup="false"`,
with matching data-extraction rules), so none of this backs up off the device. The
hotspot password is never requested, shown, stored or logged. The app has no network
client, no accounts and no analytics.

## Known limitations

- **No per-device disconnect exists in Android.** There is no system API to kick one
  client off a phone hotspot. PHM blocks instead: it edits the hotspot blocked-client
  list, which drops the device and bars its MAC address from rejoining.
- **Blocking is by MAC address.** A client that rotates its MAC address (randomised
  hardware address, common on phones) can evade a block by rejoining with a fresh MAC.
- **Shizuku is required for visibility.** Without it, no client list can be read.
- **Battery optimisation can kill the background watch.** Android may stop the watch
  service to save battery. The Doctor screen shows the measured state.
- **Hotspot-off detection** depends on the system reporting the access point stopped.
  It can read as "unknown" instead of "off" on some builds.

## Build from source

Requirements: Bun, a JDK, and the Android SDK.

```sh
bun install
bun run build
bunx cap sync
cd android && ./gradlew :app:assembleDebug
```

For a release build, replace the last step with `./gradlew :app:assembleRelease`.
The APK lands in `android/app/build/outputs/apk/release/app-release.apk`.

The app version has one source of truth: the `version` field in `package.json`.
The Gradle build derives the version name and code from it. Bump that one field
to cut a new version.

## Signed releases

Release builds can be signed with a real upload key through environment variables.
Local builds without them fall back to the debug key. The full owner checklist
(key generation, GitHub secrets, cutting a release) is in
[docs/release-signing.md](docs/release-signing.md).

## Licence

There is no licence file in this repository yet. All rights are reserved by the
author until a licence is added. Third-party data note: the MAC vendor table is
generated from the IEEE Registration Authority OUI list; see
`third_party/IEEE-OUI-LICENSE.txt`.
