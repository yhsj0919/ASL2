"""Generate ASL2-update.json from the signed APK and UTF-8 release notes."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess


RELEASE_APK = Path(__file__).resolve().parents[1] / "app/build/outputs/apk/release/ASL2-release.apk"
MAX_BYTES = 65536
# 已发布 dev.asl2 的证书指纹。测试签名同样能通过 verify，但无法覆盖现有安装。
RELEASE_CERTIFICATE = "e6d9ff1163f68ff7e8f385befa76d964af95902a7871e282833552b81640e14c"


def build_tools():
    names = ("aapt2.exe", "apksigner.bat") if os.name == "nt" else ("aapt2", "apksigner")
    for variable in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        sdk = os.getenv(variable)
        if not sdk:
            continue
        versions = (path for path in (Path(sdk) / "build-tools").glob("*")
                    if re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", path.name))
        for version in sorted(versions, key=lambda p: tuple(map(int, p.name.split("."))), reverse=True):
            tools = [version / name for name in names]
            if all(tool.is_file() for tool in tools):
                return tools
    tools = [shutil.which(name) for name in names]
    if not all(tools):
        raise ValueError("Set ANDROID_HOME or put aapt2 and apksigner on PATH")
    return tools


def manifest(apk, notes, expected_version):
    # Gradle 的 output-metadata.json 指向未签名产物，发布信息必须取自实际上传的 APK。
    before = apk.stat()
    aapt2, apksigner = build_tools()
    badging = subprocess.check_output([aapt2, "dump", "badging", apk], encoding="utf-8")
    package = re.search(r"^package: (.*)$", badging, re.MULTILINE)
    fields = dict(re.findall(r"(\w+)='([^']*)'", package[1])) if package else {}
    if fields.get("name") != "dev.asl2" or "application-debuggable" in badging:
        raise ValueError("Expected a non-debuggable dev.asl2 APK")
    version = fields.get("versionName", "")
    if not re.fullmatch(r"(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2}", version):
        raise ValueError(f"Invalid release version: {version!r}")
    if expected_version is not None and expected_version != version:
        raise ValueError(f"Expected version {expected_version}, APK contains {version}")
    code = int(fields.get("versionCode", "0"))
    if code <= 0:
        raise ValueError("Invalid versionCode")
    signing = subprocess.check_output([apksigner, "verify", "--print-certs", apk])
    fingerprints = re.findall(rb"certificate SHA-256 digest: ([0-9a-fA-F]{64})", signing)
    if [value.decode("ascii").lower() for value in fingerprints] != [RELEASE_CERTIFICATE]:
        raise ValueError("Unexpected release certificate")
    with apk.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    after = apk.stat()
    if (before.st_ino, before.st_size, before.st_mtime_ns) != (after.st_ino, after.st_size, after.st_mtime_ns):
        raise ValueError("APK changed during verification")
    data = {
        "schema": 1, "packageName": fields["name"], "versionCode": code,
        "versionName": version, "apk": f"ASL2-{version}-arm64.apk", "sha256": digest,
        "size": after.st_size, "notes": notes.read_text(encoding="utf-8-sig"),
    }
    # 客户端按下载字节数限制清单大小，中文和 JSON 转义都要在编码后统计。
    payload = (json.dumps(data, ensure_ascii=False, allow_nan=False, indent=2) + "\n").encode("utf-8")
    if len(payload) > MAX_BYTES:
        raise ValueError(f"Manifest exceeds {MAX_BYTES} bytes")
    return payload


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--notes", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--version", help="Require this exact versionName in the signed APK")
    args = parser.parse_args()
    try:
        if args.output.resolve() in (RELEASE_APK.resolve(), args.notes.resolve()):
            raise ValueError("Output must not overwrite the APK or notes")
        payload = manifest(RELEASE_APK, args.notes, args.version)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_bytes(payload)
        print(f"{args.output} ({len(payload)} bytes)")
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"Failed to create manifest: {error}\n")


if __name__ == "__main__":
    main()
