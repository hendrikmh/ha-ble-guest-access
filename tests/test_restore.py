"""Clients of a restored backup stay blocked until they are confirmed."""

from pathlib import Path

from homeassistant.components.backup.const import EXCLUDE_FROM_BACKUP
from homeassistant.helpers import issue_registry as ir
from homeassistant.setup import async_setup_component
import pytest

from custom_components.ble_guest_access.const import DOMAIN
from custom_components.ble_guest_access.repairs import async_create_fix_flow
from custom_components.ble_guest_access.restore_check import FILE_NAME, ISSUE_RESTORED

from .conftest import Phone, add_client, add_profile, function


@pytest.fixture(autouse=True)
def _config_dir(hass, tmp_path):
    """Keep the file of each test apart; runs before the house is set up."""
    hass.config.config_dir = str(tmp_path)


@pytest.fixture
def file(hass):
    """Return the path of the file."""
    return Path(hass.config.path(FILE_NAME))


def issue(hass):
    """Return the open issue, if any."""
    return ir.async_get(hass).async_get_issue(DOMAIN, ISSUE_RESTORED)


async def reload(hass, house):
    """Restart the integration."""
    assert await hass.config_entries.async_reload(house.entry_id)
    await hass.async_block_till_done()


async def enrolled(hass, house):
    """Return an enrolled client and its phone."""
    client, code = add_client(hass, house, "Anna")
    await hass.async_block_till_done()
    phone = Phone(hass, house, code)
    assert (await phone.connect())["t"] == "welcome"
    phone.session.close()
    await phone.task
    await hass.async_block_till_done()
    return client, phone


def test_file_is_not_in_backups():
    """Home Assistant excludes the file by its name."""
    assert any(Path(FILE_NAME).full_match(pattern) for pattern in EXCLUDE_FROM_BACKUP)


async def test_normal_restart(hass, house, file):
    """Changes and restarts do not block anyone."""
    assert file.exists()
    _, phone = await enrolled(hass, house)
    add_profile(hass, house, "Guests", function("input_boolean.guest", "on"))
    hass.config_entries.async_update_entry(
        house, options={"functions": [function("input_boolean.stairs", "on")]}
    )
    await hass.async_block_till_done()
    await reload(hass, house)
    assert not issue(hass)
    assert (await phone.connect(invitation=False))["t"] == "welcome"


async def test_restore_blocks_until_confirmed(hass, house, file):
    """A restore removes the file, so nobody gets in before the confirmation."""
    client, phone = await enrolled(hass, house)
    file.unlink()
    await reload(hass, house)
    status = "sensor.anna_status"
    assert hass.states.get(status).state == "unconfirmed"
    assert "Anna" in issue(hass).translation_placeholders["clients"]
    message = await phone.connect(invitation=False)
    assert message == {"t": "bye", "reason": "paused"}

    # Neither a change nor a restart counts as a confirmation.
    invited, code = add_client(hass, house, "Ben")
    await hass.async_block_till_done()
    assert "Ben" in issue(hass).translation_placeholders["clients"]
    await reload(hass, house)
    assert issue(hass)
    assert not file.exists()
    guest = Phone(hass, house, code)
    assert (await guest.connect())["reason"] == "paused"
    # The invitation is not used up.
    assert house.subentries[invited.subentry_id].data["invitation_hash"]

    assert await async_setup_component(hass, "repairs", {})
    flow = await async_create_fix_flow(hass, ISSUE_RESTORED, None)
    flow.hass, flow.issue_id = hass, ISSUE_RESTORED
    flow.context, flow.handler, flow.flow_id = {}, DOMAIN, "1"
    flow.data = dict(issue(hass).data)
    form = await flow.async_step_init()
    assert form["type"] == "form"
    assert "Anna" in form["description_placeholders"]["clients"]
    assert (await flow.async_step_confirm({}))["type"] == "create_entry"
    assert hass.states.get(status).state == "active"
    assert (await phone.connect(invitation=False))["t"] == "welcome"
    phone.session.close()
    await phone.task
    assert (await guest.connect())["t"] == "welcome"
    guest.session.close()
    await guest.task
    await hass.async_block_till_done()
    await reload(hass, house)
    assert not issue(hass)
    assert client.subentry_id in house.subentries


async def test_old_settings_with_new_file(hass, house, file):
    """Old settings are also noticed if the file survives."""
    await enrolled(hass, house)
    before = file.read_text()
    client, _ = add_client(hass, house, "Ben")
    await hass.async_block_till_done()
    assert file.read_text() != before
    file.write_text(before)
    await reload(hass, house)
    assert issue(hass)
    # Deleting the client leads back to the known settings, but only the owner
    # can say that this is right.
    hass.config_entries.async_remove_subentry(house, client.subentry_id)
    await hass.async_block_till_done()
    assert house.runtime_data.restore_check.blocked


async def test_update_from_a_version_without_check(hass, house, file):
    """The first start with this check does not block anyone."""
    data = {k: v for k, v in house.data.items() if k != "restore_check"}
    assert await hass.config_entries.async_unload(house.entry_id)
    file.unlink()
    hass.config_entries.async_update_entry(house, data=data)
    assert await hass.config_entries.async_setup(house.entry_id)
    assert not house.runtime_data.restore_check.blocked
    assert house.data["restore_check"]
    assert file.exists()
