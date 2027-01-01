"""Compare shipped runtime files, including stripped ELF files, with the tested APK."""
import hashlib
import json
import runpy
from pathlib import Path
from zipfile import ZipFile

root = Path(__file__).resolve().parents[1] / "app/build/outputs/apk"
turnip = runpy.run_path(str(Path(__file__).resolve().parents[2] / "ASL-Drivers/turnip/verify-apk.py"))
venus = runpy.run_path(str(Path(__file__).resolve().parents[2] / "ASL-Drivers/venus/prepare-venus.py"))
turnip_qa = {"assets/" + name for name in turnip["QA_FILES"]}
required = {"libngsession.so", "libng-hook.so", "libng-scoped.so", "libng-musl.so",
            "libng-sysv.so", "libdroiddeckwayland.so", "libddexec.so", "libngbackup.so",
            "libngcamera.so", "libnggbm.so", "libnginterfaces.so", "libngisolation.so",
            "libngrendernode.so", "libngtun.so", "libaslcodec.so", "libvulkan_manet.so",
            "libvulkan_freedreno.so"}


def version(variant, package):
    data = json.loads((root / variant / "output-metadata.json").read_bytes())
    if data["applicationId"] != package or data["variantName"] != variant:
        raise SystemExit(f"Unexpected {variant} package: {data['applicationId']}")
    item, = data["elements"]
    return item["versionCode"], item["versionName"]


def qa_only(name):
    return (name in {"lib/arm64-v8a/libng_npu_probe.so", "assets/guest-namespace-test"}
            or name in turnip_qa
            or name.startswith(("assets/qa-", "assets/container/")))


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


if version("release", "dev.asl2") != version("debug", "dev.asl.ng.acceptance"):
    raise SystemExit("Release and acceptance versions differ")
# 防止两个变体同时漏装高通组件，或使用相同的诊断视频桥导致摘要对比误过。
turnip["check"](root / "release/ASL2-release.apk", release=True)
turnip["check"](root / "debug/app-debug.apk")
# 两个变体都漏打 Venus 时只比较文件列表无法发现。逐一锁定 ICD、宿主库和共享 Mesa。
expected = venus["checksums"]()
for path in [root / "release/ASL2-release.apk", root / "debug/app-debug.apk"]:
    venus["verify"](venus["from_apk"](path, expected), expected)
    print("Venus", venus["VERSION"], path.name, "verified")
release = inventory(root / "release/ASL2-release.apk")
tested = inventory(root / "debug/app-debug.apk")
missing = required - {Path(name).name for name in release if name.startswith("lib/arm64-v8a/")}
missing |= {"assets/third-party/venus/NOTICE", "assets/asl-components/g2-mesa.bundle", "assets/asl-components/g2.sha256",
            "assets/kde/browser-entry.py", "assets/ng-video/libng-devices.so.1",
            "assets/libng-gtk-session-theme.so", "assets/asl-components/xwayland.sha256",
            "assets/xwayland-24.1.15.bundle"} - release.keys()
# 入口脚本也能单独漏装。双向检查库与资源，并阻止测试探针误入正式包。
missing |= {name for name in tested.keys() - release.keys() if not qa_only(name)}
leaked = sorted(name for name in release if qa_only(name))
if leaked:
    raise SystemExit(f"QA files in release: {leaked}")
changes = [name for name in release if release[name] != tested.get(name)]
for name in sorted(release):
    if Path(name).name in required or "xwayland" in name.lower() or "g2-mesa" in name:
        print(name, release[name])
print("Compared", len(release), "files. QA only:", sorted(tested.keys() - release.keys()))
if missing or changes:
    raise SystemExit(f"Missing {sorted(missing)}, differing {changes}")
