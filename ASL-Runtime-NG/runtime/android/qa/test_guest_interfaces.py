"""Offline ARM64 check for the installed dev.asl.ng.acceptance APK.

Run with adb, clang and ld.lld on PATH. The default sysroot and Alpine loader
are local build inputs under ASL2/.stage. No guest installation is modified.
"""
import argparse
import base64
from pathlib import Path, PurePosixPath
import re
import shlex
import subprocess
import tempfile


PACKAGE = "dev.asl.ng.acceptance"
SOURCE = Path(__file__).with_name("guest_interfaces_test.c")
STAGE = SOURCE.resolve().parents[4] / "ASL2" / ".stage"


def guest(command, *, data=None, check=True):
    return subprocess.run(
        ["adb", "shell", "-T", "run-as", PACKAGE, "sh", "-c", shlex.quote(command)],
        input=data, check=check, stdout=subprocess.PIPE, timeout=30,
    )


def build(directory, sysroot, musl):
    common = [
        "clang", "--target=aarch64-linux-gnu", "-fuse-ld=lld", f"--sysroot={sysroot}",
        "-isystem", sysroot / "usr/include/aarch64-linux-gnu", "-fPIE", "-pie",
        "-O2", "-s", "-nostdlib", "-Wl,-z,max-page-size=16384", "-Wl,-z,now",
        "-Wl,-e,ng_test_start", "-DNG_TEST_ENTRY", SOURCE,
    ]
    glibc = sysroot / "usr/lib/aarch64-linux-gnu/libc.so.6"
    subprocess.run([*common, glibc, "-o", directory / "probe-glibc"], check=True)
    subprocess.run([*common, musl, "-Wl,--dynamic-linker=/lib/ld-musl-aarch64.so.1",
                    "-o", directory / "probe-musl"], check=True)


def check_loader(distro, base, lib, scratch, interfaces):
    if distro == "alpine-musl":
        loader = f"{scratch}/ld-musl-aarch64.so.1"
        paths, probe = scratch, "probe-musl"
    else:
        usr = f"{base}/files/{distro}/usr"
        loader = f"{usr}/lib/ld-linux-aarch64.so.1"
        paths = f"{usr}/lib/aarch64-linux-gnu:{usr}/lib64:{usr}/lib"
        probe = "probe-glibc"
    command = f"{lib}/libddexec.so {loader} {loader} --library-path {paths}"
    preload = f"--preload {interfaces}"
    program = f"{scratch}/{probe}"
    result = guest(f"{command} {preload} {program}", check=False)
    if result.returncode or b"interfaces: 300 rounds" not in result.stdout:
        raise RuntimeError(f"{distro} probe failed: {result}")
    print(distro, result.stdout.decode().strip())
    baseline = guest(f"{command} {program} --status").stdout.strip()
    if not re.fullmatch(rb"if_nameindex=(0|1|13|105) getifaddrs=(0|1|13|105)", baseline):
        raise RuntimeError(f"{distro} unexpected native result: {baseline}")
    for flag in ("NG_NETLINK_MODE", "NG_TUN_ENDPOINT"):
        attempt = guest(f"{flag}=qa-disabled {command} {preload} {program} --status")
        if attempt.stdout.strip() != baseline:
            raise RuntimeError(f"{distro} {flag} differs from native enumeration: {attempt}")
    print("  Both isolation flags preserve native", baseline.decode())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sysroot", type=Path, default=STAGE / "ng-link-build/sysroot")
    parser.add_argument("--musl", type=Path, default=STAGE / "ld-musl-aarch64.so.1")
    parser.add_argument("--interfaces", type=Path, help="Test this temporary library instead of the APK copy")
    args = parser.parse_args()
    apk = subprocess.check_output(["adb", "shell", "pm", "path", PACKAGE], text=True)
    package = next(line[8:] for line in apk.splitlines() if line.endswith("/base.apk"))
    lib = PurePosixPath(package).parent / "lib/arm64"
    base = guest("pwd").stdout.decode().strip()
    scratch = f"{base}/cache/ifcheck-only"
    interfaces = f"{scratch if args.interfaces else lib}/libnginterfaces.so"
    with tempfile.TemporaryDirectory() as temp:
        directory = Path(temp)
        build(directory, args.sysroot.resolve(), args.musl.resolve())
        files = {"probe-glibc": directory / "probe-glibc", "probe-musl": directory / "probe-musl",
                 "ld-musl-aarch64.so.1": args.musl}
        if args.interfaces:
            files["libnginterfaces.so"] = args.interfaces
        guest(f"mkdir -m 700 {scratch}")
        try:
            for name, source in files.items():
                # Stream over stdin so large loaders never enter a command line.
                guest(f"base64 -d > {scratch}/{name} && chmod 700 {scratch}/{name}",
                      data=base64.b64encode(source.read_bytes()))
            print(guest(f"sha256sum {interfaces}").stdout.decode().strip())
            for distro in ("ubuntu-root-51", "ng-debian", "ng-fedora", "alpine-musl"):
                check_loader(distro, base, lib, scratch, interfaces)
        finally:
            paths = " ".join(f"{scratch}/{name}" for name in files)
            guest(f"rm -f {paths} && rmdir {scratch}")


if __name__ == "__main__":
    main()
