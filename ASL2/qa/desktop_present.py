"""采集独立验收包 KDE 桌面最终图层。例：desktop_present.py ufo --serial <设备序列号> --seconds 14"""
import argparse
from contextlib import contextmanager
from decimal import Decimal
import json
from pathlib import Path
import re
import shlex
import subprocess
import time
import uuid

from compare_flutter import STAGE, frames, physical_times, report


PKG = "dev.asl.ng.acceptance"
ACTIVITY = PKG + "/dev.asl.ng.KdeDesktopActivity"
DIRECT = r"droiddeck_wayland_game#\d+"


@contextmanager
def temporary_trace(shell):
    # SurfaceFlinger 查询超时时也要回收这一轮的设备文件。只删本次 UUID。
    remote = "/data/misc/perfetto-traces/ng-kde-" + uuid.uuid4().hex + ".pftrace"
    try:
        yield remote
    finally:
        shell("rm -f " + remote)


def collect(adb, base, seconds):
    def shell(command):
        return subprocess.check_output(adb + ["shell", "-T", command], timeout=10,
                                       encoding="utf-8", errors="replace")

    def foreground():
        tasks = shell("dumpsys activity activities")
        if not any(ACTIVITY in line and "resumedactivity" in line.lower()
                   for line in tasks.splitlines()):
            raise RuntimeError("请先切换到独立验收包的 KDE 桌面")
        # scrcpy 的虚拟屏可以保持 On。只认内屏，不能用系统 Awake 替代。
        display = shell("dumpsys SurfaceFlinger")
        internal = re.findall(r"connectionType=Internal\b.*?powerMode=(\w+)", display, re.S)
        if internal != ["On"]:
            raise RuntimeError(f"无法确认物理内屏已开启 {internal}")
        pid = int(shell("pidof " + PKG + ":kde_desktop").strip())
        # 有的系统打印 RequestedLayerState{名称#编号 parentId=…}，--latency 只接受名称和编号。
        names = sorted(set(re.findall(r"(?:^|\{)(" + DIRECT + r")(?=[\s}]|$)",
                                      shell("dumpsys SurfaceFlinger --list"), re.MULTILINE)))
        if len(names) != 1:
            raise RuntimeError(f"桌面直出图层不唯一 {names}")
        return pid, names[0]

    def uptime():
        return int(Decimal(shell("cat /proc/uptime").split()[0]) * 10**9)

    pid, layer = foreground()
    print(f"pid={pid}  layer={layer}", flush=True)
    config = f"""buffers {{ size_kb: 32768 fill_policy: RING_BUFFER }}
data_sources {{ config {{ name: "android.surfaceflinger.frametimeline" }} }}
duration_ms: {int(1000 * seconds) + 3500}
"""
    with temporary_trace(shell) as remote, subprocess.Popen(
            adb + ["shell", "-T", "perfetto", "--txt", "-c", "-", "-o", remote],
            stdin=subprocess.PIPE) as recorder:
        recorder.stdin.write(config.encode("ascii"))
        recorder.stdin.close()
        time.sleep(1.0)
        if recorder.poll() is not None:
            raise RuntimeError("Perfetto 未启动")
        # --latency 环形记录只能保留约 1 秒的 120Hz 帧。重复读取后按时间去重。
        with base.with_suffix(".sf").open("w", encoding="utf-8") as sf:
            start = uptime()
            deadline = time.monotonic() + seconds + 1
            while True:
                tick = time.monotonic()
                sf.write(shell("dumpsys SurfaceFlinger --latency " + shlex.quote(layer)) + "\n")
                if tick >= deadline:
                    break
                time.sleep(max(0, tick + 0.4 - time.monotonic()))
            stop = uptime()
        recorder.wait(timeout=12)
        if recorder.returncode:
            raise RuntimeError(f"Perfetto 退出码 {recorder.returncode}")
        subprocess.run(adb + ["pull", remote, str(base.with_suffix(".pftrace"))], check=True)
    if (pid, layer) != foreground():
        raise RuntimeError("采样期间桌面或显示图层发生变化")
    base.with_suffix(".json").write_text(json.dumps(dict(
        pid=pid, layer=layer, begin=start + 500_000_000, end=stop - 500_000_000
    )), encoding="utf-8")


def analyse(base, processor):
    meta = json.loads(base.with_suffix(".json").read_text(encoding="utf-8"))
    begin, end = meta["begin"], meta["end"]
    print(f"{base.name} 采样 {(end - begin) / 1e9:.3f} 秒")
    times = physical_times(base.with_suffix(".sf"), begin, end)
    if len(times) >= 2:
        gaps = [b - a for a, b in zip(times, times[1:])]
        elapsed = (times[-1] - times[0]) / 1e9
        # 这是相对 120 Hz 目标的漏刷新估计。应用停绘、系统降频也会产生空档。
        missed = sum(max(0, round(g * 120 / 1e9) - 1) for g in gaps)
        # 直出与复制交替时，隐藏图层也能写入 SF 环形记录。先核对再给出漏刷估计。
        print(f"  SF 第二列 {len(times)} 条，首尾 {elapsed:.3f} 秒")
    else:
        print("  SF 没有足够的呈现时间戳")
    rows = frames(processor, base.with_suffix(".pftrace"), meta["pid"], begin, end)
    if not rows[0]["layer"].endswith(re.search(DIRECT + "$", meta["layer"])[0]):
        raise ValueError("FrameTimeline 和 SF 的图层编号不一致")
    if not report(rows, times) or len(times) < 2:
        raise SystemExit("无有效物理帧率，排除此轮")
    print(f"  最大间隔 {max(gaps)/1e6:.3f} ms，按 120 Hz 估计漏刷新 {missed}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("tag", type=str)
    parser.add_argument("--serial")
    parser.add_argument("--seconds", type=float, default=14)
    parser.add_argument("--directory", type=Path, default=STAGE / "ng-link-build" / "kde-fps")
    parser.add_argument("--processor", type=Path, default=STAGE / "trace_processor_shell.exe")
    parser.add_argument("--replay", action="store_true", help="只分析本地记录")
    args = parser.parse_args()
    if not re.fullmatch("[a-zA-Z0-9_-]+", args.tag) or not 1 <= args.seconds <= 600:
        parser.error("请使用字母、数字、连字符或下划线作标签，时长 1 至 600 秒")
    args.directory.mkdir(parents=True, exist_ok=True)
    base = args.directory / args.tag
    if not args.replay:
        if not args.serial:
            parser.error("采集需要 --serial")
        collect(["adb", "-s", args.serial], base, args.seconds)
    analyse(base, args.processor)


if __name__ == "__main__":
    main()
