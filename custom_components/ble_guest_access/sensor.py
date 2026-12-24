"""Sensors that show the status, expiry and last use of each client."""

from __future__ import annotations

from datetime import timedelta

from homeassistant.components.sensor import RestoreSensor, SensorDeviceClass
from homeassistant.core import HomeAssistant, callback
from homeassistant.helpers.device_registry import DeviceEntryType, DeviceInfo
from homeassistant.helpers.entity_platform import AddConfigEntryEntitiesCallback

from . import GuestAccessConfigEntry, access
from .const import DOMAIN, SUBENTRY_CLIENT

# The status changes by itself when access expires.
SCAN_INTERVAL = timedelta(seconds=30)
PARALLEL_UPDATES = 0


async def async_setup_entry(
    hass: HomeAssistant,
    entry: GuestAccessConfigEntry,
    async_add_entities: AddConfigEntryEntitiesCallback,
) -> None:
    """Add sensors for all clients, including those invited later."""
    known: set[str] = set()

    @callback
    def add_new_clients() -> None:
        for client in entry.get_subentries_of_type(SUBENTRY_CLIENT):
            if client.subentry_id in known:
                continue
            known.add(client.subentry_id)
            async_add_entities(
                [
                    StatusSensor(entry, client.subentry_id),
                    ExpirySensor(entry, client.subentry_id),
                    LastUsedSensor(entry, client.subentry_id),
                ],
                config_subentry_id=client.subentry_id,
            )

    add_new_clients()
    entry.async_on_unload(entry.runtime_data.add_listener(add_new_clients))


class ClientSensor(RestoreSensor):
    """Base class of the sensors of a client."""

    _attr_has_entity_name = True

    def __init__(self, entry: GuestAccessConfigEntry, client_id: str) -> None:
        """Initialize the sensor."""
        self._entry = entry
        self._client_id = client_id
        self._attr_unique_id = f"{client_id}_{self._attr_translation_key}"
        self._attr_device_info = DeviceInfo(
            identifiers={(DOMAIN, client_id)},
            name=entry.subentries[client_id].title,
            entry_type=DeviceEntryType.SERVICE,
        )

    async def async_added_to_hass(self) -> None:
        """Follow changes of the client."""
        self._refresh()
        self.async_on_remove(self._entry.runtime_data.add_listener(self._changed))

    @callback
    def _changed(self) -> None:
        # The client is already gone while its sensors are being removed.
        if self._client_id in self._entry.subentries:
            self._refresh()
            self.async_write_ha_state()

    async def async_update(self) -> None:
        """Update the value."""
        if self._client_id in self._entry.subentries:
            self._refresh()

    def _refresh(self) -> None:
        raise NotImplementedError


class StatusSensor(ClientSensor):
    """Whether the client has access, and why not."""

    _attr_translation_key = "status"
    _attr_device_class = SensorDeviceClass.ENUM
    _attr_options = access.STATUSES

    def _refresh(self) -> None:
        if self._entry.runtime_data.restore_check.blocked:
            self._attr_native_value = access.STATUS_UNCONFIRMED
            return
        self._attr_native_value = access.status(
            self._entry.subentries[self._client_id]
        )


class ExpirySensor(ClientSensor):
    """When access ends; unknown if never or not enrolled yet."""

    _attr_translation_key = "expires"
    _attr_device_class = SensorDeviceClass.TIMESTAMP

    def _refresh(self) -> None:
        self._attr_native_value = access.expires_at(
            self._entry.subentries[self._client_id]
        )


class LastUsedSensor(ClientSensor):
    """When the client last sent a command."""

    _attr_translation_key = "last_used"
    _attr_device_class = SensorDeviceClass.TIMESTAMP

    async def async_added_to_hass(self) -> None:
        """Restore the value from before the restart."""
        if last := await self.async_get_last_sensor_data():
            self._attr_native_value = last.native_value
        await super().async_added_to_hass()

    def _refresh(self) -> None:
        if last_used := self._entry.runtime_data.last_used.get(self._client_id):
            self._attr_native_value = last_used
