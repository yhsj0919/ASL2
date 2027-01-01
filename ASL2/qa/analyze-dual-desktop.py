"""离线分析 Measure-DualDesktop.ps1 -FramePath 导出的单轮 CSV（Python 3.10+）。

例如 python ASL2/qa/analyze-dual-desktop.py frames.csv --main-hz 120 --panel-hz 60
新 CSV 已保存各屏目标和阈值，可直接分析。旧 CSV 未指定目标时沿用 25 ms。
各屏按自身有效区间统计。跨屏仅比较共同覆盖时段，分别按 present 和 ready 的
间隔终点对齐。mainMinusPanelMs 为正表示主屏较晚。相关性只描述时序，不证明因果。
"""
import argparse
import csv
import json
import math
import statistics
import sys
from bisect import bisect_left
from pathlib import Path


ROLES = {"KdeDesktopActivity": "main", "DesktopPanel": "panel"}
MS = 1_000_000


def read_frames(stream):
    rows = csv.DictReader(stream)
    if not {"role", "layer", "presentNs", "readyNs", "valid"}.issubset(rows.fieldnames or []):
        raise ValueError("Expected Measure-DualDesktop.ps1 -FramePath CSV")
    tracks = {}
    for row in rows:
        role = ROLES[row["role"]]
        if row["valid"].lower() not in ("true", "false"):
            raise ValueError(f"Invalid sample flag at row {rows.line_num}")
        metadata = (row["layer"], row["valid"].lower() == "true",
                    row.get("targetHz"), row.get("longMs"), row.get("invalidReason"))
        previous, frames = tracks.setdefault(role, (metadata, {}))
        if previous != metadata:
            raise ValueError(f"Mixed samples for {role}")
        # 纳秒值直接解析为整数，避免浮点舍入改变相邻记录的键。
        present = int(row["presentNs"])
        ready = int(row["readyNs"]) if row["readyNs"] else None
        if present in frames or not 0 < present < 2**63 - 1:
            raise ValueError(f"Duplicate or invalid {role} presentation at row {rows.line_num}")
        if ready is not None and not 0 < ready < 2**63 - 1:
            raise ValueError(f"Invalid readiness timestamp at row {rows.line_num}")
        frames[present] = ready
    if not tracks:
        raise ValueError("No presented frames")
    return tracks


def describe(frames, long_ns, target_hz):
    times = sorted(frames)
    present, ready = [], []
    long_count = paired = also_ready = 0
    for a, b in zip(times, times[1:]):
        gap = b - a
        present.append((b, gap))
        long_count += gap > long_ns
        # 只配对相邻呈现行。若中间某帧缺失 ready，不能把两段合并成一个慢帧。
        ra, rb = frames[a], frames[b]
        if ra is None or rb is None or rb <= ra:
            continue
        ready.append((rb, rb - ra))
        if gap > long_ns:
            paired += 1
            also_ready += rb - ra > long_ns
    gaps = sorted(gap for _, gap in present)
    # 该差值覆盖就绪到呈现的整段时间，不能等同于某一个栅栏的等待时间。
    delay = sorted(t - r for t, r in frames.items() if r is not None)
    summary = {
        "intervalHz": round(len(gaps) * 1e9 / (times[-1] - times[0]), 2),
        "p95Ms": round(gaps[math.ceil(len(gaps) * .95) - 1] / MS, 3),
        "maxMs": round(gaps[-1] / MS, 3),
        # 相对名义刷新率的空档估计，包含停绘和系统降频，不能当成 SF 丢弃数。
        "estimatedMissed": (sum(max(0, round(g * target_hz / 1e9) - 1) for g in gaps)
                            if target_hz else None),
        "longCount": long_count, "longPaired": paired, "longAlsoReady": also_ready,
        "readyIntervals": len(ready), "readyLong": sum(gap > long_ns for _, gap in ready),
        "medianPresentMinusReadyMs": round(statistics.median(delay) / MS, 3) if delay else None,
        "p95PresentMinusReadyMs": round(delay[math.ceil(len(delay) * .95) - 1] / MS, 3) if delay else None,
    }
    return summary, {"present": present, "ready": sorted(ready)}


def nearest(ends, t):
    i = bisect_left(ends, t)
    if i == len(ends) or (i and t - ends[i-1] <= ends[i] - t):
        return i - 1
    return i


