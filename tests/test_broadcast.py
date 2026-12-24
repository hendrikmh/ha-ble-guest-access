"""Broadcasting states to phones whose connection has ended."""

import asyncio
import base64
import hashlib
import hmac
import json
from pathlib import Path

from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
import pytest

from custom_components.ble_guest_access import access, broadcast, session, status_layout

from .conftest import Phone, add_client, function

VECTORS = Path(__file__).parents[1] / "protocol" / "vectors.json"


class Receiver:
    """The part of the app that listens."""

    def __init__(self, message):
        self.key = base64.b64decode(message["key"])
        self.fields, self.counter = message["fields"], 0

    def read(self, packet):
        """Return the states, None if the packet is old or not for this phone."""
        packet = bytes.fromhex(packet)

        def mac(purpose, data):
            key = hmac.digest(self.key, purpose, hashlib.sha256)
            return hmac.digest(key, data, hashlib.sha256)

        if len(packet) != 13:
            return None
        if mac(b"authentication", packet[:9])[:4] != packet[9:]:
            return None
        if (counter := int.from_bytes(packet[:2])) <= self.counter:
            return None
        self.counter = counter
        aes_key = hmac.digest(self.key, b"encryption", hashlib.sha256)
        aes = Cipher(
            algorithms.AES(aes_key), modes.CTR(packet[:2] + bytes(14))
        ).decryptor()
        number = int.from_bytes(aes.update(packet[2:9]) + aes.finalize())
        states = {}
        for field in reversed(self.fields):
            if "values" in field:
                size = len(field["values"]) + 1
            else:
                size = field["count"] + 1
            number, index = divmod(number, size)
            if index == 0:
                value = None
            elif "values" in field:
                value = field["values"][index - 1]
            else:
                value = round(field["min"] + (index - 1) * field["step"], 3)
            states[field["id"], field["key"]] = value
        assert number == 0
        return states


@pytest.fixture
def proxies(hass, monkeypatch):
    """Two proxies that can broadcast, and one other action."""
    monkeypatch.setattr(broadcast, "COLLECT_TIME", 0)
    calls = {"hall": [], "kitchen": []}
    for name, received in calls.items():

        async def handle(call, received=received):
            received.append(call.data["packets"])

        hass.services.async_register("esphome", f"{name}_guest_status", handle)
    hass.services.async_register("esphome", "hall_restart", handle)
    return calls


def allow(hass, house, *functions, enabled=True):
    """Set the shared functions."""
    hass.config_entries.async_update_entry(
        house, options={"functions": list(functions), "broadcast": enabled}
    )


async def settle():
    """Let the broadcaster do its work."""
    await asyncio.sleep(0.02)


async def rest(hass, house, name="Anna"):
    """Connect a new phone, lose the connection, and return what is left."""
    client, code = add_client(hass, house, name)
    phone = Phone(hass, house, code)
    await phone.connect()
    receiver = Receiver(await phone.until("broadcast"))
    phone.session.close()
    await phone.task
    await settle()
    return client, phone, receiver


async def test_states_arrive_without_a_connection(hass, house, proxies):
    """Every change is broadcast by all proxies, readable by this phone only."""
    allow(hass, house, function("input_boolean.stairs", "on", "off"))
    _, code = add_client(hass, house, "Anna")
    phone = Phone(hass, house, code)
    await phone.connect()
    receiver = Receiver(await phone.until("broadcast"))
    key = (phone.functions["stairs"]["id"], "state")

    hass.states.async_set("input_boolean.stairs", "on", {"friendly_name": "stairs"})
    await phone.until("functions")
    await settle()
    assert proxies == {"hall": [], "kitchen": []}  # not while connected

    phone.session.close()
    await phone.task
    await settle()
    assert receiver.read(proxies["hall"][-1][0]) == {key: "on"}
    assert proxies["hall"] == proxies["kitchen"]

    hass.states.async_set("input_boolean.stairs", "off")
    await settle()
    packet = proxies["hall"][-1][0]
    assert receiver.read(packet) == {key: "off"}
    assert receiver.read(packet) is None  # a replay

    _, _, other = await rest(hass, house, "Ben")
    packets = proxies["hall"][-1]
    assert len(packets) == 2
    assert [other.read(p) is None for p in packets] == [True, False]


async def test_new_key_for_every_connection(hass, house, proxies):
    """Connecting stops the broadcast; afterwards the old key is useless."""
    allow(hass, house, function("input_boolean.stairs"))
    _, phone, old = await rest(hass, house)
    await phone.connect(invitation=False)
    await settle()
    assert proxies["hall"][-1] == []
    new = Receiver(await phone.until("broadcast"))
    phone.session.close()
    await phone.task
    await settle()
    assert old.read(proxies["hall"][-1][0]) is None
    assert new.read(proxies["hall"][-1][0])


