"""Find phones that offer the service and hold a session with each of them."""

from __future__ import annotations

import asyncio
from collections import deque
from collections.abc import Callable
from datetime import datetime, timedelta
import logging
from statistics import median_low
import time
from typing import Any
from uuid import UUID

from bleak.backends.characteristic import BleakGATTCharacteristic
from bleak.exc import BleakError
from bleak_retry_connector import BleakClientWithServiceCache, establish_connection

from homeassistant.components import bluetooth
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant, callback
from homeassistant.helpers.event import async_track_time_interval
from homeassistant.util import dt as dt_util

from .broadcast import StatusBroadcaster
from .const import SERVICE_UUID, TO_HOUSE_UUID, TO_PHONE_UUID
from .functions import Function
from .restore_check import RestoreCheck
from .session import SESSION_ERRORS, Session

_LOGGER = logging.getLogger(__name__)

# The service UUID as it is transmitted.
SERVICE_UUID_BYTES = UUID(SERVICE_UUID).bytes[::-1]
POLL_INTERVAL = timedelta(seconds=0.5)
# Only connect to phones heard this recently; older entries have likely left.
MAX_ADVERTISEMENT_AGE = 5.0
# A proxy has few connection slots, so leave some for other devices.
MAX_CONNECTIONS = 2
RETRY_DELAY = 1.0
# The app may have been closed just after the connection was made.
TIMEOUT_DELAY = 2.0
# Keeps devices that fail the handshake from occupying a slot all the time.
MISBEHAVIOUR_DELAY = 30.0
ATT_HEADER_SIZE = 3
SIGNAL_INTERVAL = 1.0
# Without a newer advertisement the signal strength counts as unknown.
MAX_SIGNAL_AGE = 10.0


