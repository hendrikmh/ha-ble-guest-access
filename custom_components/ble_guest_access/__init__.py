"""BLE Guest Access: let guests control chosen functions over Bluetooth."""

from __future__ import annotations

from homeassistant.config_entries import ConfigEntry
from homeassistant.const import Platform
from homeassistant.core import HomeAssistant
from homeassistant.helpers import issue_registry as ir

from .const import DOMAIN
from .restore_check import ISSUE_RESTORED
from .server import GuestServer

type GuestAccessConfigEntry = ConfigEntry[GuestServer]

PLATFORMS = [Platform.SENSOR]


async def async_setup_entry(hass: HomeAssistant, entry: GuestAccessConfigEntry) -> bool:
    """Set up the server and the sensors of its clients."""
    server = entry.runtime_data = GuestServer(hass, entry)
    await server.restore_check.async_check()
    await hass.config_entries.async_forward_entry_setups(entry, PLATFORMS)
    entry.async_on_unload(entry.add_update_listener(_async_updated))
    server.start()
    return True


async def async_unload_entry(
    hass: HomeAssistant, entry: GuestAccessConfigEntry
) -> bool:
    """Unload the sensors; Home Assistant cancels the sessions."""
    ir.async_delete_issue(hass, DOMAIN, ISSUE_RESTORED)
    await entry.runtime_data.broadcaster.async_shutdown()
    return await hass.config_entries.async_unload_platforms(entry, PLATFORMS)


async def _async_updated(hass: HomeAssistant, entry: GuestAccessConfigEntry) -> None:
    """Apply new settings without reloading, so that sessions stay connected."""
    entry.runtime_data.access_changed()
    await entry.runtime_data.restore_check.async_save()
