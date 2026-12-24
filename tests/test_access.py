"""The tests that the security design requires."""

import asyncio
from datetime import timedelta

from freezegun.api import FrozenDateTimeFactory
import pytest

from custom_components.ble_guest_access import access, session
from custom_components.ble_guest_access.functions import merge
from custom_components.ble_guest_access.noise import Handshake, NoiseError
from homeassistant.util import dt as dt_util

from .conftest import Phone, add_client, add_profile, function


def update(hass, entry, client, **changes):
    """Change the settings of a client."""
    hass.config_entries.async_update_subentry(
        entry, client, data={**client.data, **changes}
    )


async def guest(hass, house, **kwargs):
    """Return an enrolled phone that may switch 'guest', and its client."""
    profile = add_profile(
        hass, house, "Guests", function("input_boolean.guest", "on", "off")
    )
    client, code = add_client(hass, house, "Anna", profile, **kwargs)
    await hass.async_block_till_done()
    phone = Phone(hass, house, code)
    assert (await phone.connect())["t"] == "welcome"
    await phone.until("functions")
    return phone, client


async def test_command_and_state(hass, house):
    """A command works, is logged, and the new state comes back."""
    events = []
    hass.bus.async_listen("ble_guest_access_command", events.append)
    phone, client = await guest(hass, house)
    assert set(phone.functions) == {"guest"}
    assert "input_boolean.guest" not in str(phone.functions)
    assert await phone.command("guest", "on") is None
    assert hass.states.get("input_boolean.guest").state == "on"
    if phone.functions["guest"]["state"] != "on":
        await phone.until("functions")
    assert phone.functions["guest"]["state"] == "on"
    await hass.async_block_till_done()
    assert events[0].data["client"] == "Anna"
    assert events[0].data["error"] is None
    assert hass.states.get("sensor.anna_status").state == "active"
    assert hass.states.get("sensor.anna_last_used").state != "unknown"


async def test_refuses_unknown_key(hass, house):
    """Someone who knows only the house key gets nothing."""
    _, code = add_client(hass, house, "Anna")
    phone = Phone(hass, house, code)
    assert await phone.connect(invitation=False) == {"t": "bye", "reason": "unknown"}
    phone.secret = bytes(16)
    assert (await phone.connect())["reason"] == "invitation_invalid"


@pytest.mark.parametrize(
    ("change", "reason"),
    [
        ({"paused": True}, "paused"),
        ({"expires_at": "2020-01-01T00:00:00+00:00"}, "expired"),
        ({"public_key": None}, "revoked"),
    ],
)
async def test_block_during_session(hass, house, change, reason):
    """Blocking ends the session at once and refuses later connections."""
    phone, client = await guest(hass, house)
    update(hass, house, client, **change)
    assert (await phone.until("bye"))["reason"] == reason
    await phone.task
    if reason != "revoked":
        assert (await phone.connect())["reason"] == reason


async def test_revoke_one_of_two(hass, house):
    """Revoking a client that never expires leaves the other one working."""
    anna, client = await guest(hass, house)
    _, code = add_client(hass, house, "Ben", client.data["profile"])
    ben = Phone(hass, house, code)
    await ben.connect()
    await ben.until("functions")
    hass.config_entries.async_remove_subentry(house, client.subentry_id)
    assert (await anna.until("bye"))["reason"] == "revoked"
    assert await ben.command("guest", "on") is None
    assert (await anna.connect(invitation=False))["reason"] == "unknown"


async def test_command_queued_before_revoke(hass, house):
    """A command that is waiting when the client is revoked does nothing."""
    # Home Assistant leaves a polling timer behind if the last sensor is removed.
    add_client(hass, house, "Ben")
    phone, client = await guest(hass, house)
    task = asyncio.create_task(phone.command("guest", "on"))
    hass.config_entries.async_remove_subentry(house, client.subentry_id)
    with pytest.raises(TimeoutError):
        await task
    assert hass.states.get("input_boolean.guest").state == "off"


