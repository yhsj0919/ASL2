"""Track real consumers of the ASL PipeWire source, excluding its keepalive."""
import json
import subprocess
import time

while True:
    requested = set()
    try:
        data = json.loads(subprocess.check_output(["pw-dump"], timeout=1))
        nodes = {
            item["id"]: item.get("info", {}).get("props", {})
            for item in data if item["type"] == "PipeWire:Interface:Node"
        }
        # A single snapshot lets the host release one lens before opening the
        # other. Use the serial because a node id may be reused after rotation.
        cameras = {key: str(value["object.serial"]) for key, value in nodes.items()
                   if value.get("node.name") in ("asl_camera_Front", "asl_camera_Back")
                   and "object.serial" in value}
        for item in data:
            if item["type"] != "PipeWire:Interface:Link":
                continue
            link = item.get("info", {})
            target = nodes.get(link.get("input-node-id"))
            if (link.get("output-node-id") in cameras and target is not None
                    and link.get("state") == "active"
                    and target.get("node.name") != "asl_camera_keepalive"):
                requested.add(cameras[link["output-node-id"]])
    except (OSError, subprocess.SubprocessError, ValueError):
        pass
    print("ASL_CAMERA_DEMAND=" + ",".join(sorted(requested)), flush=True)
    time.sleep(0.35)