async def test_replaced_session_gets_no_key(hass, house, proxies):
    """Otherwise a phone that reconnects quickly would go without one."""
    allow(hass, house, function("input_boolean.stairs"))
    _, code = add_client(hass, house, "Anna")
    phone = Phone(hass, house, code)
    await phone.connect()
    old = phone.session
    await phone.until("broadcast")
    await phone.connect(invitation=False)
    guest_server = house.runtime_data
    details = (old._public_key.hex(), old._functions)
    # As if the old session still had a state change to handle.
    guest_server.broadcaster.stop(old._client_id)
    assert guest_server.prepare_broadcast(old._client_id, old, *details) is None
    assert guest_server.prepare_broadcast(old._client_id, phone.session, *details)
    phone.session.close()
    await phone.task


async def test_survives_an_error(hass, house, proxies, monkeypatch, caplog):
    """The next change is broadcast even if one packet could not be made."""
    allow(hass, house, function("input_boolean.stairs"))
    _, _, receiver = await rest(hass, house)
    with monkeypatch.context() as patch:
        patch.setattr(status_layout, "pack", None)
        hass.states.async_set("input_boolean.stairs", "on")
        await settle()
    assert "Could not broadcast the states" in caplog.text
    sent = len(proxies["hall"])
    hass.states.async_set("input_boolean.stairs", "off")
    await settle()
    assert len(proxies["hall"]) == sent + 1
    assert receiver.read(proxies["hall"][-1][0])


async def test_idle_rests_but_goodbye_does_not(hass, house, proxies, monkeypatch):
    """The app is closed after its bye, but still open after ours for idling."""
    allow(hass, house, function("input_boolean.stairs"))
    _, code = add_client(hass, house, "Anna")
    phone = Phone(hass, house, code)
    await phone.connect()
    await phone.until("broadcast")
    phone.send_raw(phone.sending.encrypt(b'{"t":"bye"}'))
    await phone.task
    await settle()
    assert proxies["hall"] == [] or proxies["hall"][-1] == []

    monkeypatch.setattr(session, "IDLE_TIMEOUT", 0.05)
    await phone.connect(invitation=False)
    assert (await phone.until("bye"))["reason"] == "idle"
    await phone.task
    await settle()
    assert len(proxies["hall"][-1]) == 1


@pytest.mark.parametrize(
    "change", ["pause", "delete", "invite", "functions", "disable", "restored", "time"]
)
async def test_ends_with_access(hass, house, proxies, monkeypatch, change):
    """Whoever loses access gets no more packets."""
    allow(hass, house, function("input_boolean.stairs"))
    # Home Assistant cannot unload a sensor platform cleanly without sensors.
    add_client(hass, house, "Ben")
    client, _, _ = await rest(hass, house)
    assert len(proxies["hall"][-1]) == 1
    client = house.subentries[client.subentry_id]
    entries = hass.config_entries

    def update(data):
        entries.async_update_subentry(house, client, data={**client.data, **data})

    match change:
        case "pause":
            update({"paused": True})
        case "delete":
            entries.async_remove_subentry(house, client.subentry_id)
        case "invite":
            update(access.create_invitation(house)[1])
        case "functions":
            allow(hass, house, function("input_boolean.kid"))
        case "disable":
            allow(hass, house, function("input_boolean.stairs"), enabled=False)
        case "restored":
            house.runtime_data.restore_check.blocked = True
            house.runtime_data.broadcaster.refresh()
        case "time":
            house.runtime_data.broadcaster._on_air[client.subentry_id].ends_at = 0
            hass.states.async_set("input_boolean.stairs", "on")
    await hass.async_block_till_done()
    await settle()
    assert proxies["hall"][-1] == []


async def test_expiry_and_refresh(hass, house, proxies, monkeypatch):
    """New counters come without a change, until access expires."""
    monkeypatch.setattr(broadcast, "REFRESH_INTERVAL", 0.02)
    allow(hass, house, function("input_boolean.stairs"))
    _, _, receiver = await rest(hass, house)
    await asyncio.sleep(0.05)
    assert receiver.read(proxies["hall"][0][0])
    assert receiver.read(proxies["hall"][-1][0])
    sent = len(proxies["hall"])
    await asyncio.sleep(0.1)
    # One timer, however many packets were sent.
    assert sent + 2 <= len(proxies["hall"]) <= sent + 7
    monkeypatch.setattr(access, "status", lambda _client: access.STATUS_EXPIRED)
    await asyncio.sleep(0.05)
    assert proxies["hall"][-1] == []


