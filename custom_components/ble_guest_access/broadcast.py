"""Broadcast the states to phones whose connection has ended.

The packets are made and encrypted here; the proxies only repeat them. Every
client has its own packet, with a random key that it gets during a connection.
The keys are never stored. So a key and a counter cannot be used again after a
restart or a restored backup: the phone just connects once more.
"""

from __future__ import annotations

import asyncio
import base64
from collections.abc import Callable, Mapping
from dataclasses import dataclass, field as dataclass_field
import hashlib
import hmac
import logging
import secrets
import time
from typing import Any

from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

from homeassistant.config_entries import ConfigEntry
from homeassistant.core import Event, HomeAssistant, callback
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers.event import async_track_state_change_event

from . import access, status_layout
from .const import CONF_BROADCAST
from .functions import Function

_LOGGER = logging.getLogger(__name__)

PROXY_DOMAIN = "esphome"
# The end of the name of the action that esphome/guest-access.yaml adds.
PROXY_ACTION = "_guest_status"
PROXY_TIMEOUT = 5.0

# Enough for MAX_DURATION: COLLECT_TIME allows at most 18000 packets in it.
COUNTER_BYTES = 2
# Short, but a forged packet can only change what the phone shows.
TAG_BYTES = 4

# More clients would wait too long for their turn on air.
MAX_CLIENTS = 4
# The phone cannot tell when its app is closed without a connection.
MAX_DURATION = 30 * 60.0
# A new packet, even without a change, shows the phone that this is not a replay.
REFRESH_INTERVAL = 20.0
# Changes often come in groups.
COLLECT_TIME = 0.1


def encrypt(key: bytes, counter: int, states: bytes) -> bytes:
    """Return a packet. A counter must never be used twice with the same key."""
    clear = counter.to_bytes(COUNTER_BYTES)
    # The counter makes the first block unique, and the states fit into one block.
    aes = Cipher(
        algorithms.AES(_hmac(key, b"encryption")), modes.CTR(clear.ljust(16, b"\0"))
    ).encryptor()
    packet = clear + aes.update(states) + aes.finalize()
    return packet + _hmac(_hmac(key, b"authentication"), packet)[:TAG_BYTES]


def _hmac(key: bytes, data: bytes) -> bytes:
    return hmac.digest(key, data, hashlib.sha256)


@dataclass(slots=True)
class _Channel:
    """What one phone needs to read its packets."""

    functions: dict[str, Function]
    layout: list[status_layout.Field]
    public_key: str
    key: bytes = dataclass_field(default_factory=lambda: secrets.token_bytes(32))
    counter: int = 0
    ends_at: float = 0


