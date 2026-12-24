"""Settings: shared functions, profiles and clients."""

from __future__ import annotations

from types import MappingProxyType
from typing import Any

from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey
import probatio

from homeassistant.config_entries import (
    ConfigEntry,
    ConfigFlow,
    ConfigFlowResult,
    ConfigSubentry,
    ConfigSubentryFlow,
    OptionsFlow,
    SubentryFlowResult,
)
from homeassistant.core import HomeAssistant, callback, split_entity_id
from homeassistant.helpers.selector import (
    BooleanSelector,
    DateTimeSelector,
    EntitySelector,
    EntitySelectorConfig,
    NumberSelector,
    NumberSelectorConfig,
    NumberSelectorMode,
    QrCodeSelector,
    QrCodeSelectorConfig,
    QrErrorCorrectionLevel,
    SelectOptionDict,
    SelectSelector,
    SelectSelectorConfig,
    SelectSelectorMode,
    TextSelector,
)
from homeassistant.util import dt as dt_util

from . import access
from .const import (
    CONF_BROADCAST,
    CONF_FUNCTIONS,
    CONF_PRIVATE_KEY,
    DOMAIN,
    SUBENTRY_CLIENT,
    SUBENTRY_PROFILE,
)
from .functions import ACTIONS, Function, is_sensitive

CONF_ENTITIES = "entities"
ENTITIES_SELECTOR = EntitySelector(
    EntitySelectorConfig(domain=list(ACTIONS), multiple=True)
)
TEMPERATURE_SELECTOR = NumberSelector(
    NumberSelectorConfig(min=5, max=35, step=0.5, mode=NumberSelectorMode.BOX)
)


class GuestAccessConfigFlow(ConfigFlow, domain=DOMAIN):
    """Create the single entry together with the key of this house."""

    VERSION = 1

    async def async_step_user(
        self, user_input: dict[str, Any] | None = None
    ) -> ConfigFlowResult:
        """Confirm the setup."""
        if user_input is None:
            return self.async_show_form(step_id="user")
        key = X25519PrivateKey.generate().private_bytes_raw().hex()
        return self.async_create_entry(
            title="BLE Guest Access",
            data={CONF_PRIVATE_KEY: key},
            options={CONF_FUNCTIONS: []},
        )

    @staticmethod
    @callback
    def async_get_options_flow(config_entry: ConfigEntry) -> OptionsFlow:
        """Return the flow for the shared functions."""
        return SharedFunctionsFlow()

    @classmethod
    @callback
    def async_get_supported_subentry_types(
        cls, config_entry: ConfigEntry
    ) -> dict[str, type[ConfigSubentryFlow]]:
        """Return the flows for profiles and clients."""
        return {SUBENTRY_PROFILE: ProfileFlow, SUBENTRY_CLIENT: ClientFlow}