async def test_off_without_option_or_proxy(hass, house, proxies):
    """Nothing changes for the phone unless the owner sets this up."""
    allow(hass, house, function("input_boolean.stairs"), enabled=False)
    _, code = add_client(hass, house, "Anna")
    phone = Phone(hass, house, code)
    await phone.connect()
    await phone.until("functions")
    with pytest.raises(TimeoutError):
        async with asyncio.timeout(0.05):
            await phone.until("broadcast")
    phone.session.close()
    await phone.task
    await settle()
    assert proxies["hall"] == [] or proxies["hall"][-1] == []


async def test_only_the_newest_clients(hass, house, proxies):
    """The first of five phones loses its place."""
    allow(hass, house, function("input_boolean.stairs"))
    receivers = [(await rest(hass, house, str(i)))[2] for i in range(5)]
    packets = proxies["hall"][-1]
    readable = [any(r.read(p) for p in packets) for r in receivers]
    assert readable == [False, True, True, True, True]


async def test_unload_stops_the_proxies(hass, house, proxies):
    """The proxies do not keep the last states on air."""
    allow(hass, house, function("input_boolean.stairs"))
    await rest(hass, house)
    assert await hass.config_entries.async_unload(house.entry_id)
    assert proxies["hall"][-1] == []


async def test_layout(hass):
    """Values survive packing, and what cannot be packed is left out."""
    states = {
        "light.a": ("on", {"brightness": 128}),
        "light.b": ("off", {"brightness": None}),
        "climate.a": (
            "heat",
            {
                "temperature": 21.5,
                "current_temperature": 20.3,
                "min_temp": 5,
                "max_temp": 30,
            },
        ),
        "sensor.t": ("-3.7", {"unit_of_measurement": "°C"}),
        "sensor.w": ("1234", {"unit_of_measurement": "W"}),
        "select.m": ("b", {"options": ["a", "b"]}),
        "cover.x": ("unavailable", {}),
        "switch.u": ("unknown", {}),
        "scene.s": ("2026-01-01", {}),
        "lock.door": ("locked", {}),
        "alarm_control_panel.a": ("armed_away", {}),
        "cover.gate": ("closed", {"device_class": "gate"}),
        "binary_sensor.window": ("off", {"device_class": "window"}),
        "binary_sensor.smoke": ("off", {"device_class": "smoke"}),
        "binary_sensor.motion": ("off", {"device_class": "motion"}),
    }
    functions = {}
    for entity_id, (state, attributes) in states.items():
        hass.states.async_set(entity_id, state, attributes)
        actions = {"light": ["on", "off", "brightness"], "select": ["select"]}
        functions[entity_id] = function(
            entity_id, *actions.get(entity_id.split(".")[0], [])
        )
    layout = status_layout.create(hass, functions)
    receiver = Receiver(
        {
            "key": base64.b64encode(bytes(32)),
            "fields": json.loads(json.dumps([f.as_dict() for f in layout])),
        }
    )
    packed = status_layout.pack(hass, functions, layout)
    packet = broadcast.encrypt(bytes(32), 1, packed).hex()
    assert receiver.read(packet) == {
        ("light.a", "state"): "on",
        ("light.a", "value"): 50,
        ("light.b", "state"): "off",
        ("light.b", "value"): None,
        ("climate.a", "state"): "heat",
        ("climate.a", "value"): 21.5,
        ("climate.a", "current"): 20.3,
        ("sensor.t", "state"): -3.7,
        ("select.m", "state"): "b",
        ("cover.x", "state"): "unavailable",
        ("switch.u", "state"): None,
        ("binary_sensor.motion", "state"): "off",
    }

    for number in range(60):
        hass.states.async_set(f"switch.n{number}", "on")
    many = {f"switch.n{n}": function(f"switch.n{n}") for n in range(60)}
    layout = status_layout.create(hass, many)
    assert len(layout) == 28
    assert len(status_layout.pack(hass, many, layout)) == 7


def test_vector():
    """The packet in vectors.json is what this code makes."""
    vector = json.loads(VECTORS.read_text())["broadcast"]
    receiver = Receiver(vector["message"])
    packet = broadcast.encrypt(
        receiver.key, vector["counter"], bytes.fromhex(vector["states"])
    ).hex()
    assert packet == vector["packet"]
    assert receiver.read(packet) == {
        (item["id"], item["key"]): item["value"] for item in vector["values"]
    }