class StatusBroadcaster:
    """Keep the packets of all resting clients on air."""

    def __init__(
        self, hass: HomeAssistant, entry: ConfigEntry, is_blocked: Callable[[], bool]
    ) -> None:
        """Initialize the broadcaster."""
        self._hass = hass
        self._entry = entry
        self._is_blocked = is_blocked
        # Clients that are connected and know their key.
        self._prepared: dict[str, _Channel] = {}
        self._on_air: dict[str, _Channel] = {}
        self._changed = asyncio.Event()
        self._is_sending = False
        self._untrack: Callable[[], None] | None = None

    @callback
    def prepare(
        self, client_id: str, public_key: str, functions: Mapping[str, Function]
    ) -> dict[str, Any] | None:
        """Return the message that lets a connected phone read its packets.

        Return None if the phone has it already, or if no proxy can broadcast.
        """
        if not self._is_enabled() or not self._proxies():
            self._prepared.pop(client_id, None)
            return None
        layout = status_layout.create(self._hass, functions)
        known = self._prepared.get(client_id)
        if known and known.layout == layout and known.functions == functions:
            return None
        channel = _Channel(dict(functions), layout, public_key)
        self._prepared[client_id] = channel
        return {
            "t": "broadcast",
            "key": base64.b64encode(channel.key).decode(),
            "fields": [field.as_dict() for field in layout],
        }

    @callback
    def start(self, client_id: str) -> None:
        """Broadcast to a phone whose connection has ended."""
        if (channel := self._prepared.pop(client_id, None)) is None:
            return
        channel.ends_at = time.monotonic() + MAX_DURATION
        self._on_air[client_id] = channel
        while len(self._on_air) > MAX_CLIENTS:
            del self._on_air[next(iter(self._on_air))]
        self._clients_changed()

    @callback
    def stop(self, client_id: str) -> None:
        """Forget the key of a phone that connects, leaves or loses access."""
        self._prepared.pop(client_id, None)
        if self._on_air.pop(client_id, None):
            self._clients_changed()

    @callback
    def refresh(self) -> None:
        """Check soon who has access, and send the current states."""
        self._changed.set()

    async def run(self) -> None:
        """Send the packets to the proxies until cancelled."""
        while True:
            try:
                async with asyncio.timeout(REFRESH_INTERVAL if self._on_air else None):
                    await self._changed.wait()
            except TimeoutError:
                pass
            else:
                await asyncio.sleep(COLLECT_TIME)
            self._changed.clear()
            try:
                await self._send(self._packets())
            except Exception:
                # One bad state must not end the broadcasts for everyone.
                _LOGGER.exception("Could not broadcast the states")

    async def async_shutdown(self) -> None:
        """End all broadcasts."""
        self._prepared.clear()
        self._on_air.clear()
        self._clients_changed()
        await self._send([])

    def _packets(self) -> list[str]:
        for client_id, channel in list(self._on_air.items()):
            if not self._may_receive(client_id, channel):
                self.stop(client_id)
        packets = []
        for channel in self._on_air.values():
            states = status_layout.pack(self._hass, channel.functions, channel.layout)
            channel.counter += 1
            packets.append(encrypt(channel.key, channel.counter, states).hex())
        return packets

    def _may_receive(self, client_id: str, channel: _Channel) -> bool:
        """Return if the client still has access to the same functions."""
        client = self._entry.subentries.get(client_id)
        return (
            client is not None
            and self._is_enabled()
            and not self._is_blocked()
            and client.data["public_key"] == channel.public_key
            and access.status(client) == access.STATUS_ACTIVE
            and list(access.allowed_functions(self._entry, client).values())
            == list(channel.functions.values())
            and time.monotonic() < channel.ends_at
            and channel.counter < 256**COUNTER_BYTES - 1
        )

    @callback
    def _clients_changed(self) -> None:
        if self._untrack:
            self._untrack()
            self._untrack = None
        if entity_ids := {
            function["entity_id"]
            for channel in self._on_air.values()
            for function in channel.functions.values()
        }:
            self._untrack = async_track_state_change_event(
                self._hass, entity_ids, self._state_changed
            )
        self._changed.set()

    @callback
    def _state_changed(self, _event: Event[Any]) -> None:
        self._changed.set()

    def _is_enabled(self) -> bool:
        return bool(self._entry.options.get(CONF_BROADCAST, False))

    def _proxies(self) -> list[str]:
        services = self._hass.services.async_services_for_domain(PROXY_DOMAIN)
        return [name for name in services if name.endswith(PROXY_ACTION)]

    async def _send(self, packets: list[str]) -> None:
        # An empty list ends the broadcast; it is enough to say so once.
        if not packets and not self._is_sending:
            return
        self._is_sending = bool(packets)
        await asyncio.gather(*(self._call(name, packets) for name in self._proxies()))

    async def _call(self, name: str, packets: list[str]) -> None:
        try:
            async with asyncio.timeout(PROXY_TIMEOUT):
                await self._hass.services.async_call(
                    PROXY_DOMAIN, name, {"packets": packets}, blocking=True
                )
        except (HomeAssistantError, TimeoutError) as err:
            # Out of reach for now; the next packets come soon.
            _LOGGER.debug("%s did not take the broadcast: %r", name, err)