class FunctionsMixin:
    """Ask for the allowed actions of one entity after the other."""

    hass: HomeAssistant

    def _start(self, entity_ids: list[str], known: list[Function]) -> None:
        self._known = {function["entity_id"]: function for function in known}
        self._remaining = list(dict.fromkeys(entity_ids))
        self._total = len(self._remaining)
        self._functions: list[Function] = []

    async def async_step_function(
        self, user_input: dict[str, Any] | None = None
    ) -> Any:
        """Choose what clients may do with the next entity."""
        errors: dict[str, str] = {}
        if user_input is not None:
            entity_id = self._remaining[0]
            low, high = user_input.get("min"), user_input.get("max")
            if is_sensitive(self.hass, entity_id) and not user_input["confirm"]:
                errors["confirm"] = "not_confirmed"
            elif low is not None and high is not None and low > high:
                errors["max"] = "max_below_min"
            else:
                function: Function = {
                    "entity_id": entity_id,
                    "actions": user_input.get("actions", []),
                }
                if low is not None:
                    function["min"] = low
                if high is not None:
                    function["max"] = high
                self._functions.append(function)
                self._remaining.pop(0)
                user_input = None

        # Entities without actions can only show their state: nothing to ask.
        while self._remaining and not self._needs_form(self._remaining[0]):
            self._functions.append(
                {"entity_id": self._remaining.pop(0), "actions": []}
            )
        if not self._remaining:
            return await self._finish()

        entity_id = self._remaining[0]
        state = self.hass.states.get(entity_id)
        return self.async_show_form(  # type: ignore[attr-defined]
            step_id="function",
            data_schema=self._function_schema(entity_id, user_input),
            errors=errors,
            description_placeholders={
                "name": state.name if state else entity_id,
                "entity_id": entity_id,
                "number": str(self._total - len(self._remaining) + 1),
                "total": str(self._total),
            },
        )

    def _needs_form(self, entity_id: str) -> bool:
        return bool(ACTIONS[split_entity_id(entity_id)[0]]) or is_sensitive(
            self.hass, entity_id
        )

    def _function_schema(
        self, entity_id: str, user_input: dict[str, Any] | None
    ) -> probatio.Schema:
        actions = list(ACTIONS[split_entity_id(entity_id)[0]])
        sensitive = is_sensitive(self.hass, entity_id)
        known = user_input or self._known.get(entity_id)
        if known is None:
            known = {"actions": [] if sensitive else actions}
        schema: dict[Any, Any] = {}
        if actions:
            schema[
                probatio.Optional("actions", default=known.get("actions", []))
            ] = SelectSelector(
                SelectSelectorConfig(
                    options=actions,
                    multiple=True,
                    mode=SelectSelectorMode.LIST,
                    translation_key="action",
                )
            )
        if "temperature" in actions:
            for key in ("min", "max"):
                schema[
                    probatio.Optional(
                        key, description={"suggested_value": known.get(key)}
                    )
                ] = TEMPERATURE_SELECTOR
        if sensitive:
            schema[probatio.Required("confirm", default=False)] = BooleanSelector()
        return probatio.Schema(schema)

    async def _finish(self) -> Any:
        raise NotImplementedError


class SharedFunctionsFlow(FunctionsMixin, OptionsFlow):
    """Edit the functions that every client may use, and the broadcast."""

    _broadcast: bool

    async def async_step_init(
        self, user_input: dict[str, Any] | None = None
    ) -> ConfigFlowResult:
        """Choose the entities."""
        known = self.config_entry.options.get(CONF_FUNCTIONS, [])
        if user_input is not None:
            self._broadcast = user_input[CONF_BROADCAST]
            self._start(user_input[CONF_ENTITIES], known)
            return await self.async_step_function()
        broadcast = self.config_entry.options.get(CONF_BROADCAST, False)
        return self.async_show_form(
            step_id="init",
            data_schema=probatio.Schema(
                _entities_field(known)
                | {
                    probatio.Required(
                        CONF_BROADCAST, default=broadcast
                    ): BooleanSelector()
                }
            ),
        )

    async def _finish(self) -> ConfigFlowResult:
        return self.async_create_entry(
            data={CONF_FUNCTIONS: self._functions, CONF_BROADCAST: self._broadcast}
        )


