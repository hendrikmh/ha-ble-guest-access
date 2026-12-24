"""Constants for the BLE Guest Access integration."""

DOMAIN = "ble_guest_access"
EVENT_COMMAND = "ble_guest_access_command"

# Must match BLEProtocol.swift in the iOS app.
SERVICE_UUID = "7d3a1001-5b1e-4c7a-9f2d-3e8c61b0a4d1"
TO_HOUSE_UUID = "7d3a1002-5b1e-4c7a-9f2d-3e8c61b0a4d1"  # notify, phone -> HA
TO_PHONE_UUID = "7d3a1003-5b1e-4c7a-9f2d-3e8c61b0a4d1"  # write, HA -> phone

CONF_PRIVATE_KEY = "private_key"
CONF_FUNCTIONS = "functions"
CONF_BROADCAST = "broadcast"
CONF_RESTORE_CHECK = "restore_check"

SUBENTRY_PROFILE = "profile"
SUBENTRY_CLIENT = "client"
