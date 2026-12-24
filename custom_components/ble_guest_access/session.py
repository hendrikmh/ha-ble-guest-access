"""The encrypted conversation with one phone, independent of Bluetooth.

Messages are JSON objects. The phone starts the Noise handshake and sends its
hello, including the invitation secret when it enrolls, with the last handshake
message. Commands are only accepted afterwards.

Phone -> HA:  hello  {"v": 1, "invitation": base64, "device": str}
              command {"t": "command", "id": int, "function": str,
                       "action": str, "value": any}
              {"t": "bye"} when the app closes
HA -> phone:  {"t": "welcome", "client": str, "expires": ISO time or null}
              {"t": "functions", "functions": [...]}
              {"t": "result", "id": int, "error": str or null}
              {"t": "signal", "rssi": int or null}
              {"t": "broadcast", "key": base64, "fields": [...]}
              {"t": "bye", "reason": str}, followed by a disconnect
"""

from __future__ import annotations

import asyncio
import base64
import binascii
from collections.abc import Awaitable, Callable
import json
import logging
import time
from typing import TYPE_CHECKING, Any

from homeassistant.components import persistent_notification
from homeassistant.config_entries import ConfigSubentry
from homeassistant.core import Context, Event, HomeAssistant, callback
from homeassistant.helpers.event import async_track_state_change_event
from homeassistant.util import dt as dt_util

from . import access
from .const import CONF_PRIVATE_KEY, DOMAIN, EVENT_COMMAND
from .framing import FramingError, Reassembler, split
from .functions import CommandError, Function, async_execute, describe, function_id
from .noise import CipherState, Handshake, NoiseError

if TYPE_CHECKING:
    from .server import GuestServer

_LOGGER = logging.getLogger(__name__)

HANDSHAKE_TIMEOUT = 5.0
# Short, because the app connects again at the next touch.
IDLE_TIMEOUT = 30.0
MAX_QUEUED_PACKETS = 256
# Smaller changes in dB are noise and not worth a message.
SIGNAL_STEP = 4

_CLOSED = object()
_REFRESH = object()
_SIGNAL = object()


class SessionError(Exception):
    """The phone broke the protocol."""


class _Goodbye(Exception):
    """End the session and tell the phone why."""

    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = reason


