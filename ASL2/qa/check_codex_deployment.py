"""只读检查临时家目录中由桌面客户端自动安装的运行时插件。

在受测空间内运行 python3 check_codex_deployment.py /绝对路径/临时家目录。
首次完成与重开后各运行一次。只读版本清单和安装事件，不输出日志原文。
"""
import argparse
import hashlib
import json
from pathlib import Path
import re


def verify(home):
    runtime = home / ".cache/codex-runtimes/codex-primary-runtime"
    marketplace = "openai-primary-runtime"
    sources = runtime / "plugins" / marketplace / "plugins"
    cache = home / ".codex/plugins/cache" / marketplace
    # 安装包自带的 openai-bundled 和运行时下载内容相互独立。
    # latest 可能指向版本目录，不能当成第二次安装。
    names = set()
    if not sources.is_dir():
        raise ValueError("运行时尚未安装")
    for source in sorted(sources.iterdir()):
        if not source.is_dir():
            continue
        leaf = Path(".codex-plugin/plugin.json")
        manifest = (source / leaf).read_bytes()
        info = json.loads(manifest)
        name, version = info["name"], info["version"]
        if name in names or name != source.name or not all(
            isinstance(part, str) and re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9.+_-]*", part)
            for part in (name, version)
        ):
            raise ValueError("运行时清单名称或版本无效")
        target = cache / name / version / leaf
        if not target.resolve().is_relative_to(cache.resolve()) or not target.is_file():
            raise ValueError(f"{name} 缺少独立的版本清单")
        if target.samefile(source / leaf) or target.read_bytes() != manifest:
            raise ValueError(f"{name} 版本清单未独立复制或内容不一致")
        names.add(name)
        print(name, version, hashlib.sha256(manifest).hexdigest()[:16], target.stat().st_mtime_ns)
    if not names:
        raise ValueError("运行时插件源为空")
    # 同一临时目录重开后，启动次数可以增加，安装事件不应重复增加。
    events = {key: 0 for key in ("primary_runtime_install_started", "primary_runtime_install_finished",
                                  "primary_runtime_install_failed", "post_install_failed",
                                  "bundled_plugins_marketplace_install_failed")}
    validated = False
    for log in (home / ".local/state/codex/logs").glob("*/*/*/*.log"):
        with log.open(errors="replace") as stream:
            for line in stream:
                if "primary_runtime_validation_finished" in line:
                    validated = "outcome=passed" in line and "problemCount=0" in line
                for key in events:
                    if key in line:
                        events[key] += 1
    print("runtime manifests", len(names), "events", events, "validated", validated)
    if not validated or any(value != int(key in ("primary_runtime_install_started",
                                                  "primary_runtime_install_finished"))
                            for key, value in events.items()):
        raise ValueError("缺少一次完整的自动安装与校验，或发生了重试")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("home", type=Path)
    verify(parser.parse_args().home.resolve(strict=True))
