"""只在临时目录检查安装、重入和文件冲突。不会启动引擎或修改本机 /usr。"""
import argparse
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("archive", type=Path, help="DockerBundleCheck.kt 产生的本机 tar 文件")
parser.add_argument("--bash", default="bash", help="Bash 路径，Windows 可用 Git Bash")
args = parser.parse_args()
asset = Path(__file__).resolve().parents[1] / "assets/docker/install.sh"
script = asset.read_text(encoding="utf-8")
if script.count("\ncd /usr\n") != 1:
    raise RuntimeError("安装脚本根目录已变化，必须先审查隔离路径")
script = script.replace("\ncd /usr\n", "\ncd ./test-usr\n")
script = script.replace('[ "$(id -u)" = 0 ] || fail USER', 'test -d ./test-usr')
script = script.replace("for socket in /run/docker.sock /var/run/docker.sock /run/asl-docker/daemon.sock",
                        "for socket in ./test-docker.sock")
# Git Bash 不按 ARM64 ELF 确认可执行位，仅在该平台单独检查 tar 元数据。
if os.name == "nt":
    script = script.replace('[ -x "$2" ]', '[ -f "$2" ]')
    import tarfile
    with tarfile.open(args.archive) as archive:
        assert all(member.mode == 0o755 for member in archive if member.name != "SHA256SUMS")


def install(workspace, expected):
    with args.archive.open("rb") as stream:
        process = subprocess.run([args.bash, "--noprofile", "--norc", "-c", script], cwd=workspace,
                                 stdin=stream, stdout=subprocess.PIPE, timeout=120)
    assert process.stdout.decode().strip() == "ASL-INSTALL-" + expected, process
    assert (process.returncode == 0) == (expected == "OK"), process
    assert not list(workspace.glob("test-usr/local/.asl-docker.*"))


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


with tempfile.TemporaryDirectory(dir=args.archive.parent) as tmp:
    workspace = Path(tmp)
    root = workspace / "test-usr/local"
    (root / "bin").mkdir(parents=True)
    install(workspace, "OK")
    first = {file: digest(file) for file in root.rglob("*") if file.is_file()}
    cli = root / "bin/docker"
    assert len(first) == 13
    assert first[cli] == first[root / "lib/docker/cli-plugins/docker-compose"]
    assert first[cli] != first[root / "libexec/ng-upstream/docker"]
    install(workspace, "OK")
    assert all(digest(file) == sha for file, sha in first.items())
    # 模拟前一次发布中断，重试只补缺失的工具。
    (root / "bin/ng-network").unlink()
    install(workspace, "OK")
    assert all(digest(file) == sha for file, sha in first.items())
    cli.write_bytes(b"unmanaged docker")
    install(workspace, "CONFLICT")
    assert cli.read_bytes() == b"unmanaged docker"
    assert all(digest(file) == sha for file, sha in first.items() if file != cli)
print("Docker install PASS")
