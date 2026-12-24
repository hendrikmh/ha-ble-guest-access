"""Finding phones and connecting to them, with a simulated Bluetooth client."""

import asyncio
import time
from types import SimpleNamespace

from bleak.exc import BleakError
from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey
import pytest

from custom_components.ble_guest_access import server, session
from custom_components.ble_guest_access.const import (
    SERVICE_UUID,
    TO_HOUSE_UUID,
    TO_PHONE_UUID,
)
from custom_components.ble_guest_access.framing import Reassembler, split
from custom_components.ble_guest_access.noise import Handshake

from .conftest import add_client


class FakeClient:
    """A connected phone."""

    mtu_size = 53

    def __init__(self, on_disconnect, source):
        self.on_disconnect = on_disconnect
        self._backend = SimpleNamespace(_source=source)
        self.disconnected = False
        self.written = asyncio.Queue()
        self.reassembler = Reassembler()
        self.notify = None

    async def start_notify(self, uuid, handler):
        assert uuid == TO_HOUSE_UUID
        self.notify = handler

    async def write_gatt_char(self, uuid, data, response):
        assert uuid == TO_PHONE_UUID and response and len(data) <= 50
        if message := self.reassembler.feed(data):
            self.written.put_nowait(message)

    async def disconnect(self):
        self.disconnected = True
        self.on_disconnect(self)

    def send(self, message):
        for packet in split(message, 50):
            self.notify(None, bytearray(packet))


@pytest.fixture
def radio(monkeypatch):
    """Offer phones to the server and record connections."""
    phones, clients, signals = [], [], {}

    async def establish(_cls, _device, _name, disconnected_callback, **_kwargs):
        if phones[0].fails:
            raise BleakError("out of range")
        source = max(signals, key=lambda name: signals[name][0], default=None)
        clients.append(FakeClient(disconnected_callback, source))
        return clients[-1]

    monkeypatch.setattr(
        server.bluetooth, "async_discovered_service_info", lambda *a, **k: phones
    )
    monkeypatch.setattr(
        server.bluetooth, "async_ble_device_from_address", lambda *a, **k: object()
    )
    monkeypatch.setattr(server, "establish_connection", establish)
    monkeypatch.setattr(
        server.bluetooth,
        "async_scanner_devices_by_address",
        lambda _hass, address, connectable: [
            SimpleNamespace(
                scanner=SimpleNamespace(
                    source=source,
                    discovered_device_timestamps={address: time.monotonic() - age},
                ),
                advertisement=SimpleNamespace(rssi=rssi),
            )
            for source, (rssi, age) in signals.items()
        ],
    )
    return SimpleNamespace(phones=phones, clients=clients, signals=signals)


def phone(address, age=0.0, uuid=SERVICE_UUID, fails=False, raw=None):
    """Return an advertisement."""
    return SimpleNamespace(
        address=address,
        service_uuids=[uuid],
        time=time.monotonic() - age,
        fails=fails,
        raw=raw,
    )


async def test_connects_and_disconnects(hass, house, radio):
    """A phone gets through to its welcome; a disconnect frees the slot."""
    guest_server = house.runtime_data
    radio.phones += [phone("old", age=10), phone("other", uuid="x"), phone("A")]
    guest_server._poll(None)
    guest_server._poll(None)
    await asyncio.sleep(0.01)
    assert len(radio.clients) == 1
    client = radio.clients[0]

    await welcome(house, await enrol_key(hass, house), client)

    await client.disconnect()
    await asyncio.sleep(0.01)
    assert not guest_server._connected


async def test_limits_connections_and_blocks_garbage(hass, house, radio):
    """At most two phones at once; a misbehaving one has to wait."""
    guest_server = house.runtime_data
    radio.phones += [phone("A"), phone("B"), phone("C")]
    guest_server._poll(None)
    await asyncio.sleep(0.01)
    assert guest_server._connected == {"A", "B"}
    radio.clients[0].send(b"garbage")
    await asyncio.sleep(0.01)
    assert guest_server._connected == {"B"}
    assert guest_server._blocked_until["A"] > time.monotonic() + 20
    guest_server._poll(None)
    assert guest_server._connected == {"B", "C"}


async def test_unloading_disconnects(hass, house, radio):
    """Unloading the integration ends all connections."""
    radio.phones.append(phone("A"))
    house.runtime_data._poll(None)
    await asyncio.sleep(0.01)
    disconnected = []
    radio.clients[0].on_disconnect = disconnected.append
    assert await hass.config_entries.async_unload(house.entry_id)
    await asyncio.sleep(0.01)
    assert disconnected


