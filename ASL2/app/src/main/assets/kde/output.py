import json
import os
from pathlib import Path

path = Path(os.environ.get("XDG_CONFIG_HOME", Path.home() / ".config")) / "kwinoutputconfig.json"
scale = float(os.environ["DROIDDECK_NESTED_SCALE"])
try:
    config = json.loads(path.read_text())
except FileNotFoundError:
    config = [
        {"name": "outputs", "data": [{"connectorName": "WL-0", "scale": scale}]},
        {"name": "setups", "data": [{"lidClosed": False, "outputs": [
            {"outputIndex": 0, "enabled": True, "position": {"x": 0, "y": 0}, "priority": 0}
        ]}]},
    ]
changed = not path.exists()
second = os.environ.get("ASL_KDE_SECOND_SCALE")
for group in config:
    if group["name"] == "outputs":
        if second and not any(o.get("connectorName") == "WL-1" for o in group["data"]):
            group["data"].append({"connectorName": "WL-1"})
            changed = True
        for output in group["data"]:
            if second and output.get("connectorName") == "WL-1":
                changed |= output.get("scale") != float(second)
                output["scale"] = float(second)
            if output.get("connectorName") == "WL-0":
                changed |= output.get("scale") != scale
                output["scale"] = scale
if not changed:
    raise SystemExit(0)
path.parent.mkdir(parents=True, exist_ok=True)
pending = path.with_suffix(".asl-new")
pending.write_text(json.dumps(config, indent=4) + "\n")
pending.replace(path)
