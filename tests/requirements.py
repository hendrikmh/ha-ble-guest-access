"""Print the requirements of the Bluetooth integrations that the tests import.

They are not installed with Home Assistant itself and differ per release.
"""

import json
from pathlib import Path

import homeassistant

components = Path(homeassistant.__file__).parent / "components"
found = set()
todo = ["bluetooth_adapters"]
seen = set()
while todo:
    if (name := todo.pop()) in seen:
        continue
    seen.add(name)
    manifest = json.loads((components / name / "manifest.json").read_text())
    found.update(manifest.get("requirements", []))
    todo += manifest.get("dependencies", [])
print("\n".join(sorted(found)))