def joint(main, panel, thresholds, margin):
    if not main or not panel:
        return None
    # 两个 SF 图层的采样有先后，排除首尾不能完整比较的时段。用相互最近的终点
    # 避免 120/60 Hz 混合时把同一帧配给多帧。漏配量需与相关系数一起看。
    start = max(main[0][0] - main[0][1], panel[0][0] - panel[0][1])
    end = min(main[-1][0], panel[-1][0])
    if end <= start:
        return None
    main_ends, panel_ends = [t for t, _ in main], [t for t, _ in panel]
    main_slow = [t for t, gap in main if t - gap >= start and t <= end and gap > thresholds["main"]]
    x, y, lag = [], [], []
    total, near = [0, 0], [0, 0]
    for j, (t, gap) in enumerate(panel):
        if t - gap < start or t - margin < start or t + margin > end:
            continue
        # 近邻事件统计包括未配到主屏帧的副屏间隔，分别给出正常帧与慢帧的基数。
        slow = int(gap > thresholds["panel"])
        total[slow] += 1
        if main_slow and abs(main_slow[nearest(main_slow, t)] - t) <= margin:
            near[slow] += 1
        i = nearest(main_ends, t)
        u, other = main[i]
        if u - other < start or abs(u - t) > margin or nearest(panel_ends, u) != j:
            continue
        x.append(other)
        y.append(gap)
        lag.append(u - t)
    try:
        corr = round(statistics.correlation(x, y), 4)
    except statistics.StatisticsError:
        corr = None  # 没有足够样本或一侧间隔恒定。
    return {
        "overlapMs": round((end - start) / MS, 3),
        "pairedIntervals": len(lag), "intervalPearson": corr,
        "medianMainMinusPanelMs": round(statistics.median(lag) / MS, 3) if lag else None,
        "panelLong": total[1], "panelLongNearMainLong": near[1],
        "panelNormal": total[0], "panelNormalNearMainLong": near[0],
    }


def analyze(stream, long_ms=None, match_ms=8.4, main_hz=None, panel_hz=None):
    if not 0 <= match_ms <= 1000:
        raise ValueError("Invalid matching window")
    margin = round(match_ms * MS)
    targets = {"main": main_hz, "panel": panel_hz}
    thresholds = {}
    result = {"matchMs": match_ms}
    intervals = {}
    for role, (metadata, frames) in read_frames(stream).items():
        layer, valid, csv_hz, csv_ms, reason = metadata
        hz = targets[role] if targets[role] is not None else (float(csv_hz) if csv_hz else None)
        if hz is not None and not 1 <= hz <= 240:
            raise ValueError(f"Invalid {role} target rate")
        # 显式统一阈值优先，其次是命令行目标覆盖。未覆盖时完整沿用采样配置。
        threshold = long_ms
        if threshold is None:
            if csv_ms and targets[role] is None:
                threshold = float(csv_ms)
            else:
                threshold = 1500 / hz if hz else 25
        if not 0 < threshold <= 1000:
            raise ValueError(f"Invalid {role} timing threshold")
        thresholds[role] = round(threshold * MS)
        if len(frames) < 2:
            valid, reason = False, reason or "insufficient-frames"
        result[role] = {"layer": layer, "presented": len(frames), "valid": valid,
                        "invalidReason": reason or None, "longMs": threshold, "targetHz": hz}
        if valid:
            stats, intervals[role] = describe(frames, thresholds[role], hz)
            result[role].update(stats)
    # 保留旧报告的全局字段；异步双屏的两个阈值不同时只看各自的 longMs。
    result["longMs"] = next(iter(thresholds.values())) / MS if len(set(thresholds.values())) == 1 else None
    # 单侧静止、内屏关闭或轮询超时，保留另一侧数据，不补虚构的零帧率。
    result["joint"] = {
        stamp: joint(intervals["main"][stamp], intervals["panel"][stamp], thresholds, margin)
        for stamp in ("present", "ready")
    } if len(intervals) == 2 else None
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("csv", help="单次采样 CSV，或 - 从标准输入读取")
    parser.add_argument("--long-ms", type=float, help="显式覆盖两屏的长间隔阈值，单位为毫秒")
    parser.add_argument("--main-hz", type=float, help="内屏目标 Hz，默认按目标的 1.5 个周期计长间隔")
    parser.add_argument("--panel-hz", type=float, help="副屏目标 Hz，默认按目标的 1.5 个周期计长间隔")
    parser.add_argument("--match-ms", type=float, default=8.4, help="对齐容差，默认约为 60 Hz 半周期")
    args = parser.parse_args()
    try:
        if args.csv == "-":
            output = analyze(sys.stdin, args.long_ms, args.match_ms, args.main_hz, args.panel_hz)
        else:
            with Path(args.csv).open(encoding="utf-8-sig", newline="") as source:
                output = analyze(source, args.long_ms, args.match_ms, args.main_hz, args.panel_hz)
        print(json.dumps(output, indent=2, allow_nan=False))
    except (OSError, KeyError, ValueError, csv.Error) as error:
        parser.error(str(error))