class ProfileFlow(FunctionsMixin, ConfigSubentryFlow):
    """Create or edit a profile."""

    _name: str

    async def async_step_user(
        self, user_input: dict[str, Any] | None = None
    ) -> SubentryFlowResult:
        """Choose the name and the entities of a new profile."""
        profiles = _profile_options(self._get_entry())
        if user_input is not None:
            source = self._get_entry().subentries.get(user_input.get("copy_from", ""))
            known = source.data[CONF_FUNCTIONS] if source else []
            self._name = user_input["name"]
            self._start(
                [function["entity_id"] for function in known]
                + user_input[CONF_ENTITIES],
                known,
            )
            return await self.async_step_function()
        schema: dict[Any, Any] = {probatio.Required("name"): TextSelector()}
        if profiles:
            schema[probatio.Optional("copy_from")] = _dropdown(profiles)
        return self.async_show_form(
            step_id="user", data_schema=probatio.Schema(schema | _entities_field([]))
        )

    async def async_step_reconfigure(
        self, user_input: dict[str, Any] | None = None
    ) -> SubentryFlowResult:
        """Edit the name and the entities."""
        profile = self._get_reconfigure_subentry()
        known = profile.data[CONF_FUNCTIONS]
        if user_input is not None:
            self._name = user_input["name"]
            self._start(user_input[CONF_ENTITIES], known)
            return await self.async_step_function()
        return self.async_show_form(
            step_id="reconfigure",
            data_schema=probatio.Schema(
                {probatio.Required("name", default=profile.title): TextSelector()}
                | _entities_field(known)
            ),
        )

    async def _finish(self) -> SubentryFlowResult:
        data = {CONF_FUNCTIONS: self._functions}
        if self.source == "user":
            return self.async_create_entry(title=self._name, data=data)
        return self.async_update_and_abort(
            self._get_entry(),
            self._get_reconfigure_subentry(),
            title=self._name,
            data=data,
        )


class ClientFlow(ConfigSubentryFlow):
    """Invite or edit a client."""

    _invitation: str

    async def async_step_user(
        self, user_input: dict[str, Any] | None = None
    ) -> SubentryFlowResult:
        """Create a client and invite it."""
        errors: dict[str, str] = {}
        if user_input is not None:
            settings, errors = _client_settings(user_input)
            if not errors:
                entry = self._get_entry()
                self._invitation, invitation = access.create_invitation(entry)
                # Added here and not when the flow ends, because the invitation
                # must work while the QR code is on the screen.
                self.hass.config_entries.async_add_subentry(
                    entry,
                    ConfigSubentry(
                        data=MappingProxyType(
                            {**settings, "paused": False, "device": ""} | invitation
                        ),
                        subentry_type=SUBENTRY_CLIENT,
                        title=user_input["name"],
                        unique_id=None,
                    ),
                )
                return await self.async_step_invitation()
        return self.async_show_form(
            step_id="user",
            data_schema=self._client_schema(user_input or {}),
            errors=errors,
        )

    async def async_step_reconfigure(
        self, user_input: dict[str, Any] | None = None
    ) -> SubentryFlowResult:
        """Choose what to change."""
        return self.async_show_menu(
            step_id="reconfigure", menu_options=["edit", "new_invitation"]
        )

    async def async_step_edit(
        self, user_input: dict[str, Any] | None = None
    ) -> SubentryFlowResult:
        """Edit the client; its key stays valid."""
        client = self._get_reconfigure_subentry()
        errors: dict[str, str] = {}
        if user_input is not None:
            settings, errors = _client_settings(user_input)
            if not errors:
                data = {**client.data, **settings, "paused": user_input["paused"]}
                renewed = any(
                    client.data[key] != data[key]
                    for key in ("expiry_mode", "expiry_amount", "expiry_until")
                )
                if data["enrolled_at"] and (
                    renewed or access.status(client) == access.STATUS_EXPIRED
                ):
                    data["expires_at"] = access.expiry_from(data, dt_util.utcnow())
                return self.async_update_and_abort(
                    self._get_entry(), client, title=user_input["name"], data=data
                )
        current = user_input or {**client.data, "name": client.title}
        return self.async_show_form(
            step_id="edit",
            data_schema=self._client_schema(current).extend(
                {
                    probatio.Required(
                        "paused", default=current["paused"]
                    ): BooleanSelector()
                }
            ),
            errors=errors,
        )

    async def async_step_new_invitation(
        self, user_input: dict[str, Any] | None = None
    ) -> SubentryFlowResult:
        """Replace the key of the client."""
        if user_input is None:
            return self.async_show_form(step_id="new_invitation")
        entry, client = self._get_entry(), self._get_reconfigure_subentry()
        self._invitation, invitation = access.create_invitation(entry)
        self.hass.config_entries.async_update_subentry(
            entry, client, data={**client.data, **invitation}
        )
        return await self.async_step_invitation()

    async def async_step_invitation(
        self, user_input: dict[str, Any] | None = None
    ) -> SubentryFlowResult:
        """Show the QR code. It is not stored and cannot be shown again."""
        if user_input is not None:
            return self.async_abort(reason="invited")
        return self.async_show_form(
            step_id="invitation",
            data_schema=probatio.Schema(
                {
                    probatio.Optional("qr_code"): QrCodeSelector(
                        QrCodeSelectorConfig(
                            data=self._invitation,
                            scale=6,
                            error_correction_level=QrErrorCorrectionLevel.MEDIUM,
                        )
                    )
                }
            ),
        )

    def _client_schema(self, current: dict[str, Any]) -> probatio.Schema:
        def suggested(key: str) -> dict[str, Any]:
            return {"suggested_value": current.get(key)}

        return probatio.Schema(
            {
                probatio.Required(
                    "name", description=suggested("name")
                ): TextSelector(),
                probatio.Optional(
                    "profile", description=suggested("profile")
                ): _dropdown(_profile_options(self._get_entry())),
                probatio.Required(
                    "expiry_mode",
                    default=current.get("expiry_mode", access.EXPIRY_DAYS),
                ): SelectSelector(
                    SelectSelectorConfig(
                        options=access.EXPIRY_MODES,
                        mode=SelectSelectorMode.DROPDOWN,
                        translation_key="expiry_mode",
                    )
                ),
                probatio.Optional(
                    "expiry_amount", description=suggested("expiry_amount")
                ): NumberSelector(
                    NumberSelectorConfig(
                        min=1, max=1000, step=1, mode=NumberSelectorMode.BOX
                    )
                ),
                probatio.Optional(
                    "expiry_until",
                    description={
                        "suggested_value": _local_time(current.get("expiry_until"))
                    },
                ): DateTimeSelector(),
            }
        )


