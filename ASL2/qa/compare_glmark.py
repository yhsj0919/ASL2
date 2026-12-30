"""从独立包各轮 NGFusion 日志生成按场景对齐的表。中断、重复场景或漏项不能算分。"""
import argparse
import csv
from pathlib import Path
import re
from statistics import mean


def read_log(path, size):
    lines = path.read_text(encoding="utf-8", errors="replace")
    # 内屏的显示区域与请求的渲染尺寸不同，只有基准实际创建的缓冲可以作准。
    sizes = re.findall(r"NGFusion:\s+Surface Size:\s+(\d+x\d+)", lines)
    renderers = re.findall(r"NGFusion:\s+GL_RENDERER:\s+([^\r\n]+)", lines)
    if sizes != [size] or len(renderers) != 1:
        raise ValueError(f"{path}: 需要一轮 {size}，实际尺寸 {sizes}，渲染器 {renderers}")
    results = re.findall(r"NGFusion: (\[.+?\].*?): FPS: (\d+) FrameTime: ([\d.]+) ms", lines)
    scores = re.findall(r"NGFusion:\s+glmark2 Score:\s+(\d+)", lines)
    if (len(scores) != 1 or len(results) != 33 or len({r[0] for r in results}) != 33
            or "interrupted" in lines.lower() or "Outcome[kind=EXITED, code=0]" not in lines):
        raise ValueError(f"{path}: 缺少完整的 33 项结果、正常退出或唯一总分")
    times = {scene: float(ms) for scene, _, ms in results}
    if min(times.values()) <= 0:
        raise ValueError(f"{path}: 场景时间无效")
    return int(scores[0]), times, renderers[0].strip()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for option in ("1080p", "mailbox", "offscreen"):
        parser.add_argument("--" + option, required=True, type=Path)
    optional = ("4k", "4k-light", "offscreen-1080p", "offscreen-4k")
    for option in optional:
        parser.add_argument("--" + option, dest=option, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    names = ("1080p", "mailbox", "offscreen")
    names += tuple(name for name in optional if getattr(args, name))
    sizes = {"1080p": "1920x1080", "4k": "3840x2160", "4k-light": "3840x2160",
             "mailbox": "800x600", "offscreen": "800x600",
             "offscreen-1080p": "1920x1080", "offscreen-4k": "3840x2160"}
    runs = [read_log(getattr(args, name), sizes[name]) for name in names]
    scenes = list(runs[0][1])
    for label, (score, times, renderer) in zip(names, runs):
        if renderer != runs[0][2]:
            raise ValueError(f"{label}: 渲染器不一致，{renderer}")
        if list(times) != scenes:
            raise ValueError(f"{label}: 测试场景或顺序不同")
        print(f"{label}: {score} 分, 各场景平均 {mean(1e3 / ms for ms in times.values()):.2f} FPS")
    with args.output.open("w", encoding="utf-8", newline="") as stream:
        out = csv.writer(stream, lineterminator="\n")
        out.writerow(["序号", "场景及参数"] + [f"{name} (ms)" for name in names])
        for index, scene in enumerate(scenes, start=1):
            out.writerow([index, scene] + [f"{times[scene]:.3f}" for _, times, _ in runs])


if __name__ == "__main__":
    main()