async def test_out_of_range(hass, house, radio):
    """A failed connection is retried after a short delay."""
    radio.phones.append(phone("A", fails=True))
    house.runtime_data._poll(None)
    await asyncio.sleep(0.01)
    assert not house.runtime_data._connected
    assert house.runtime_data._blocked_until["A"] < time.monotonic() + 5


def test_signal(house, radio):
    """Only the connected proxy counts, and old measurements do not."""
    guest_server = house.runtime_data
    client = FakeClient(None, "kitchen")
    radio.signals.update(kitchen=(-80, 1), office=(-50, 1))
    assert guest_server._signal("A", client) == -80
    radio.signals["kitchen"] = (-80, 20)
    assert guest_server._signal("A", client) is None


async def test_reports_smoothed_signal(house, radio, monkeypatch):
    """One outlier does not reach the session, and losing the signal does."""
    monkeypatch.setattr(server, "SIGNAL_INTERVAL", 0)
    guest_server = house.runtime_data
    values = iter([-60, -60, -90, -60, None])
    monkeypatch.setattr(
        guest_server,
        "_signal",
        lambda _address, _client: next(values),
    )
    seen = []
    with pytest.raises((StopIteration, RuntimeError)):
        await guest_server._watch_signal(
            "A", None, SimpleNamespace(set_signal=seen.append)
        )
    assert seen == [-60, -60, -60, -60, None]


async def enrol_key(hass, house):
    """Return the key of an enrolled phone."""
    invited, _ = add_client(hass, house, "Anna")
    key = X25519PrivateKey.generate()
    hass.config_entries.async_update_subentry(
        house,
        invited,
        data={**invited.data, "public_key": key.public_key().public_bytes_raw().hex()},
    )
    return key


async def welcome(house, key, client):
    """Do the handshake as a phone and wait for the welcome."""
    public = X25519PrivateKey.from_private_bytes(
        bytes.fromhex(house.data["private_key"])
    ).public_key()
    noise = Handshake(key, remote_static=public.public_bytes_raw())
    client.send(noise.write_message())
    noise.read_message(await client.written.get())
    client.send(noise.write_message(b'{"v":1}'))
    _, receiving = noise.split()
    assert b'"welcome"' in receiving.decrypt(await client.written.get())


async def test_weak_signal_keeps_the_connection(hass, house, radio, monkeypatch):
    """The signal strength is only shown, however good another proxy is."""
    monkeypatch.setattr(server, "SIGNAL_INTERVAL", 0.01)
    guest_server = house.runtime_data
    radio.phones.append(phone("A"))
    radio.signals.update(kitchen=(-60, 0), office=(-90, 0))
    guest_server._poll(None)
    await asyncio.sleep(0.01)
    await welcome(house, await enrol_key(hass, house), radio.clients[0])

    for kitchen in ((-99, 0), (-99, 60)):
        radio.signals.update(kitchen=kitchen, office=(-40, 0))
        await asyncio.sleep(0.1)
        radio.phones[0] = phone("A")
        guest_server._poll(None)
        await asyncio.sleep(0.01)
        assert len(radio.clients) == 1
        assert not radio.clients[0].disconnected


async def test_no_reconnect_without_new_advertisement(house, radio):
    """A phone that said goodbye may only have been heard before that."""
    guest_server = house.runtime_data
    now = time.monotonic()
    radio.phones.append(phone("A", age=1))
    guest_server._blocked_until["A"] = now - 0.5
    guest_server._poll(None)
    assert not guest_server._connected
    radio.phones[0] = phone("A")
    guest_server._poll(None)
    assert guest_server._connected == {"A"}


async def test_ignores_phones_without_the_open_app(house, radio):
    """Home Assistant remembers the service of a phone after the app closed."""
    guest_server = house.runtime_data
    radio.phones.append(phone("A", raw=bytes.fromhex("02011a0aff4c001005")))
    guest_server._poll(None)
    assert not guest_server._connected
    service = bytes.fromhex("d1a4b0618c3e2d9f7a4c1e5b01103a7d")
    radio.phones[0] = phone("A", raw=bytes.fromhex("02011a1107") + service)
    guest_server._poll(None)
    assert guest_server._connected == {"A"}


async def test_short_delay_after_handshake_timeout(house, radio, monkeypatch):
    """The user may have closed the app and may open it again soon."""
    monkeypatch.setattr(session, "HANDSHAKE_TIMEOUT", 0.01)
    radio.phones.append(phone("A"))
    house.runtime_data._poll(None)
    await asyncio.sleep(0.1)
    assert house.runtime_data._blocked_until["A"] < time.monotonic() + 6
