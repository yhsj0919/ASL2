"""采集独立验收包 KDE 或融合主窗口最终图层。例如 desktop_present.py glmark --fusion --serial <设备序列号> --seconds 12"""
import argparse
from contextlib import contextmanager
import csv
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
FUSION_BLAST = r"[\da-fA-F]+ SurfaceView\[" + re.escape(PKG + "/dev.asl.ng.FusionActivity") + r"\]\(BLAST\)#\d+"


@contextmanager
def temporary_trace(shell):
    # SurfaceFlinger 查询超时时也要回收这一轮的设备文件。只删本次 UUID。
    remote = "/data/misc/perfetto-traces/ng-kde-" + uuid.uuid4().hex + ".pftrace"
    try:
        yield remote
    finally:
        shell("rm -f " + remote)


def collect(adb, base, seconds, *, fusion=False):
    # 桌面与融合共用同名直出层，但合成宿主进程不同。不能拿 KDE 的 PID
    # 关联融合帧，也不能把 FusionActivity$SecondWindow 误当成融合主窗口。
    activity = PKG + "/dev.asl.ng.FusionActivity" if fusion else ACTIVITY
    component = re.compile(re.escape(activity) + r"(?=[\s}]|$)")
    process = PKG + (":fusion" if fusion else ":kde_desktop")
    target = "融合主窗口" if fusion else "KDE 桌面"

    def shell(command):
        return subprocess.check_output(adb + ["shell", "-T", command], timeout=10,
                                       encoding="utf-8", errors="replace")

    def foreground():
        tasks = shell("dumpsys activity activities")
        if not any(component.search(line) and "resumedactivity" in line.lower()
                   for line in tasks.splitlines()):
            raise RuntimeError(f"请先切换到独立验收包的{target}")
        # scrcpy 的虚拟屏可以保持 On。只认内屏，不能用系统 Awake 替代。
        display = shell("dumpsys SurfaceFlinger")
        internal = re.findall(r"connectionType=Internal\b.*?powerMode=(\w+)", display, re.S)
        if internal != ["On"]:
            raise RuntimeError(f"无法确认物理内屏已开启 {internal}")
        pid = int(shell("pidof " + process).strip())
        # 有的系统打印 RequestedLayerState{名称#编号 parentId=…}，--latency 只接受名称和编号。
        listing = shell("dumpsys SurfaceFlinger --list")
        def candidates(pattern):
            return sorted(set(re.findall(r"(?:^|\{)(" + pattern + r")(?=[\s}]|$)", listing, re.MULTILINE)))
        names = candidates(DIRECT)
        # 部分驱动由宿主合成到融合窗口的 SurfaceView。只接受这个前台 Activity
        # 的 BLAST 层，仍须与 FrameTimeline 的进程和图层号逐帧交叉核对。
        if fusion and not names:
            names = candidates(FUSION_BLAST)
        if len(names) != 1:
            raise RuntimeError(f"{target}呈现图层不唯一 {names}")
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
        raise RuntimeError(f"采样期间{target}或显示图层发生变化")
    base.with_suffix(".json").write_text(json.dumps(dict(
        pid=pid, layer=layer, begin=start + 500_000_000, end=stop - 500_000_000
    )), encoding="utf-8")


def confirm_blast(processor, trace, times, begin, end):
    # SurfaceView 的 EGL 交换链在部分 ROM 没有逐帧 TX 记录。用前后台均核实过的
    # 同名同编号图层给出呈现时间，只用物理 DisplayFrame 作旁证。其他图层的系统
    # 刷新不能计入帧数，也不能由此计算应用提交后被丢弃的数量。
    if len(times) < 2:
        raise ValueError("BLAST 层没有足够的实际呈现记录")
    query = f"""
        SELECT DISTINCT ts + dur AS finish FROM actual_frame_timeline_slice
        WHERE layer_name IS NULL AND surface_frame_token IS NULL AND dur > 0
          AND present_type NOT LIKE '%Dropped%' AND jank_type NOT LIKE '%Display not ON%'
          AND ts + dur BETWEEN {int(begin) - 250000} AND {int(end) + 250000}
        ORDER BY finish
    """
    result = subprocess.run([processor, trace, "-Q", query], capture_output=True,
                            check=True, encoding="utf-8", errors="replace")
    ends = [int(row["finish"]) for row in csv.DictReader(result.stdout.splitlines())]
    i = matched = 0
    for t in times:
        while i < len(ends) and ends[i] < t - 250_000:
            i += 1
        if i < len(ends) and abs(t - ends[i]) <= 250_000:
            i += 1
            matched += 1
    print(f"  BLAST 图层时间戳与 DisplayFrame 匹配 {matched}/{len(times)}")
    if matched != len(times):
        raise ValueError("缺少匹配的物理呈现记录，排除此轮")
    print(f"  实际呈现 {1e9 * (matched - 1) / (times[-1] - times[0]):.2f} 帧/秒")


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
    layer = meta["layer"]
    if re.fullmatch(FUSION_BLAST, layer):
        confirm_blast(processor, base.with_suffix(".pftrace"), times, begin, end)
    elif re.fullmatch(DIRECT, layer):
        rows = frames(processor, base.with_suffix(".pftrace"), meta["pid"], begin, end)
        if not rows[0]["layer"].endswith(layer):
            raise ValueError("FrameTimeline 和 SF 的图层编号不一致")
        if not report(rows, times) or len(times) < 2:
            raise SystemExit("无有效物理帧率，排除此轮")
    else:
        raise ValueError("未知图层")
    print(f"  最大间隔 {max(gaps)/1e6:.3f} ms，按 120 Hz 估计漏刷新 {missed}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("tag", type=str)
    parser.add_argument("--serial")
    parser.add_argument("--fusion", action="store_true", help="采集融合主窗口，默认采集 KDE 桌面")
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
        collect(["adb", "-s", args.serial], base, args.seconds, fusion=args.fusion)
    analyse(base, args.processor)


if __name__ == "__main__":
    main()