def _entities_field(functions: list[Function]) -> dict[Any, Any]:
    selected = [function["entity_id"] for function in functions]
    return {probatio.Optional(CONF_ENTITIES, default=selected): ENTITIES_SELECTOR}


def _profile_options(entry: ConfigEntry) -> list[SelectOptionDict]:
    return [
        SelectOptionDict(value=profile.subentry_id, label=profile.title)
        for profile in entry.get_subentries_of_type(SUBENTRY_PROFILE)
    ]


def _dropdown(options: list[SelectOptionDict]) -> SelectSelector:
    return SelectSelector(
        SelectSelectorConfig(options=options, mode=SelectSelectorMode.DROPDOWN)
    )


def _local_time(value: str | None) -> str | None:
    """Convert a stored or entered time to what the date picker expects."""
    if value is None or (parsed := dt_util.parse_datetime(value)) is None:
        return None
    return dt_util.as_local(parsed).strftime("%Y-%m-%d %H:%M:%S")


def _client_settings(
    user_input: dict[str, Any],
) -> tuple[dict[str, Any], dict[str, str]]:
    """Return the settings to store, and errors if they are incomplete."""
    mode = user_input["expiry_mode"]
    settings: dict[str, Any] = {
        "profile": user_input.get("profile"),
        "expiry_mode": mode,
        "expiry_amount": None,
        "expiry_until": None,
    }
    if mode in (access.EXPIRY_HOURS, access.EXPIRY_DAYS):
        if user_input.get("expiry_amount") is None:
            return settings, {"expiry_amount": "amount_required"}
        settings["expiry_amount"] = int(user_input["expiry_amount"])
    if mode == access.EXPIRY_UNTIL:
        until = dt_util.parse_datetime(user_input.get("expiry_until") or "")
        if until is None:
            return settings, {"expiry_until": "until_required"}
        until = dt_util.as_utc(until)
        if until <= dt_util.utcnow():
            return settings, {"expiry_until": "until_in_past"}
        settings["expiry_until"] = until.isoformat()
    return settings, {}