@pytest.mark.parametrize(
    ("mode", "amount", "valid", "invalid"),
    [
        ("hours", 5, timedelta(hours=4, minutes=59), timedelta(hours=5, seconds=1)),
        ("days", 3, timedelta(days=2, hours=23), timedelta(days=3, seconds=1)),
        ("never", None, timedelta(days=5000), None),
    ],
)
async def test_expiry(
    hass, house, freezer: FrozenDateTimeFactory, mode, amount, valid, invalid
):
    """Access ends after the chosen time, counted from enrolling."""
    client, code = add_client(hass, house, "Anna", mode=mode, amount=amount)
    freezer.tick(timedelta(hours=20))
    phone = Phone(hass, house, code)
    assert (await phone.connect())["t"] == "welcome"
    phone.session.close()
    await phone.task
    start = dt_util.utcnow()
    freezer.move_to(start + valid)
    assert (await phone.connect())["t"] == "welcome"
    phone.session.close()
    await phone.task
    if invalid:
        freezer.move_to(start + invalid)
        assert (await phone.connect())["reason"] == "expired"


async def test_fixed_expiry(hass, house, freezer: FrozenDateTimeFactory):
    """A fixed time applies, also to an invitation that was never used."""
    until = (dt_util.utcnow() + timedelta(hours=2)).isoformat()
    _, first = add_client(hass, house, "Anna", mode="until", until=until)
    _, second = add_client(hass, house, "Ben", mode="until", until=until)
    phone = Phone(hass, house, first)
    assert (await phone.connect())["expires"] == until
    freezer.tick(timedelta(hours=2, seconds=1))
    phone.session.refresh()
    assert (await phone.until("bye"))["reason"] == "expired"
    assert (await Phone(hass, house, second).connect())["reason"] == (
        "invitation_invalid"
    )


async def test_session_ends_at_expiry(hass, house):
    """An open session ends by itself when access expires."""
    phone, client = await guest(hass, house)
    end = dt_util.utcnow() + timedelta(seconds=0.3)
    update(hass, house, client, expires_at=end.isoformat())
    assert (await phone.until("bye"))["reason"] == "expired"


async def test_permissions(hass, house):
    """State-only and foreign functions cannot be controlled."""
    hass.config_entries.async_update_entry(
        house, options={"functions": [function("input_boolean.stairs")]}
    )
    phone, _ = await guest(hass, house)
    add_profile(hass, house, "Kid", function("input_boolean.kid", "on"))
    assert set(phone.functions) == {"stairs", "guest"}
    assert await phone.command("stairs", "on") == "not_allowed"
    assert await phone.command("guest", "toggle") == "not_allowed"
    secret = bytes.fromhex(house.data["private_key"])
    kid = session.function_id(secret, "input_boolean.kid")
    assert await phone.command("", "on", identifier=kid) == "not_allowed"
    assert hass.states.get("input_boolean.kid").state == "off"

    hass.config_entries.async_update_entry(house, options={"functions": []})
    await phone.until("functions")
    assert set(phone.functions) == {"guest"}


async def test_limits(hass, house):
    """Values outside the limits, or of the wrong type, are refused."""
    calls = []
    hass.services.async_register("climate", "set_temperature", calls.append)
    hass.states.async_set("climate.room", "heat", {"min_temp": 5, "max_temp": 30})
    limited = function("climate.room", "temperature", min=18, max=23)
    hass.config_entries.async_update_entry(house, options={"functions": [limited]})
    _, code = add_client(hass, house, "Anna")
    phone = Phone(hass, house, code)
    await phone.connect()
    await phone.until("functions")
    for value in (17.9, 23.1, None, "20", True, float("nan")):
        assert await phone.command("room", "temperature", value) == "invalid_value"
    assert not calls
    assert await phone.command("room", "temperature", 21) is None
    assert calls[0].data["temperature"] == 21


def test_merge():
    """The same entity in both lists gets all actions and the wider limits."""
    merged = merge(
        [
            function("climate.a", "temperature", min=18, max=22),
            function("climate.a", "temperature", min=17, max=20),
            function("climate.b"),
            function("climate.b", "temperature", min=18, max=22),
        ]
    )
    assert merged["climate.a"] == function("climate.a", "temperature", min=17, max=22)
    assert merged["climate.b"] == function("climate.b", "temperature", min=18, max=22)


