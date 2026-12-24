"""Broadcast the packets that Home Assistant makes for guest devices."""

import esphome.codegen as cg
from esphome.components import esp32_ble
from esphome.components.esp32_ble import CONF_BLE_ID
import esphome.config_validation as cv
from esphome.const import CONF_ID

DEPENDENCIES = ["esp32"]
AUTO_LOAD = ["esp32_ble"]
# The ESP32 has a single legacy advertiser, and it must stay non-connectable.
CONFLICTS_WITH = ["esp32_ble_beacon", "esp32_ble_server", "esp32_improv"]

guest_status_ns = cg.esphome_ns.namespace("guest_status")
GuestStatus = guest_status_ns.class_("GuestStatus", cg.Component)

CONFIG_SCHEMA = cv.Schema(
    {
        cv.GenerateID(): cv.declare_id(GuestStatus),
        cv.GenerateID(CONF_BLE_ID): cv.use_id(esp32_ble.ESP32BLE),
    }
).extend(cv.COMPONENT_SCHEMA)


async def to_code(config):
    """Generate the component and hook it up to the Bluetooth events."""
    var = cg.new_Pvariable(config[CONF_ID])
    await cg.register_component(var, config)
    parent = await cg.get_variable(config[CONF_BLE_ID])
    cg.add(var.set_ble(parent))
    esp32_ble.register_gap_event_handler(parent, var)
