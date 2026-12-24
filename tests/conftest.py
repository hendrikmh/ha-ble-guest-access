"""Fixtures: a house with one entry, and a simulated phone."""

import asyncio
import base64
import json
from types import MappingProxyType

from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey
import pytest
from pytest_homeassistant_custom_component.common import MockConfigEntry

from custom_components.ble_guest_access import access
from custom_components.ble_guest_access.const import DOMAIN
from custom_components.ble_guest_access.framing import Reassembler, split
from custom_components.ble_guest_access.noise import Handshake
from custom_components.ble_guest_access.session import Session
from homeassistant.config_entries import ConfigEntryState, ConfigSubentry
from homeassistant.setup import async_setup_component

PACKET_SIZE = 50


@pytest.fixture(autouse=True)
def _enable(enable_custom_integrations):
    """Load the integration from this folder."""


@pytest.fixture(autouse=True)
def _no_bluetooth(hass, monkeypatch):
    """Do not set up real adapters and find no phones by polling."""
    hass.config.components |= {"bluetooth", "bluetooth_adapters"}
    monkeypatch.setattr(
        "homeassistant.components.bluetooth.async_discovered_service_info",
        lambda *_args, **_kwargs: [],
    )


@pytest.fixture
async def house(hass):
    """Two switches and a light, and the integration without any access."""
    for name in ("stairs", "guest", "kid"):
        assert await async_setup_component(
            hass,
            "input_boolean",
            {"input_boolean": {n: {"name": n} for n in ("stairs", "guest", "kid")}},
        )
        hass.states.async_set(f"input_boolean.{name}", "off")
    entry = MockConfigEntry(
        domain=DOMAIN,
        title="Access",
        data={"private_key": X25519PrivateKey.generate().private_bytes_raw().hex()},
        options={"functions": []},
    )
    entry.add_to_hass(hass)
    assert await hass.config_entries.async_setup(entry.entry_id)
    await hass.async_block_till_done()
    yield entry
    if entry.state is not ConfigEntryState.LOADED:
        return
    for session in list(entry.runtime_data._sessions.values()):
        session.close()
    await asyncio.sleep(0)
    assert await hass.config_entries.async_unload(entry.entry_id)
    await hass.async_block_till_done()


def function(entity_id, *actions, **limits):
    """Return a stored function."""
    return {"entity_id": entity_id, "actions": list(actions), **limits}


def add_profile(hass, entry, name, *functions):
    """Add a profile and return its ID."""
    profile = ConfigSubentry(
        data=MappingProxyType({"functions": list(functions)}),
        subentry_type="profile",
        title=name,
        unique_id=None,
    )
    hass.config_entries.async_add_subentry(entry, profile)
    return profile.subentry_id


def add_client(hass, entry, name, profile=None, mode="never", amount=None, until=None):
    """Invite a client and return it with its QR code."""
    code, invitation = access.create_invitation(entry)
    client = ConfigSubentry(
        data=MappingProxyType(
            {
                "profile": profile,
                "expiry_mode": mode,
                "expiry_amount": amount,
                "expiry_until": until,
                "paused": False,
                "device": "",
            }
            | invitation
        ),
        subentry_type="client",
        title=name,
        unique_id=None,
    )
    hass.config_entries.async_add_subentry(entry, client)
    return client, code


class Phone:
    """What the app does, without Bluetooth."""

    def __init__(self, hass, entry, code):
        """Scan a QR code."""
        raw = base64.urlsafe_b64decode(code.removeprefix("BLEGUEST1:"))
        self.house, self.secret = raw[:32], raw[32:]
        self.hass, self.entry = hass, entry
        self.key = X25519PrivateKey.generate()
        self.sent, self.functions, self.command_id = [], {}, 0

    async def connect(self, invitation=True):
        """Connect and return the first message from the house."""
        self.incoming = asyncio.Queue()
        self.reassembler = Reassembler()

        async def deliver(packet):
            assert len(packet) <= PACKET_SIZE
            if message := self.reassembler.feed(packet):
                self.incoming.put_nowait(message)

        self.session = Session(self.entry.runtime_data, deliver, PACKET_SIZE)
        self.task = asyncio.create_task(self.session.run())
        noise = Handshake(self.key, remote_static=self.house)
        self.send_raw(noise.write_message())
        noise.read_message(await self.raw())
        hello = {"v": 1, "device": "Test phone"}
        if invitation:
            hello["invitation"] = base64.b64encode(self.secret).decode()
        self.send_raw(noise.write_message(json.dumps(hello).encode()))
        self.sending, self.receiving = noise.split()
        return await self.receive()

    def send_raw(self, message):
        """Send a message as packets."""
        for packet in split(message, PACKET_SIZE):
            self.sent.append(packet)
            self.session.receive(packet)

    async def raw(self):
        """Return the next message as sent."""
        async with asyncio.timeout(2):
            return await self.incoming.get()

    async def receive(self):
        """Return the next message, remembering the functions."""
        message = json.loads(self.receiving.decrypt(await self.raw()))
        if message["t"] == "functions":
            self.functions = {f["name"]: f for f in message["functions"]}
        return message

    async def until(self, kind):
        """Return the next message of a kind."""
        while (message := await self.receive())["t"] != kind:
            pass
        return message

    async def command(self, name, action, value=None, identifier=None):
        """Send a command and return its error."""
        self.command_id += 1
        self.send_raw(
            self.sending.encrypt(
                json.dumps(
                    {
                        "t": "command",
                        "id": self.command_id,
                        "function": identifier or self.functions[name]["id"],
                        "action": action,
                        "value": value,
                    }
                ).encode()
            )
        )
        result = await self.until("result")
        assert result["id"] == self.command_id
        return result["error"]
