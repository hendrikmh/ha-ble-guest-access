"""Notice when an old state of the clients comes back, such as from a backup.

A backup may hold clients that have been revoked since. So this keeps a digest
of the current access settings in a file that Home Assistant leaves out of its
backups, and that it removes when it restores one. If the file does not match,
all clients stay blocked until the owner confirms them.

A copy of the whole system, such as a snapshot of a virtual machine, holds both
the clients and the file. Nothing on that system can tell that it is old.
"""

from __future__ import annotations

import asyncio
from contextlib import suppress
import hashlib
import json
from pathlib import Path

from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant
from homeassistant.helpers import issue_registry as ir
from homeassistant.util.file import write_utf8_file_atomic

from .const import CONF_RESTORE_CHECK, DOMAIN, SUBENTRY_CLIENT

ISSUE_RESTORED = "restored"
# Home Assistant excludes *.log in this folder from all its kinds of backups.
FILE_NAME = f"{DOMAIN}_restore_check.log"


class RestoreCheck:
    """Remember the access settings outside of backups."""

    def __init__(self, hass: HomeAssistant, entry: ConfigEntry) -> None:
        """Initialize the check."""
        self._hass = hass
        self._entry = entry
        self._path = Path(hass.config.path(FILE_NAME))
        self._lock = asyncio.Lock()
        # Until the check is done, nobody has access.
        self.blocked = True

    async def async_check(self) -> None:
        """Compare the settings with the file and block everyone if they differ."""
        if self._entry.data.get(CONF_RESTORE_CHECK):
            saved = await self._hass.async_add_executor_job(self._read)
            self.blocked = saved != self._digest()
        else:
            # The first start of this integration, or of a version with this check.
            self.blocked = False
            await self.async_save()
            self._hass.config_entries.async_update_entry(
                self._entry, data={**self._entry.data, CONF_RESTORE_CHECK: True}
            )
        if self.blocked:
            self._create_issue()
        else:
            ir.async_delete_issue(self._hass, DOMAIN, ISSUE_RESTORED)

    async def async_save(self) -> None:
        """Remember the current settings, unless they wait for confirmation."""
        if self.blocked:
            # Show the current list of clients.
            self._create_issue()
            return
        async with self._lock:
            await self._hass.async_add_executor_job(
                write_utf8_file_atomic, str(self._path), self._digest() + "\n"
            )

    async def async_confirm(self) -> None:
        """Accept the settings as they are now."""
        self.blocked = False
        await self.async_save()

    def _read(self) -> str | None:
        with suppress(OSError, UnicodeDecodeError):
            return self._path.read_text(encoding="utf-8").strip()
        return None

    def _digest(self) -> str:
        """Return a digest of everything that decides who may do what."""
        settings = {
            "options": dict(self._entry.options),
            "subentries": {
                subentry_id: dict(subentry.data)
                for subentry_id, subentry in self._entry.subentries.items()
            },
        }
        data = json.dumps(settings, sort_keys=True)
        return hashlib.sha256(data.encode()).hexdigest()

    def _create_issue(self) -> None:
        clients = self._entry.get_subentries_of_type(SUBENTRY_CLIENT)
        ir.async_create_issue(
            self._hass,
            DOMAIN,
            ISSUE_RESTORED,
            data={"entry_id": self._entry.entry_id},
            is_fixable=True,
            severity=ir.IssueSeverity.ERROR,
            translation_key=ISSUE_RESTORED,
            translation_placeholders={
                "clients": "\n".join(f"- {client.title}" for client in clients) or "-"
            },
        )
