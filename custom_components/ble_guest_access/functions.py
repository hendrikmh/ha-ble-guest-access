"""Functions: the single parts of a device that a client may see or control.

A function is stored as a dict with the keys entity_id, actions (empty means
state only) and, for climate devices, the optional limits min and max.
"""

from __future__ import annotations

import asyncio
from collections.abc import Iterable
import hashlib
import hmac
import math
from typing import Any

import probatio

from homeassistant.const import ATTR_ENTITY_ID, STATE_UNAVAILABLE, STATE_UNKNOWN
from homeassistant.core import Context, HomeAssistant, State, split_entity_id
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers import (
    area_registry as ar,
    device_registry as dr,
    entity_registry as er,
)

type Function = dict[str, Any]

# Domain -> action -> service. Domains without actions can only show a state.
ACTIONS: dict[str, dict[str, str]] = {
    "alarm_control_panel": {},
    "binary_sensor": {},
    "climate": {"temperature": "set_temperature"},
    "cover": {"open": "open_cover", "close": "close_cover", "stop": "stop_cover"},
    "fan": {"on": "turn_on", "off": "turn_off"},
    "input_boolean": {"on": "turn_on", "off": "turn_off"},
    "input_select": {"select": "select_option"},
    "light": {"on": "turn_on", "off": "turn_off", "brightness": "turn_on"},
    "lock": {"lock": "lock", "unlock": "unlock"},
    "scene": {"activate": "turn_on"},
    "script": {"run": "turn_on"},
    "select": {"select": "select_option"},
    "sensor": {},
    "switch": {"on": "turn_on", "off": "turn_off"},
}
SENSITIVE_DOMAINS = {"alarm_control_panel", "lock"}
SENSITIVE_COVERS = {"door", "garage", "gate"}

SERVICE_TIMEOUT = 10


class CommandError(Exception):
    """A command was refused or failed; the message is sent to the client."""


def is_sensitive(hass: HomeAssistant, entity_id: str) -> bool:
    """Return if adding this entity needs an extra confirmation."""
    domain = split_entity_id(entity_id)[0]
    if domain in SENSITIVE_DOMAINS:
        return True
    state = hass.states.get(entity_id)
    return (
        domain == "cover"
        and state is not None
        and state.attributes.get("device_class") in SENSITIVE_COVERS
    )


def function_id(secret: bytes, entity_id: str) -> str:
    """Return a stable ID that does not reveal the entity ID."""
    return hmac.new(secret, entity_id.encode(), hashlib.sha256).hexdigest()[:16]


def merge(functions: Iterable[Function]) -> dict[str, Function]:
    """Combine functions by entity; the client gets the actions of all of them."""
    merged: dict[str, Function] = {}
    for function in functions:
        entity_id = function["entity_id"]
        if (current := merged.get(entity_id)) is None:
            merged[entity_id] = dict(function)
            continue
        combined = {
            "entity_id": entity_id,
            "actions": list(dict.fromkeys(current["actions"] + function["actions"])),
        }
        # Limits only matter where the temperature may be set at all.
        limited = [f for f in (current, function) if "temperature" in f["actions"]]
        for key, widest in (("min", min), ("max", max)):
            if limited and all(key in f for f in limited):
                combined[key] = widest(f[key] for f in limited)
        merged[entity_id] = combined
    return merged


def _limits(function: Function, state: State) -> tuple[float, float]:
    """Return the allowed temperatures: ours, within those of the device."""
    low = state.attributes.get("min_temp", 7)
    high = state.attributes.get("max_temp", 35)
    return max(low, function.get("min", low)), min(high, function.get("max", high))


def describe(
    hass: HomeAssistant, identifier: str, function: Function
) -> dict[str, Any] | None:
    """Describe a function for the app, or return None if it does not exist."""
    entity_id = function["entity_id"]
    if (state := hass.states.get(entity_id)) is None:
        return None
    domain = split_entity_id(entity_id)[0]
    attributes = state.attributes
    result: dict[str, Any] = {
        "id": identifier,
        "name": state.name,
        "area": _area_name(hass, entity_id),
        "kind": domain,
        "actions": function["actions"],
        "state": state.state,
        "available": state.state != STATE_UNAVAILABLE,
    }
    # The state of a scene is only the time it was last used.
    if domain == "scene":
        result["state"] = ""
    elif state.state == STATE_UNKNOWN:
        result["state"] = "unknown"
    if unit := attributes.get("unit_of_measurement"):
        result["unit"] = unit
    if domain == "light" and (brightness := attributes.get("brightness")) is not None:
        result["value"] = max(1, round(brightness / 255 * 100))
    if domain == "climate":
        result["value"] = attributes.get("temperature")
        result["current"] = attributes.get("current_temperature")
        result["unit"] = hass.config.units.temperature_unit
        if "temperature" in function["actions"]:
            result["min"], result["max"] = _limits(function, state)
            result["step"] = attributes.get("target_temp_step") or 0.5
    if "select" in function["actions"]:
        result["options"] = list(attributes.get("options") or [])
    return {key: value for key, value in result.items() if value is not None}


def _area_name(hass: HomeAssistant, entity_id: str) -> str | None:
    if (entity := er.async_get(hass).async_get(entity_id)) is None:
        return None
    area_id = entity.area_id
    if area_id is None and entity.device_id:
        device = dr.async_get(hass).async_get(entity.device_id)
        area_id = device.area_id if device else None
    area = ar.async_get(hass).async_get_area(area_id) if area_id else None
    return area.name if area else None


def _number(value: Any, low: float, high: float) -> float:
    if (
        isinstance(value, bool)
        or not isinstance(value, (int, float))
        or not math.isfinite(value)
        or not low <= value <= high
    ):
        raise CommandError("invalid_value")
    return value


async def async_execute(
    hass: HomeAssistant, function: Function, action: Any, value: Any, context: Context
) -> None:
    """Run an action after checking it against the function's permissions."""
    entity_id = function["entity_id"]
    domain = split_entity_id(entity_id)[0]
    if action not in function["actions"] or action not in ACTIONS.get(domain, {}):
        raise CommandError("not_allowed")
    state = hass.states.get(entity_id)
    if state is None or state.state == STATE_UNAVAILABLE:
        raise CommandError("unavailable")

    data: dict[str, Any] = {ATTR_ENTITY_ID: entity_id}
    if action == "brightness":
        data["brightness_pct"] = _number(value, 1, 100)
    elif action == "temperature":
        data["temperature"] = _number(value, *_limits(function, state))
    elif action == "select":
        if value not in (state.attributes.get("options") or []):
            raise CommandError("invalid_value")
        data["option"] = value

    try:
        async with asyncio.timeout(SERVICE_TIMEOUT):
            await hass.services.async_call(
                domain, ACTIONS[domain][action], data, blocking=True, context=context
            )
    except (HomeAssistantError, probatio.Invalid, TimeoutError) as err:
        raise CommandError("failed") from err
