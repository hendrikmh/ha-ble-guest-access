"""Pack the states of a client's functions into a few bytes.

The house and the phone agree on a layout during a connection: a list of fields
that each have a fixed number of possible values. A packet then only holds the
numbers of the current values, as one large number with a different base for
each field. Number 0 of every field means that the value is not known.
"""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass
import math
from typing import Any

from homeassistant.const import (
    PERCENTAGE,
    STATE_OFF,
    STATE_ON,
    STATE_UNAVAILABLE,
    UnitOfTemperature,
)
from homeassistant.core import HomeAssistant

from .functions import Function, describe, is_sensitive

LAYOUT_BYTES = 7
CAPACITY = 256**LAYOUT_BYTES

ON_OFF = [STATE_UNAVAILABLE, STATE_OFF, STATE_ON]
STATES: dict[str, list[str]] = {
    "binary_sensor": ON_OFF,
    "climate": [
        STATE_UNAVAILABLE,
        "off",
        "heat",
        "cool",
        "heat_cool",
        "auto",
        "dry",
        "fan_only",
    ],
    "cover": [STATE_UNAVAILABLE, "open", "opening", "closed", "closing"],
    "fan": ON_OFF,
    "input_boolean": ON_OFF,
    "light": ON_OFF,
    "switch": ON_OFF,
}
# Unit -> lowest value, highest value and step. Sensors with other units would
# need more room than they are worth.
SENSORS = {
    PERCENTAGE: (0, 100, 0.1),
    UnitOfTemperature.CELSIUS: (-50, 100, 0.1),
    UnitOfTemperature.FAHRENHEIT: (-58, 212, 0.1),
}
MAX_OPTIONS = 50
# Like locks, alarm panels and doors that can be opened, these are left out on
# purpose: a delayed or forged packet must never hide an open door or an alarm.
SENSITIVE_SENSORS = {
    "carbon_monoxide",
    "door",
    "garage_door",
    "gas",
    "lock",
    "opening",
    "problem",
    "safety",
    "smoke",
    "tamper",
    "window",
}


@dataclass(frozen=True, slots=True)
class Field:
    """One value of a function: a choice from a list, or a number."""

    function: str
    key: str
    values: tuple[str, ...] = ()
    low: float = 0
    high: float = 0
    step: float = 0

    @property
    def size(self) -> int:
        """Return how many different numbers the field needs."""
        if self.step:
            # Not all ranges are a whole number of steps.
            return 2 + math.floor((self.high - self.low) / self.step + 1e-6)
        return 1 + len(self.values)

    def encode(self, value: Any) -> int:
        """Return the number of a value, 0 if the field cannot express it."""
        if not self.step:
            return 1 + self.values.index(value) if value in self.values else 0
        try:
            number = float(value)
        except (TypeError, ValueError):
            return 0
        if not math.isfinite(number) or not self.low <= number <= self.high:
            return 0
        return min(1 + round((number - self.low) / self.step), self.size - 1)

    def as_dict(self) -> dict[str, Any]:
        """Return the field as it is sent to the phone."""
        result: dict[str, Any] = {"id": self.function, "key": self.key}
        if self.step:
            # Not the highest value, so that both sides count the same steps.
            count = self.size - 1
            return result | {"min": self.low, "step": self.step, "count": count}
        return result | {"values": list(self.values)}


def _fields(
    identifier: str, description: Mapping[str, Any], attributes: Mapping[str, Any]
) -> list[Field]:
    """Return the fields of one function, none if it cannot be packed."""
    kind = description["kind"]
    if kind == "sensor":
        if (limits := SENSORS.get(description.get("unit", ""))) is None:
            return []
        return [Field(identifier, "state", (), *limits)]
    if kind in ("select", "input_select"):
        options = attributes.get("options") or []
        if not 0 < len(options) <= MAX_OPTIONS:
            return []
        return [Field(identifier, "state", (STATE_UNAVAILABLE, *options))]
    if kind not in STATES:
        return []
    fields = [Field(identifier, "state", tuple(STATES[kind]))]
    if kind == "light" and "brightness" in description["actions"]:
        fields.append(Field(identifier, "value", (), 1, 100, 1))
    if kind == "climate":
        low, high = attributes.get("min_temp", 7), attributes.get("max_temp", 35)
        step = attributes.get("target_temp_step") or 0.5
        if high <= low:
            return []
        fields.append(Field(identifier, "value", (), low, high, step))
        fahrenheit = description["unit"] == UnitOfTemperature.FAHRENHEIT
        limits = (14, 122, 0.1) if fahrenheit else (-10, 50, 0.1)
        fields.append(Field(identifier, "current", (), *limits))
    return fields


def create(hass: HomeAssistant, functions: Mapping[str, Function]) -> list[Field]:
    """Return the layout for these functions; those that do not fit are left out."""
    layout: list[Field] = []
    used = 1
    for identifier, function in functions.items():
        if (description := describe(hass, identifier, function)) is None:
            continue
        state = hass.states.get(function["entity_id"])
        assert state is not None
        if (
            is_sensitive(hass, function["entity_id"])
            or state.attributes.get("device_class") in SENSITIVE_SENSORS
        ):
            continue
        fields = _fields(identifier, description, state.attributes)
        size = math.prod(field.size for field in fields)
        if used * size <= CAPACITY:
            layout += fields
            used *= size
    return layout


def pack(
    hass: HomeAssistant, functions: Mapping[str, Function], layout: list[Field]
) -> bytes:
    """Return the current states."""
    descriptions: dict[str, dict[str, Any]] = {}
    number = 0
    for field in layout:
        if field.function not in descriptions:
            descriptions[field.function] = (
                describe(hass, field.function, functions[field.function]) or {}
            )
        value = descriptions[field.function].get(field.key)
        number = number * field.size + field.encode(value)
    return number.to_bytes(LAYOUT_BYTES)