class Session:
    """Serve one phone from the handshake until it disconnects."""

    def __init__(
        self,
        server: GuestServer,
        send_packet: Callable[[bytes], Awaitable[None]],
        packet_size: int,
    ) -> None:
        """Initialize; feed incoming packets with receive()."""
        self._server = server
        self._hass: HomeAssistant = server.hass
        self._entry = server.entry
        self._send_packet = send_packet
        self._packet_size = packet_size
        self._queue: asyncio.Queue[Any] = asyncio.Queue()
        self._reassembler = Reassembler()
        self._sending: CipherState | None = None
        self._receiving: CipherState | None = None
        self._public_key = b""
        self._client_id: str | None = None
        self._functions: dict[str, Function] = {}
        self._sent: list[dict[str, Any]] | None = None
        self._untrack: Callable[[], None] | None = None
        self._refresh_queued = False
        self._signal: int | None = None
        # The app stays open without a connection, as far as we know.
        self._resting = False

    @callback
    def receive(self, packet: bytes) -> None:
        """Handle a packet from the phone."""
        if self._queue.qsize() >= MAX_QUEUED_PACKETS:
            self.close()
            return
        self._queue.put_nowait(packet)

    @callback
    def close(self) -> None:
        """End the session, for example because the connection is gone."""
        self._resting = True
        self._queue.put_nowait(_CLOSED)

    @callback
    def refresh(self) -> None:
        """Check access again and send changes to the phone."""
        if not self._refresh_queued:
            self._refresh_queued = True
            self._queue.put_nowait(_REFRESH)

    @callback
    def set_signal(self, rssi: int | None) -> None:
        """Tell the phone how well the house hears it, None if unknown."""
        if rssi == self._signal or (
            rssi is not None
            and self._signal is not None
            and abs(rssi - self._signal) < SIGNAL_STEP
        ):
            return
        self._signal = rssi
        self._queue.put_nowait(_SIGNAL)

    async def run(self) -> None:
        """Run until the phone leaves or loses access.

        Raises SessionError, NoiseError or FramingError if the phone misbehaves.
        """
        try:
            async with asyncio.timeout(HANDSHAKE_TIMEOUT):
                hello = await self._handshake()
            if hello is None:
                return
            try:
                client = self._identify(hello)
                self._client_id = client.subentry_id
                self._server.session_started(self._client_id, self)
                await self._welcome(client)
                await self._serve()
            except _Goodbye as goodbye:
                self._resting = goodbye.reason == "idle"
                await self._send({"t": "bye", "reason": goodbye.reason})
        finally:
            if self._untrack:
                self._untrack()
            if self._client_id:
                self._server.session_ended(self._client_id, self, self._resting)

    async def _next_message(self) -> bytes | None:
        """Return the next message during the handshake, None when closed."""
        while (item := await self._queue.get()) is not _CLOSED:
            if isinstance(item, bytes) and (message := self._reassembler.feed(item)):
                return message
        return None

    async def _handshake(self) -> dict[str, Any] | None:
        noise = Handshake(access.house_key(self._entry))
        if (message := await self._next_message()) is None:
            return None
        noise.read_message(message)
        await self._send_message(noise.write_message())
        if (message := await self._next_message()) is None:
            return None
        hello = _parse(noise.read_message(message))
        assert noise.remote_static is not None
        self._public_key = noise.remote_static
        self._sending, self._receiving = noise.split()
        if hello.get("v") != 1:
            raise SessionError("unsupported version")
        return hello

    def _identify(self, hello: dict[str, Any]) -> ConfigSubentry:
        """Return the client with this key, enrolling it if it was invited."""
        if self._server.restore_check.blocked:
            # Without details, because the phone may be a revoked one.
            raise _Goodbye(access.STATUS_PAUSED)
        if client := access.find_by_key(self._entry, self._public_key):
            return client
        invitation = hello.get("invitation")
        if not isinstance(invitation, str):
            raise _Goodbye("unknown")
        try:
            secret = base64.b64decode(invitation, validate=True)
        except binascii.Error as err:
            raise SessionError("malformed invitation") from err
        if (client := access.find_by_invitation(self._entry, secret)) is None:
            raise _Goodbye("invitation_invalid")

        device = "".join(c for c in str(hello.get("device", "")) if c.isprintable())
        self._hass.config_entries.async_update_subentry(
            self._entry,
            client,
            data=access.enrolled_data(client, self._public_key, device[:40]),
        )
        persistent_notification.async_create(
            self._hass,
            f"{client.title} now has access. Delete the client in the BLE Guest "
            "Access integration if you do not recognise it.",
            title="Guest device enrolled",
            notification_id=f"{DOMAIN}_{client.subentry_id}",
        )
        return client

    def _authorize(self) -> ConfigSubentry:
        """Return the client if it has access right now and load its functions."""
        client = self._entry.subentries.get(self._client_id or "")
        # A new invitation for the same client replaces the key.
        if client is None or client.data["public_key"] != self._public_key.hex():
            raise _Goodbye("revoked")
        if (status := access.status(client)) != access.STATUS_ACTIVE:
            raise _Goodbye(status)
        secret = bytes.fromhex(self._entry.data[CONF_PRIVATE_KEY])
        self._functions = {
            function_id(secret, entity_id): function
            for entity_id, function in access.allowed_functions(
                self._entry, client
            ).items()
        }
        return client

    async def _welcome(self, client: ConfigSubentry) -> None:
        self._authorize()
        end = access.expires_at(client)
        await self._send(
            {
                "t": "welcome",
                "client": client.title,
                "expires": end.isoformat() if end else None,
            }
        )
        await self._send_functions()
        # Measured during the handshake, when nothing could be sent yet.
        if self._signal is not None:
            await self._send_signal()

    async def _send_signal(self) -> None:
        await self._send({"t": "signal", "rssi": self._signal})

    async def _serve(self) -> None:
        idle_since = time.monotonic()
        while True:
            client = self._authorize()
            timeout = idle_since + IDLE_TIMEOUT - time.monotonic()
            if (end := access.expires_at(client)) is not None:
                timeout = min(timeout, (end - dt_util.utcnow()).total_seconds())
            try:
                async with asyncio.timeout(max(0, timeout)):
                    item = await self._queue.get()
            except TimeoutError:
                self._authorize()
                if time.monotonic() >= idle_since + IDLE_TIMEOUT:
                    raise _Goodbye("idle") from None
                continue
            if item is _CLOSED:
                return
            if item is _REFRESH:
                self._refresh_queued = False
                client = self._authorize()
                await self._send_functions()
                continue
            if item is _SIGNAL:
                await self._send_signal()
                continue
            if message := self._reassembler.feed(item):
                assert self._receiving is not None
                command = _parse(self._receiving.decrypt(message))
                if command.get("t") == "bye":
                    self._resting = False
                    return
                idle_since = time.monotonic()
                await self._handle_command(command)

    async def _handle_command(self, command: dict[str, Any]) -> None:
        if command.get("t") != "command" or not isinstance(command.get("id"), int):
            raise SessionError("unexpected message")
        # Access may have changed since the command was queued.
        client = self._authorize()
        action = command.get("action")
        function = self._functions.get(str(command.get("function")))
        error: str | None = None
        context = Context()
        try:
            if function is None:
                raise CommandError("not_allowed")
            await async_execute(
                self._hass, function, action, command.get("value"), context
            )
        except CommandError as err:
            error = str(err)
        self._server.command_handled(client.subentry_id)
        self._hass.bus.async_fire(
            EVENT_COMMAND,
            {
                "client": client.title,
                "entity_id": function["entity_id"] if function else None,
                "action": str(action)[:40],
                "error": error,
            },
            context=context,
        )
        await self._send({"t": "result", "id": command["id"], "error": error})

    async def _send_functions(self) -> None:
        """Send all functions with their states, if anything changed."""
        if self._untrack:
            self._untrack()
        self._untrack = async_track_state_change_event(
            self._hass,
            [function["entity_id"] for function in self._functions.values()],
            self._state_changed,
        )
        described = [
            description
            for identifier, function in self._functions.items()
            if (description := describe(self._hass, identifier, function))
        ]
        if described != self._sent:
            self._sent = described
            await self._send({"t": "functions", "functions": described})
        assert self._client_id is not None
        if message := self._server.prepare_broadcast(
            self._client_id, self, self._public_key.hex(), self._functions
        ):
            await self._send(message)

    @callback
    def _state_changed(self, _event: Event[Any]) -> None:
        self.refresh()

    async def _send(self, message: dict[str, Any]) -> None:
        assert self._sending is not None
        data = json.dumps(message, ensure_ascii=False, separators=(",", ":"))
        await self._send_message(self._sending.encrypt(data.encode()))

    async def _send_message(self, message: bytes) -> None:
        for packet in split(message, self._packet_size):
            await self._send_packet(packet)


def _parse(data: bytes) -> dict[str, Any]:
    try:
        message = json.loads(data)
    except ValueError as err:
        raise SessionError("invalid JSON") from err
    if not isinstance(message, dict):
        raise SessionError("invalid message")
    return message


SESSION_ERRORS = (SessionError, NoiseError, FramingError, TimeoutError)
