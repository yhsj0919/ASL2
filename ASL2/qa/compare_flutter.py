"""对比 Flutter 计数器各轮帧时间和内存。示例：python ASL2/qa/compare_flutter.py base1 base2"""
import argparse
from collections import Counter
import csv
from decimal import Decimal
from pathlib import Path
import re
from statistics import median
import subprocess


STAGE = Path(__file__).resolve().parents[1] / ".stage"


def memory(path):
    # dumpsys meminfo 的 TOTAL PSS 已含 mtrack。跨进程可能重复计入共享图形缓冲。
    text = path.read_text(encoding="utf-8-sig")
    values = []
    for name in ("TOTAL PSS:", "EGL mtrack", "GL mtrack"):
        match = re.search(rf"^\s*{name}\s+(\d+)", text, re.MULTILINE)
        if not match:
            raise ValueError(f"{path} 缺少 {name}")
        values.append(f"{int(match[1]) / 1024:.2f}")
    return "/".join(values)


def frames(processor, trace, pid, begin, end):
    # TX 是应用的图层事务。结束时间取关联的 DisplayFrame，丢弃或缺失时
    # 用 TX 本身的时间判断是否在采样区间内，绝不把缺失项当成成功呈现。
    query = f"""
        SELECT a.layer_name AS layer, a.present_type AS tx, a.dur AS duration,
               d.ts + d.dur AS finish, d.present_type AS display, d.jank_type AS jank
        FROM actual_frame_timeline_slice a JOIN process p ON a.upid = p.upid
        LEFT JOIN actual_frame_timeline_slice d
          ON a.display_frame_token = d.display_frame_token
          AND d.layer_name IS NULL AND d.surface_frame_token IS NULL AND d.dur > 0
        WHERE p.pid = {pid} AND a.layer_name GLOB 'TX - droiddeck_wayland_game#*'
          AND CASE WHEN a.present_type LIKE '%Dropped%' OR d.ts IS NULL
                   THEN a.ts ELSE d.ts + d.dur END BETWEEN {begin} AND {end}
    """
    result = subprocess.run([processor, trace, "-Q", query], capture_output=True,
                            encoding="utf-8", errors="replace")
    if result.returncode:
        raise ValueError(result.stderr.strip() or result.stdout.strip())
    rows = list(csv.DictReader(result.stdout.splitlines()))
    if len({r["layer"] for r in rows}) != 1:
        raise ValueError(f"{trace} 在采样区间中未找到唯一的直出图层")
    return rows


def physical_times(path, begin, end):
    # --latency 的环形记录会覆盖，定期读取会得到重复的帧。第二列是实际
    # 呈现时间，关屏时可能长期停在旧值，须按同一测量区间过滤、去重。
    times = set()
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        cols = line.split()
        if len(cols) == 3 and cols[1].isdigit() and begin <= int(cols[1]) <= end:
            times.add(int(cols[1]))
    return sorted(times)


def report(rows, physical=()):
    tx = Counter()
    display = {}
    missing = 0
    for row in rows:
        tx[row["tx"]] += 1
        if "Dropped" in row["tx"]:
            continue
        if int(row["duration"]) <= 0 or not row["finish"].isdigit():
            missing += 1
            continue
        # 多个 TX 可能在同一次合成显示，按完成时间去重。
        display[int(row["finish"])] = (row["display"], row["jank"])
    status = Counter(kind for kind, _ in display.values())
    ends = sorted(t for t, (kind, _) in display.items() if "Dropped" not in kind)
    if len(ends) < 2:
        raise ValueError("缺少可计算帧间隔的 DisplayFrame")
    gaps = [(b - a) / 1e6 for a, b in zip(ends, ends[1:])]
    # 计数器在点击之间会停绘，平均频率取决于点击节奏，不能用于估计满载帧率。
    fps = 1e9 * (len(ends) - 1) / (ends[-1] - ends[0])
    dropped = sum(count for kind, count in tx.items() if "Dropped" in kind)
    print(f"  TX {dict(tx)}，丢弃 {dropped}，关联缺失或不完整 {missing}")
    print(f"  DisplayFrame {dict(status)}，丢弃 {len(display) - len(ends)}")
    print(f"  合成完成 {len(ends)} 帧，平均 {fps:.2f} 帧/秒，间隔中位数 {median(gaps):.2f} ms")
    off = sum("Display not ON" in jank for _, jank in display.values())
    if off:
        print(f"  Display not ON {off} 帧，跳过物理呈现统计")
    elif len(physical) >= 2:
        # 只匹配同一图层的时间。两套时间戳有微秒级差异，容差限制在 0.25 ms。
        # 两路均已排序。每个时间戳最多消费一次，防止两个样本命中同一帧。
        matched = i = 0
        for t in physical:
            while i < len(ends) and ends[i] < t - 250_000:
                i += 1
            if i < len(ends) and ends[i] <= t + 250_000:
                matched += 1
                i += 1
        print(f"  物理时间戳匹配 {matched}/{len(physical)}，合成完成 {len(ends)}")
        if matched == len(physical) == len(ends):
            rate = 1e9 * (matched - 1) / (physical[-1] - physical[0])
            print(f"  实际呈现 {rate:.2f} 帧/秒")
            return True
        else:
            print("  时间戳未全部匹配，跳过物理呈现统计")
    elif "Unspecified Present" in status:
        print("  显示状态不完整，不能据此确认物理屏呈现帧率")
    return False


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("tags", nargs="+")
    parser.add_argument("--directory", type=Path, default=STAGE / "glmem")
    parser.add_argument("--processor", type=Path, default=STAGE / "trace_processor_shell.exe")
    args = parser.parse_args()
    for tag in args.tags:
        base = args.directory / f"flutter-{tag}"
        header, start, stop = base.with_suffix(".timing").read_text(encoding="utf-8-sig").splitlines()
        pid = int(dict(pair.split("=") for pair in header.split())["fusion"])
        # /proc/uptime 首列与 FrameTimeline 同用 BOOTTIME，首尾各去掉 0.5 秒。
        begin = int(Decimal(start.split()[0]) * 10**9) + 500_000_000
        end = int(Decimal(stop.split()[0]) * 10**9) - 500_000_000
        print(f"{tag} 采样 {(end - begin) / 1e9:.2f} 秒")
        sf = base.with_suffix(".sf")
        actual = physical_times(sf, begin, end) if sf.exists() else ()
        report(frames(args.processor, base.with_suffix(".pftrace"), pid, begin, end), actual)
        for label, suffix in (("Flutter", ".client"), ("合成器", ".host")):
            print(f"  {label} PSS/EGL/GL (MiB) {memory(base.with_suffix(suffix))}")


if __name__ == "__main__":
    main()