async def test_replay(hass, house):
    """A recorded session sent again has no effect."""
    phone, _ = await guest(hass, house)
    assert await phone.command("guest", "on") is None
    phone.session.close()
    await phone.task
    hass.states.async_set("input_boolean.guest", "off")

    async def ignore(_packet):
        pass

    replayed = session.Session(house.runtime_data, ignore, 50)
    for packet in phone.sent:
        replayed.receive(packet)
    with pytest.raises(NoiseError):
        await replayed.run()
    assert hass.states.get("input_boolean.guest").state == "off"


async def test_replay_within_session(hass, house):
    """Sending the same encrypted command twice ends the session."""
    phone, _ = await guest(hass, house)
    phone.sent.clear()
    assert await phone.command("guest", "on") is None
    for packet in list(phone.sent):
        phone.session.receive(packet)
    with pytest.raises(NoiseError):
        await phone.task


async def test_invitation_works_once(hass, house, freezer: FrozenDateTimeFactory):
    """A used, replaced or outdated QR code is refused."""
    client, code = add_client(hass, house, "Anna")
    assert (await Phone(hass, house, code).connect())["t"] == "welcome"
    assert (await Phone(hass, house, code).connect())["reason"] == "invitation_invalid"

    new_code, invitation = access.create_invitation(house)
    update(hass, house, client, **invitation)
    assert (await Phone(hass, house, code).connect())["reason"] == "invitation_invalid"
    freezer.tick(timedelta(hours=24, seconds=1))
    late = Phone(hass, house, new_code)
    assert (await late.connect())["reason"] == "invitation_invalid"


async def test_silent_phone(hass, house, monkeypatch):
    """A phone that never completes the handshake is dropped."""
    monkeypatch.setattr(session, "HANDSHAKE_TIMEOUT", 0.05)
    _, code = add_client(hass, house, "Anna")
    phone = Phone(hass, house, code)
    silent = session.Session(house.runtime_data, None, 50)
    with pytest.raises(TimeoutError):
        await silent.run()
    # Also if it starts and then stops half-way.
    sent = []

    async def deliver(packet):
        sent.append(packet)

    halfway = session.Session(house.runtime_data, deliver, 50)
    noise = Handshake(phone.key, remote_static=phone.house)
    for packet in session.split(noise.write_message(), 50):
        halfway.receive(packet)
    with pytest.raises(TimeoutError):
        await halfway.run()
    assert sent


async def test_phone_says_goodbye(hass, house):
    """The session ends when the app closes."""
    phone, _ = await guest(hass, house)
    phone.send_raw(phone.sending.encrypt(b'{"t":"bye"}'))
    async with asyncio.timeout(1):
        await phone.task


async def test_signal(hass, house):
    """Only relevant changes of the signal strength reach the phone."""
    phone, _ = await guest(hass, house)
    for rssi in (-60, -62, -57, -70, None):
        phone.session.set_signal(rssi)
        await asyncio.sleep(0.01)
    received = [await phone.until("signal") for _ in range(3)]
    assert [message["rssi"] for message in received] == [-60, -70, None]


async def test_signal_before_welcome(hass, house):
    """A signal strength measured during the handshake is sent afterwards."""
    phone, _ = await guest(hass, house)
    phone.session.close()
    await phone.task
    original = session.Session._handshake

    async def handshake(self):
        self.set_signal(-75)
        return await original(self)

    with pytest.MonkeyPatch.context() as patch:
        patch.setattr(session.Session, "_handshake", handshake)
        assert (await phone.connect(invitation=False))["t"] == "welcome"
    assert (await phone.until("signal"))["rssi"] == -75


async def test_idle(hass, house, monkeypatch):
    """An idle phone is told so and disconnected."""
    monkeypatch.setattr(session, "IDLE_TIMEOUT", 0.05)
    phone, _ = await guest(hass, house)
    assert (await phone.until("bye"))["reason"] == "idle"
