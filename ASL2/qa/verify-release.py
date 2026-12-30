"""Compare shipped runtime files, including stripped ELF files, with the tested APK."""
import hashlib
from pathlib import Path
from zipfile import ZipFile

root = Path(__file__).resolve().parents[1] / "app/build/outputs/apk"
required = {"libngsession.so", "libng-hook.so", "libng-scoped.so", "libng-musl.so",
            "libng-sysv.so", "libdroiddeckwayland.so"}


def inventory(path):
    files = {}
    with ZipFile(path) as apk:
        for item in apk.infolist():
            # ART 基线配置绑定各构建的 DEX 校验值，验收包含额外测试类。
            if item.filename in {"assets/dexopt/baseline.prof", "assets/dexopt/baseline.profm"}:
                continue
            if item.is_dir() or not item.filename.startswith(("lib/", "assets/")):
                continue
            if item.filename in files:
                raise ValueError(item.filename)
            with apk.open(item) as stream:
                files[item.filename] = hashlib.file_digest(stream, "sha256").hexdigest()
    return files


release = inventory(root / "release/ASL2-release.apk")
tested = inventory(root / "debug/app-debug.apk")
missing = required - {Path(name).name for name in release if name.startswith("lib/arm64-v8a/")}
missing |= {"assets/asl-components/g2-mesa.bundle", "assets/asl-components/xwayland.sha256",
            "assets/xwayland-24.1.15.bundle"} - release.keys()
# 反向检查，避免新增的运行库只进入验收包。NPU 探针仅用于设备测试。
missing |= {name for name in tested.keys() - release.keys()
            if name.startswith("lib/") and name != "lib/arm64-v8a/libng_npu_probe.so"}
changes = [name for name in release if release[name] != tested.get(name)]
for name in sorted(release):
    if Path(name).name in required or "xwayland" in name.lower() or "g2-mesa" in name:
        print(name, release[name])
print("Compared", len(release), "files. QA only:", sorted(tested.keys() - release.keys()))
if missing or changes:
    raise SystemExit(f"Missing {sorted(missing)}, differing {changes}")
