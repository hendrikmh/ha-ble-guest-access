# BLE Guest Access: over-the-air protocol, version 1

This is what an app must implement to talk to the Home Assistant integration `ble_guest_access`. The reference is the integration in `custom_components/ble_guest_access`. Status: works over the air with an iPhone; the Android app has only been tested against a simulated house. The `signal` message works too. Reconnecting works too, but has only been tried briefly over the air.

## Roles

The phone or tablet is the Bluetooth **peripheral** (GATT server). Home Assistant is the central and connects through an ESPHome proxy. The app never connects by itself. It may listen for status broadcasts, see below. There is no Bluetooth pairing.

## GATT service

| What | UUID | Properties |
| --- | --- | --- |
| Service | `7d3a1001-5b1e-4c7a-9f2d-3e8c61b0a4d1` | advertised, primary |
| To house | `7d3a1002-5b1e-4c7a-9f2d-3e8c61b0a4d1` | notify (Android: add the CCCD `2902`, writable) |
| To phone | `7d3a1003-5b1e-4c7a-9f2d-3e8c61b0a4d1` | write with response |

The feasibility test app uses different UUIDs (`7d3a0001…`), so both can be installed.

1. Advertise the service UUID, connectable, while the app is in the foreground.
2. Home Assistant connects and subscribes to **To house**. That subscription is the start signal.
3. Send handshake message 1. Keep advertising during the connection if the platform allows it: proxies can only measure the signal strength of advertisements. If another central subscribes after the house has proved its identity, ignore it: send nothing to it and keep the current session. The Android app also stops advertising until the next connection, because the other central may be the house itself after Android has changed its Bluetooth address.
4. When the central unsubscribes or disconnects, drop all session state. Then see "Reconnecting".

Home Assistant waits 1 second before reconnecting to the same address, 2 seconds after a handshake that timed out, or 30 seconds after a protocol error, and then for a new advertisement.

## Reconnecting

There is one connection per device. Home Assistant chooses the proxy when a connection starts, and the connection stays on that proxy until it ends. The signal strength is only for display; neither side ends a connection because of it.

After `bye` with the reason `idle`, or when the connection is lost:

1. Stop advertising. Keep showing the last list, clearly marked as not live.
2. When the user touches a control or a Reconnect button, advertise again.
3. Send the touched command after `welcome`, once. If no house connects within 15 seconds, drop it and tell the user. Never repeat a command that was already sent before a loss, because the house may have carried it out.

The Reconnect button also works during a connection: send `bye`, end the session and advertise again.

Do not check access or expiry in the app, not even for the old list. The house checks every connection and every command. When the app opens, it connects without a touch.

## Packets

A message is split into packets no larger than the link allows (ATT MTU minus 3). Each packet is one byte followed by at least one byte of data:

- `0x01`: more packets of this message follow
- `0x00`: last packet of this message

Packets of different messages are never mixed. The longest message is 32768 bytes. Wait for the system's "ready to send" callback between notifications. Expect writes from the house to be up to MTU minus 3 bytes. Never assume that one packet is one message.

## Handshake

