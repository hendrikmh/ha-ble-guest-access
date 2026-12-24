"""Who may do what: clients, profiles, invitations and expiry.

Clients and profiles are config subentries, so Home Assistant stores them and
shows them on the integration page. Deleting a client revokes it.
"""

from __future__ import annotations

import base64
from collections.abc import Mapping
from datetime import datetime, timedelta
import hashlib
import hmac
import secrets
from typing import Any

from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey

from homeassistant.config_entries import ConfigEntry, ConfigSubentry
from homeassistant.util import dt as dt_util

from .const import (
    CONF_FUNCTIONS,
    CONF_PRIVATE_KEY,
    SUBENTRY_CLIENT,
    SUBENTRY_PROFILE,
)
from .functions import Function, merge

INVITATION_LIFETIME = timedelta(hours=24)
INVITATION_PREFIX = "BLEGUEST1:"

EXPIRY_NEVER = "never"
EXPIRY_HOURS = "hours"
EXPIRY_DAYS = "days"
EXPIRY_UNTIL = "until"
EXPIRY_MODES = [EXPIRY_NEVER, EXPIRY_HOURS, EXPIRY_DAYS, EXPIRY_UNTIL]

STATUS_ACTIVE = "active"
STATUS_EXPIRED = "expired"
STATUS_INVITATION_EXPIRED = "invitation_expired"
STATUS_INVITED = "invited"
STATUS_PAUSED = "paused"
# After a restored backup, until the owner confirms the clients.
STATUS_UNCONFIRMED = "unconfirmed"
STATUSES = [
    STATUS_ACTIVE,
    STATUS_EXPIRED,
    STATUS_INVITATION_EXPIRED,
    STATUS_INVITED,
    STATUS_PAUSED,
    STATUS_UNCONFIRMED,
]


def house_key(entry: ConfigEntry) -> X25519PrivateKey:
    """Return the private key that identifies this house."""
    return X25519PrivateKey.from_private_bytes(
        bytes.fromhex(entry.data[CONF_PRIVATE_KEY])
    )


def create_invitation(entry: ConfigEntry) -> tuple[str, dict[str, Any]]:
    """Return the QR code text and the client data that accepts it once.

    Applying the data also removes a key that was enrolled before.
    """
    secret = secrets.token_bytes(16)
    public_key = house_key(entry).public_key().public_bytes_raw()
    text = INVITATION_PREFIX + base64.urlsafe_b64encode(public_key + secret).decode()
    return text, {
        "invitation_hash": hashlib.sha256(secret).hexdigest(),
        "invitation_expires_at": (dt_util.utcnow() + INVITATION_LIFETIME).isoformat(),
        "public_key": None,
        "enrolled_at": None,
        "expires_at": None,
    }


def expiry_from(data: Mapping[str, Any], start: datetime) -> str | None:
    """Return when access ends if hours and days count from start."""
    mode = data["expiry_mode"]
    if mode == EXPIRY_HOURS:
        return (start + timedelta(hours=data["expiry_amount"])).isoformat()
    if mode == EXPIRY_DAYS:
        return (start + timedelta(days=data["expiry_amount"])).isoformat()
    if mode == EXPIRY_UNTIL:
        return data["expiry_until"]
    return None


def expires_at(client: ConfigSubentry) -> datetime | None:
    """Return when the client's access ends, if that is known already."""
    data = client.data
    value = data["expires_at"]
    if value is None and data["expiry_mode"] == EXPIRY_UNTIL:
        value = data["expiry_until"]
    return dt_util.parse_datetime(value, raise_on_error=True) if value else None


def status(client: ConfigSubentry) -> str:
    """Return the client's current status. Only active clients have access."""
    now = dt_util.utcnow()
    data = client.data
    if data["paused"]:
        return STATUS_PAUSED
    if (end := expires_at(client)) is not None and end <= now:
        return STATUS_EXPIRED
    if data["public_key"]:
        return STATUS_ACTIVE
    invitation_end = dt_util.parse_datetime(
        data["invitation_expires_at"], raise_on_error=True
    )
    return STATUS_INVITED if now < invitation_end else STATUS_INVITATION_EXPIRED


def find_by_key(entry: ConfigEntry, public_key: bytes) -> ConfigSubentry | None:
    """Return the client that enrolled with this key."""
    key = public_key.hex()
    for client in entry.get_subentries_of_type(SUBENTRY_CLIENT):
        if client.data["public_key"] == key:
            return client
    return None


def find_by_invitation(entry: ConfigEntry, secret: bytes) -> ConfigSubentry | None:
    """Return the client whose open invitation has this secret."""
    digest = hashlib.sha256(secret).hexdigest()
    for client in entry.get_subentries_of_type(SUBENTRY_CLIENT):
        expected = client.data["invitation_hash"]
        if (
            expected is not None
            and hmac.compare_digest(expected, digest)
            and status(client) == STATUS_INVITED
        ):
            return client
    return None


def enrolled_data(
    client: ConfigSubentry, public_key: bytes, device: str
) -> dict[str, Any]:
    """Return the client data after enrolling a key, which voids the invitation."""
    now = dt_util.utcnow()
    return {
        **client.data,
        "public_key": public_key.hex(),
        "device": device,
        "invitation_hash": None,
        "enrolled_at": now.isoformat(),
        "expires_at": expiry_from(client.data, now),
    }


def allowed_functions(
    entry: ConfigEntry, client: ConfigSubentry
) -> dict[str, Function]:
    """Return the shared functions plus those of the client's profile."""
    functions = list(entry.options.get(CONF_FUNCTIONS, []))
    profile = entry.subentries.get(client.data["profile"] or "")
    # A deleted profile leaves its clients with the shared functions only.
    if profile is not None and profile.subentry_type == SUBENTRY_PROFILE:
        functions += profile.data[CONF_FUNCTIONS]
    return merge(functions)