class GuestServer:
    """Keep track of connections and sessions."""

    def __init__(self, hass: HomeAssistant, entry: ConfigEntry) -> None:
        """Initialize the server."""
        self.hass = hass
        self.entry = entry
        self.restore_check = RestoreCheck(hass, entry)
        self.broadcaster = StatusBroadcaster(
            hass, entry, lambda: self.restore_check.blocked
        )
        self.last_used: dict[str, datetime] = {}
        self._connected: set[str] = set()
        self._blocked_until: dict[str, float] = {}
        self._sessions: dict[str, Session] = {}
        self._listeners: set[Callable[[], None]] = set()

    @callback
    def start(self) -> None:
        """Start looking for phones until the entry is unloaded."""
        # Polling instead of a Bluetooth callback: callbacks are skipped while
        # the advertisement stays the same, so a phone that reconnects would
        # be missed.
        self.entry.async_on_unload(
            async_track_time_interval(self.hass, self._poll, POLL_INTERVAL)
        )
        self.entry.async_create_background_task(
            self.hass, self.broadcaster.run(), "guest access broadcast"
        )

    @callback
    def add_listener(self, listener: Callable[[], None]) -> Callable[[], None]:
        """Call listener when clients change or are used."""
        self._listeners.add(listener)
        return lambda: self._listeners.discard(listener)

    @callback
    def access_changed(self) -> None:
        """Apply changed settings to everyone who is connected."""
        for session in self._sessions.values():
            session.refresh()
        self.broadcaster.refresh()
        self._notify()

    async def async_confirm_clients(self) -> None:
        """Give the clients of a restored backup access again."""
        await self.restore_check.async_confirm()
        self._notify()

    @callback
    def session_started(self, client_id: str, session: Session) -> None:
        """Register a session; a client can only have one."""
        if previous := self._sessions.get(client_id):
            previous.close()
        self._sessions[client_id] = session
        self.broadcaster.stop(client_id)

    @callback
    def session_ended(self, client_id: str, session: Session, resting: bool) -> None:
        """Forget a session; a resting app still shows the states."""
        if self._sessions.get(client_id) is session:
            del self._sessions[client_id]
            if resting:
                self.broadcaster.start(client_id)
            else:
                self.broadcaster.stop(client_id)

    @callback
    def prepare_broadcast(
        self,
        client_id: str,
        session: Session,
        public_key: str,
        functions: dict[str, Function],
    ) -> dict[str, Any] | None:
        """Return what the phone needs to read broadcasts, if that is new to it."""
        # A session that is just being replaced must not get the key, because the
        # new one would then go without.
        if self._sessions.get(client_id) is not session:
            return None
        return self.broadcaster.prepare(client_id, public_key, functions)

    @callback
    def command_handled(self, client_id: str) -> None:
        """Remember when a client was last used."""
        self.last_used[client_id] = dt_util.utcnow()
        self._notify()

    @callback
    def _notify(self) -> None:
        for listener in list(self._listeners):
            listener()

    @callback
    def _poll(self, _now: datetime) -> None:
        now = time.monotonic()
        self._blocked_until = {
            address: until
            for address, until in self._blocked_until.items()
            if until > now - MAX_ADVERTISEMENT_AGE
        }
        for info in bluetooth.async_discovered_service_info(
            self.hass, connectable=True
        ):
            if (
                not _offers_service(info)
                or info.address in self._connected
                or now - info.time > MAX_ADVERTISEMENT_AGE
                # Phones advertise during a connection. Only a newer
                # advertisement shows that the phone is still there.
                or info.time <= self._blocked_until.get(info.address, 0)
            ):
                continue
            if len(self._connected) >= MAX_CONNECTIONS:
                return
            self._connected.add(info.address)
            self.entry.async_create_background_task(
                self.hass, self._connect(info.address), f"guest access {info.address}"
            )

    async def _connect(self, address: str) -> None:
        delay = RETRY_DELAY
        try:
            await self._run_session(address)
        except SESSION_ERRORS as err:
            _LOGGER.info("Dropped %s: %r", address, err)
            timed_out = isinstance(err, TimeoutError)
            delay = TIMEOUT_DELAY if timed_out else MISBEHAVIOUR_DELAY
        except BleakError as err:
            _LOGGER.info("Connection to %s failed: %s", address, err)
        finally:
            self._connected.discard(address)
            self._blocked_until[address] = time.monotonic() + delay

    async def _run_session(self, address: str) -> None:
        device = bluetooth.async_ble_device_from_address(
            self.hass, address, connectable=True
        )
        if device is None:
            return
        session: Session | None = None
        disconnected = False

        @callback
        def on_disconnect(_client: BleakClientWithServiceCache) -> None:
            nonlocal disconnected
            disconnected = True
            _LOGGER.info("Disconnected from %s", address)
            if session:
                session.close()

        started = time.monotonic()
        # Phones change their address and services, so do not cache them.
        try:
            client = await establish_connection(
                BleakClientWithServiceCache,
                device,
                address,
                disconnected_callback=on_disconnect,
                max_attempts=2,
                use_services_cache=False,
            )
        except TimeoutError as err:
            # Out of range, which is not the phone's fault.
            raise BleakError("connecting timed out") from err

        async def send_packet(packet: bytes) -> None:
            await client.write_gatt_char(TO_PHONE_UUID, packet, response=True)

        session = Session(self, send_packet, client.mtu_size - ATT_HEADER_SIZE)

        @callback
        def on_packet(_char: BleakGATTCharacteristic, data: bytearray) -> None:
            session.receive(bytes(data))

        _LOGGER.info(
            "Connected to %s through %s after %.1f s",
            address,
            _proxy(client),
            time.monotonic() - started,
        )
        signal_task = asyncio.create_task(self._watch_signal(address, client, session))
        try:
            if disconnected:
                return
            await client.start_notify(TO_HOUSE_UUID, on_packet)
            await session.run()
        finally:
            signal_task.cancel()
            # Also when Home Assistant shuts down and cancels this task.
            await asyncio.shield(client.disconnect())

    async def _watch_signal(
        self, address: str, client: BleakClientWithServiceCache, session: Session
    ) -> None:
        """Report the signal strength, which the app only displays.

        Proxies do not report the strength of a connection, only that of
        advertisements, so the phone keeps advertising while it is connected.
        """
        recent: deque[int] = deque(maxlen=3)
        while True:
            if (rssi := self._signal(address, client)) is None:
                recent.clear()
            else:
                recent.append(rssi)
            session.set_signal(median_low(recent) if recent else None)
            await asyncio.sleep(SIGNAL_INTERVAL)

    @callback
    def _signal(self, address: str, client: BleakClientWithServiceCache) -> int | None:
        """Return how well the connected proxy hears the phone, in dBm."""
        proxy = _proxy(client)
        oldest = time.monotonic() - MAX_SIGNAL_AGE
        for device in bluetooth.async_scanner_devices_by_address(
            self.hass, address, connectable=True
        ):
            if device.scanner.source == proxy:
                heard = device.scanner.discovered_device_timestamps.get(address, 0)
                return device.advertisement.rssi if heard >= oldest else None
        return None


def _offers_service(info: bluetooth.BluetoothServiceInfoBleak) -> bool:
    """Return if the app is open on this phone.

    Home Assistant remembers service UUIDs that an address advertised before,
    and an iPhone keeps advertising for other purposes with the same address
    when the app is closed. So look at the last packet itself.
    """
    if SERVICE_UUID not in info.service_uuids:
        return False
    return info.raw is None or SERVICE_UUID_BYTES in info.raw


def _proxy(client: BleakClientWithServiceCache) -> str | None:
    """Return the source of the connected proxy; there is no public way."""
    return getattr(getattr(client, "_backend", None), "_source", None)
