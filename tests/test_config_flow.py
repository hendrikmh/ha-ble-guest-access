"""The settings pages."""

from custom_components.ble_guest_access.const import DOMAIN
from homeassistant.data_entry_flow import FlowResultType

from .conftest import Phone


async def test_setup(hass):
    """Setting up creates a key and gives access to nothing."""
    result = await hass.config_entries.flow.async_init(
        DOMAIN, context={"source": "user"}
    )
    result = await hass.config_entries.flow.async_configure(result["flow_id"], {})
    assert result["type"] is FlowResultType.CREATE_ENTRY
    assert len(bytes.fromhex(result["data"]["private_key"])) == 32
    assert result["options"] == {"functions": []}


async def test_shared_functions(hass, house):
    """Each entity gets its own actions; sensors need no question."""
    hass.states.async_set("sensor.temperature", "20")
    hass.states.async_set("lock.door", "locked")
    flow = hass.config_entries.options
    result = await flow.async_init(house.entry_id)
    result = await flow.async_configure(
        result["flow_id"],
        {
            "entities": ["input_boolean.stairs", "sensor.temperature", "lock.door"],
            "broadcast": True,
        },
    )
    assert result["step_id"] == "function"
    result = await flow.async_configure(result["flow_id"], {"actions": ["on"]})
    assert result["description_placeholders"]["entity_id"] == "lock.door"
    result = await flow.async_configure(
        result["flow_id"], {"actions": ["lock"], "confirm": False}
    )
    assert result["errors"] == {"confirm": "not_confirmed"}
    result = await flow.async_configure(
        result["flow_id"], {"actions": ["lock"], "confirm": True}
    )
    assert result["type"] is FlowResultType.CREATE_ENTRY
    assert house.options["functions"] == [
        {"entity_id": "input_boolean.stairs", "actions": ["on"]},
        {"entity_id": "sensor.temperature", "actions": []},
        {"entity_id": "lock.door", "actions": ["lock"]},
    ]
    assert house.options["broadcast"] is True


async def test_profile_and_client(hass, house):
    """Create a profile, copy it, invite a client, and edit it."""
    flow = hass.config_entries.subentries
    result = await flow.async_init(
        (house.entry_id, "profile"), context={"source": "user"}
    )
    result = await flow.async_configure(
        result["flow_id"], {"name": "Guests", "entities": ["input_boolean.guest"]}
    )
    result = await flow.async_configure(result["flow_id"], {"actions": ["on"]})
    assert result["type"] is FlowResultType.CREATE_ENTRY
    (guests,) = house.get_subentries_of_type("profile")

    result = await flow.async_init(
        (house.entry_id, "profile"), context={"source": "user"}
    )
    result = await flow.async_configure(
        result["flow_id"],
        {"name": "Copy", "copy_from": guests.subentry_id, "entities": []},
    )
    await flow.async_configure(result["flow_id"], {"actions": ["on"]})
    assert [p.title for p in house.get_subentries_of_type("profile")] == [
        "Guests",
        "Copy",
    ]

    result = await flow.async_init(
        (house.entry_id, "client"), context={"source": "user"}
    )
    settings = {"name": "Anna", "profile": guests.subentry_id, "expiry_mode": "days"}
    result = await flow.async_configure(result["flow_id"], settings)
    assert result["errors"] == {"expiry_amount": "amount_required"}
    result = await flow.async_configure(
        result["flow_id"], settings | {"expiry_amount": 3}
    )
    assert result["step_id"] == "invitation"
    code = result["data_schema"].schema["qr_code"].config["data"]
    phone = Phone(hass, house, code)
    assert (await phone.connect())["t"] == "welcome"
    result = await flow.async_configure(result["flow_id"], {})
    assert result["reason"] == "invited"
    (client,) = house.get_subentries_of_type("client")

    async def edit(**changes):
        result = await flow.async_init(
            (house.entry_id, "client"),
            context={"source": "reconfigure", "subentry_id": client.subentry_id},
        )
        result = await flow.async_configure(
            result["flow_id"], {"next_step_id": "edit"}
        )
        return await flow.async_configure(
            result["flow_id"],
            settings | {"expiry_amount": 3, "paused": False} | changes,
        )

    before = client.data["expires_at"]
    assert (await edit(name="Anna 2"))["reason"] == "reconfigure_successful"
    assert client.title == "Anna 2"
    assert client.data["expires_at"] == before
    await edit(expiry_amount=5)
    assert client.data["expires_at"] > before
    result = await edit(expiry_mode="until", expiry_until="2020-01-01 12:00:00")
    assert result["errors"] == {"expiry_until": "until_in_past"}
    await edit(expiry_mode="until", expiry_until="2099-01-01 12:00:00")
    assert client.data["expires_at"].startswith("2099-01-01")
    await edit(expiry_mode="never")
    assert client.data["expires_at"] is None
    await edit(paused=True)
    assert (await phone.until("bye"))["reason"] == "paused"

    result = await flow.async_init(
        (house.entry_id, "client"),
        context={"source": "reconfigure", "subentry_id": client.subentry_id},
    )
    result = await flow.async_configure(
        result["flow_id"], {"next_step_id": "new_invitation"}
    )
    result = await flow.async_configure(result["flow_id"], {})
    assert result["step_id"] == "invitation"
    assert client.data["public_key"] is None
