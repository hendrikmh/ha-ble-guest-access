# Privacy policy: BLE Guest Access for iPhone and iPad

Last changed: 28 December 2026

The app itself sends no data to its developer. It has no account, no ads, no tracking and no server. It talks only to the house that invited you, over Bluetooth. If you use a test version from TestFlight, Apple shares some data with the developer; see [Test versions](#test-versions-from-testflight).

## Who is responsible

- **The app:** the developer, [hendrikmh on GitHub](https://github.com/hendrikmh). For questions, [open an issue](https://github.com/hendrikmh/ha-ble-guest-access/issues). Issues are public, so please don't include personal data.
- **The house:** your host, who runs the Home Assistant system that the app connects to. Your host decides what is stored there and for how long.

## What the app sends to the house

| Data | Why |
| --- | --- |
| Type of device, such as "iPhone" | So that your host can recognise your device |
| A public key made for this house | To prove that your device was invited |
| The one-time secret from the QR code | To accept the invitation; sent only until the house has accepted it |
| Your commands, such as "light on" | To carry them out |

The house also measures the strength of the Bluetooth signal, to choose the best connection and show it in the app. This data is encrypted between your device and the house.

While the app is open and trying to connect, it also sends a Bluetooth signal that nearby devices can receive. That signal contains no name and no key.

## What the app receives

While it is connected, the app receives the names and states of the devices that your host has shared with you.

If your host has turned this on, the house also sends their states between connections as encrypted Bluetooth broadcasts. The states of locks, alarm systems, doors, gates and windows and warnings such as smoke are never broadcast. The app listens for the broadcasts only while it is open. It looks at the Bluetooth signals of other devices nearby only to find those of the house, and neither stores nor forwards them.

Others nearby can see that the house sends such broadcasts, and may be able to tell from their timing that something has changed, but not what.

## What the house stores

The host's Home Assistant system stores the name your host gave you, your type of device, your public key and when your access ends. It records your commands with the time. Ask your host to see, correct or delete this data.

## What stays on your device

- **Key:** the private key and the key of the house are stored in the iOS Keychain. They are not included in iCloud or in backups that are restored to another device. "Remove access" in the app deletes them. Do this before you delete the app, because iOS can keep Keychain entries after an app is deleted.
- **Camera:** used only to read the QR code. The app stores and sends no pictures.
- **Demo:** runs only on your device and sends nothing.

## Test versions from TestFlight

TestFlight is Apple's service for test versions. Through it, the developer can see:

- your name and email address, if you were invited by email; if you joined through a public link, you are shown as anonymous
- your device model and an identifier for it, its iOS version and language, the version of the app, how often you used it and whether it crashed
- crash reports, and the feedback and screenshots that you send, with technical details such as the battery level and time zone

The developer uses this only to run the test and to fix errors. Apple explains its own part in [TestFlight & Privacy](https://www.apple.com/legal/privacy/data/en/test-flight/).

## Crash reports outside TestFlight

If you have allowed iOS to share analytics with app developers, Apple may send the developer crash reports. They do not say who you are. You can turn this off in Settings, under Privacy & Security > Analytics & Improvements.

## Your rights

You can stop the use of your data at any time: choose "Remove access" in the app, or turn off Bluetooth and camera access in Settings. To leave a test, choose "Stop Testing" in the TestFlight app.

Depending on where you live, you have rights to access, correct and delete your data and to complain to a data protection authority. For data in the house, contact your host. For questions about the app, use the contact above.

## Changes

If the app starts to handle data differently, this page will change before the new version is released. Earlier versions are in the [history of this file](https://github.com/hendrikmh/ha-ble-guest-access/commits/main/PRIVACY.md).
