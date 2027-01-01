# BLE Guest Access for Home Assistant

Guests control the Home Assistant functions you choose from their iPhone, iPad, Android phone or Fire tablet over Bluetooth. They need no Wi-Fi, no Home Assistant account and no internet connection.

> [!WARNING]
> This is a beta, and nobody has audited its security. Read the [known limits](#known-limits) before you share a lock, door or gate.

## How it works

The guest's phone acts as a Bluetooth peripheral. Home Assistant finds it through an ESPHome Bluetooth proxy, connects, and both sides prove their identity with an encrypted handshake (Noise XK). The app only receives the functions that the guest may use, and Home Assistant checks every command again.

- **Shared functions** are available to every client.
- **Profiles** add functions for a group, such as guests or kids.
- **Clients** are single phones. Each one has its own QR code and expiry, and can be paused or revoked at any time.

## Requirements

- Home Assistant 2026.9 or later
- At least one [ESPHome Bluetooth proxy](https://esphome.io/components/bluetooth_proxy.html) with active connections, within reach of the guests. Shelly devices do not work, because they cannot make active connections.
- ESPHome 2026.12 or later, if you use the package for the proxies (see below)
- One of these devices for each guest. The app for iPhone and iPad is in the App Store, the Android app is not in a store yet (see [Install the app](#install-the-app)).
  - An iPhone or iPad with iOS 17 or later
  - A phone or tablet with Android 8 or later, including Fire tablets with Fire OS 7 or later. The Android app is new and has not been tested over real Bluetooth yet. Its Bluetooth must be able to advertise, which some cheap devices cannot; the app then says so.

## Install the integration

With [HACS](https://hacs.xyz):

1. In HACS, open the menu with the three dots and choose **Custom repositories**.
2. Add `https://github.com/hendrikmh/ha-ble-guest-access` with the type **Integration**.
3. Open **BLE Guest Access** in HACS, download it and restart Home Assistant.

Without HACS, copy `custom_components/ble_guest_access` to `/config/custom_components/` and restart Home Assistant.

## Set up the Bluetooth proxies

An [ESPHome Bluetooth proxy](https://esphome.io/components/bluetooth_proxy/) that you already have works as it is. To make a new one from an ESP32 with Bluetooth, or to add [live states](#live-states-without-a-connection-experimental) to an existing one, add these lines to its ESPHome configuration and install it:

```yaml
packages:
  guest_access: github://hendrikmh/ha-ble-guest-access/esphome/guest-access.yaml
```

If the configuration already has `packages:`, add only the second line there. There is nothing else to configure: the package brings the Bluetooth proxy and the `guest_status` component, and your own settings win over its defaults.

A proxy with this package cannot also use `esp32_ble_server`, `esp32_improv` or `esp32_ble_beacon`.

## Install the app

### iPhone and iPad

Install [BLE Guest Access](https://apps.apple.com/app/id6852211346) from the App Store. It is free.

To build the app yourself:

1. Open `ios/GuestAccess/GuestAccess.xcodeproj` in Xcode.
2. Under **Signing & Capabilities**, choose your team and, if Xcode asks for it, another bundle identifier.
3. Run the app on the phone. With a free Apple account it works for 7 days, then you have to install it again.

### Android and Fire tablets

If a [release](https://github.com/hendrikmh/ha-ble-guest-access/releases) has an APK attached, you can download it on the device and open it. Android asks you to allow installing unknown apps. It is a test build: before you change to an app that you built yourself, uninstall it, because the signing keys differ.

To build the app yourself:

1. Open the folder `android` in Android Studio.
2. Connect the device with USB debugging turned on, and run the app.

Or build it on the command line with `./gradlew assembleDebug` in that folder, and install `app/build/outputs/apk/debug/app-debug.apk`.

Up to Android 11 (and on Fire OS 7 and 8), Android asks for the location permission before an app may receive the [live states](#live-states-without-a-connection-experimental). The app works without it, but then only shows current states during a connection.

## Set up

1. Under **Settings > Devices & services**, add **BLE Guest Access**.
2. Open its settings (gear) and choose the shared functions.
3. Add a profile, then add a client. A QR code appears.
4. Open the app near a proxy and scan the code while it is on the screen. The code works once.

To revoke a client, delete it on the integration page. To pause it, change its expiry or show a new QR code, edit it. **Activity** shows every command.

Home Assistant therefore logs who used which function and when. If you have paying guests, tell them about this log: it can be personal data under privacy laws such as the GDPR.

## Live states without a connection (experimental)

The app disconnects after 30 seconds without a command. With this option, a proxy then broadcasts the states of the functions that the guest may see, so that the list stays up to date for up to 30 minutes. Commands still need a connection. The option is off by default and has only had short tests with a single phone.

1. Add the [package](#set-up-the-bluetooth-proxies) to one or more proxies.
2. Open the integration's settings (gear) and turn on **Send states without a connection**.

The states are encrypted, with a new key for every connection. But anyone nearby can notice that the house uses guest access, when something changes in it, and that a guest device was used in the last 30 minutes.

Not all states fit: 7 bytes hold 28 switches, or fewer lights and thermostats. Sensors are only included if they measure a temperature or a percentage. Locks, alarm panels, doors, gates, windows and warnings such as smoke are never included, so that nobody can make the app hide an open door or an alarm. This depends on the device class that they have in Home Assistant. The app shows all states that are not included dimmed.

## After restoring a backup

A backup may contain clients that you have revoked since. So all clients are blocked after a restore, and Home Assistant shows the repair **Guest access is blocked after a restore**. Check the list, delete the clients that should not have access, and then submit it.

The integration notices this because it keeps a digest of the access settings in `/config/ble_guest_access_restore_check.log`, which Home Assistant leaves out of its backups. If you delete that file, everyone is blocked too until you confirm.

It cannot notice an old copy of the whole system, such as a snapshot of a virtual machine, or a backup that was made with a version without this check. In those cases, check the list of clients yourself.

## Known limits

- **A profile can be deleted while clients still use it.** These clients keep the shared functions only.
- **Bluetooth can be relayed from outside the house.** Think twice before you share a lock or gate. A scene or script can also open a door; the settings do not check what it does.
- At most two phones are connected at the same time. A phone disconnects after 30 seconds without a command and connects again at the next touch.
- A connection stays on the proxy it started with until it ends.

## Development

- `custom_components/ble_guest_access/`: the integration
- `tests/`: its tests, against a simulated phone
- `ios/GuestAccess/`: the app for iPhone and iPad
- `android/`: the app for Android and Fire OS
- `esphome/`: the package and the component for the proxies
- `protocol/`: the [over-the-air protocol](protocol/PROTOCOL.md) and test vectors, for other apps

To run the tests with Python 3.14:

```sh
pip install pytest-homeassistant-custom-component noiseprotocol
python tests/requirements.py > /tmp/bluetooth.txt
pip install -r /tmp/bluetooth.txt
pytest
```

The iPhone app's checks are described in the first lines of `ios/GuestAccess/Checks/main.swift`. The Android app's tests run with `./gradlew testDebugUnitTest` in `android/`.

## Licence

[GPL-3.0](LICENSE). For the iPhone app in `ios/`, an [additional permission](ios/LICENSE-APP-STORE-EXCEPTION.md) allows distribution through app stores.

This project is not affiliated with or endorsed by Home Assistant, ESPHome, Apple, Google or Amazon.