`Noise_XK_25519_ChaChaPoly_SHA256` as in the [Noise specification](https://noiseprotocol.org/noise.html), with the prologue `ble-guest-access/1` (ASCII). The phone is the initiator and knows the house's static public key from the QR code. Each handshake message is one message in the sense above.

| Message | Direction | Tokens | Payload |
| --- | --- | --- | --- |
| 1 | phone to house | `e, es` | empty |
| 2 | house to phone | `e, ee` | empty |
| 3 | phone to house | `s, se` | hello, JSON |

If message 2 does not authenticate, the other side is not the house: disconnect. The whole handshake must finish within 5 seconds.

The hello is `{"v": 1, "device": "iPhone", "invitation": "<base64>"}`. `device` is a model name of at most 40 characters. `invitation` is the 16-byte secret from the QR code in standard base64 with padding. Send it until the first `welcome`, then never again.

Afterwards every message is one Noise transport message: ChaCha20-Poly1305, empty associated data, nonce = 4 zero bytes plus a 64-bit little-endian counter that starts at 0 for each direction. Any decryption failure ends the session.

`vectors.json` holds a complete exchange with fixed keys. An implementation must reproduce it byte for byte.

## QR code

`BLEGUEST1:` followed by URL-safe base64 (with padding) of 48 bytes: the house's static public key (32) and the invitation secret (16). The code works once, within 24 hours.

Create a **new** static key pair for every scanned code. Store the private key, the house key and, until the first `welcome`, the secret in the platform's secure storage, excluded from backups and sync.

## Messages after the handshake

UTF-8 JSON objects with the type in `t`. Ignore unknown types and unknown fields.

### House to phone

- `{"t":"welcome","client":"Anna's iPhone","expires":"2027-01-02T11:00:00+00:00"}`: access granted; `expires` is an ISO 8601 time or `null` for never. May contain fractions of a second.
- `{"t":"functions","functions":[…]}`: the full list with current states. It is sent after `welcome` and again whenever something changes. Replace the old list.
- `{"t":"result","id":1,"error":null}`: the answer to a command. `error` is `null` or one of `not_allowed`, `invalid_value`, `unavailable`, `failed`.
- `{"t":"signal","rssi":-67}`: how well the connected proxy hears the phone, in dBm, or `null` if unknown. It is sent when the value changes by at least 4 dB, at most once per second. The iPhone app shows -70 and better as good, -82 and better as fair, and the rest as weak; these limits are estimates.
- `{"t":"broadcast","key":"<base64>","fields":[…]}`: how to read the status broadcasts after this connection. Sent after `functions`, and again if something in it changes; the last one counts. It does not come if the owner has not set this up. See "Status broadcasts".
- `{"t":"bye","reason":"…"}`: the house disconnects next.

| `bye` reason | What the app does |
| --- | --- |
| `idle` | No command for 30 seconds. See "Reconnecting". |
| `paused`, `expired` | Keep the key, tell the user, let them retry by hand. |
| `unknown`, `revoked`, `invitation_invalid` | Access is gone. Tell the user and offer to scan a new code. |

Treat unknown reasons like `paused`.

### Phone to house

`{"t":"command","id":1,"function":"3f9c…","action":"on","value":null}`

`{"t":"bye"}`: the app is closing. Send it when the app goes to the background or the user removes access, because a peripheral may be unable to disconnect by itself (iOS). Without it, the house keeps the connection until the idle limit and does not reconnect to the same address before that.

`id` is an integer chosen by the app. Commands are handled in order. Allow 12 seconds for a result, because a device may take 10.

### Functions

| Field | Meaning |
| --- | --- |
| `id` | Opaque and stable; use it in commands |
| `name`, `area` | Labels; `area` may be missing |
| `kind` | `light`, `switch`, `input_boolean`, `fan`, `cover`, `climate`, `scene`, `script`, `select`, `input_select`, `lock`, `sensor`, `binary_sensor`, `alarm_control_panel` |
| `actions` | Allowed actions; empty means show the state only |
| `state`, `available` | Raw state such as `on`, `open`, `21.5`; disable controls if not available |
| `value` | Light: brightness 1 to 100. Climate: target temperature |
| `current`, `min`, `max`, `step` | Climate only |
| `unit` | Unit of the state or temperature |
| `options` | Choices for `select` |

| Action | `value` |
| --- | --- |
| `on`, `off`, `open`, `close`, `stop`, `activate`, `run`, `lock`, `unlock` | not used |
| `brightness` | 1 to 100 |
| `temperature` | `min` to `max` |
| `select` | one of `options` |

Show only what `actions` allows. The house checks every command anyway.

## Status broadcasts

Optional for the app and off by default in Home Assistant. When a connection ends with the reason `idle`, or is lost, the house broadcasts the states to this device for up to 30 minutes. It stops when the device connects again, when its access or its functions change, and when more than four devices are waiting for broadcasts (the oldest one loses its place). After a `bye` from the phone there are no broadcasts.

Broadcasts only carry states. Commands always need a connection, and a broadcast must not start one or change what the app advertises. Do not choose or rate a proxy by its broadcasts. All proxies send the same packets.

Every packet is sent as a non-connectable advertisement with nothing but service data (AD type `0x21`) for the UUID `7d3a1004-5b1e-4c7a-9f2d-3e8c61b0a4d1`. The phone never advertises this UUID. A different packet format would get a new UUID. After the UUID come 13 bytes:

| Bytes | Content |
| --- | --- |
| 2 | Counter, big-endian |
| 7 | States, encrypted |
| 4 | Tag |

`key` has 32 random bytes. The house creates it for one connection, never stores it and never uses it again.

- `HMAC(k, d)` is HMAC-SHA256.
- The states are encrypted with AES-256 in counter mode (CTR). The AES key is `HMAC(key, "encryption")`. The initial counter block is the counter, followed by 14 zero bytes.
- Tag: the first 4 bytes of `HMAC(HMAC(key, "authentication"), the first 9 bytes of the packet)`.

Ignore a packet if the tag is wrong, because it is for another device, or if its counter is not higher than that of the last accepted packet. Accept a packet, and remember its counter, only after its states could be read. The house sends a new counter after every change and at least every 20 seconds. If none has been accepted for 45 seconds, show the states as not live.

What this does not protect against:

- Everybody in range can see that a proxy broadcasts, for how many devices, and when a packet changes, though not what it says.
- Someone nearby who records packets and blocks them for the device can deliver them later. The app then shows a delayed state without noticing. Commands are not affected.
- The tag is short. Someone who sends 1,000 forged packets per second for 30 minutes has a chance of about 1 in 2,400 that the app accepts one and shows wrong states. That is why the house never broadcasts the states of locks, alarm panels, doors, gates, windows and warnings such as smoke.

### States

The 7 bytes are one big-endian number. Every field is a digit of it, and each has its own base: the number of its possible values plus one. The last field is the lowest digit. So read the fields from last to first: the digit is the remainder of the division by the base, and the quotient goes on to the next field. At the end, 0 must be left.

| In the field | Meaning |
| --- | --- |
| `id` | Function |
| `key` | `state`, `value` or `current`, as in "Functions" |
| `values` | The possible texts; digit 1 is the first one. `unavailable` means that the function is not available |
| `min`, `step`, `count` | Instead of `values`: digit 1 is `min`, digit 2 is `min` + `step`, and so on up to `count` |

Digit 0 means that the house cannot express the value. For `state`, show the function as not live. For the others, treat the value as missing. Functions without a field did not fit or cannot be packed; show them as not live too, except scenes and scripts, which have no state.

`vectors.json` holds an example under `broadcast`.
