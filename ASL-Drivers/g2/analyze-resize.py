"""Compare Wayland configure, Vulkan rebuild, physical presents and release fences."""
import csv
from datetime import datetime
from pathlib import Path
import re
import sys

root = Path("ASL2/.stage/stress")
results = Path(__file__).resolve().parent / "fusion-results"
rows = []


def timestamp(line):
    return datetime.strptime("2000-" + line[:18], "%Y-%m-%d %H:%M:%S.%f")


tags = sys.argv[1:]
for tag in tags:
    lines = (root / f"{tag}.host").read_text(errors="replace").splitlines()
    with (results / f"{tag}.csv").open(newline="") as stream:
        presents = sorted({int(r["ns"]) for r in csv.DictReader(stream) if "Dropped" not in r["status"]})
    gralloc = []
    for line in lines:
        request = re.search(r"NG gralloc request (\d+x\d+) bytes=(\d+) warm=(\d+) ok=1 begin=(\d+) end=(\d+)", line)
        if request:
            gralloc.append((request[1], *(int(request[i]) for i in range(2, 6))))
    assert presents
    for idx, line in enumerate(lines):
        config = re.search(r"NG configure serial=(\d+) logical=(\d+x\d+) ns=(\d+)", line)
        if not config:
            continue
        serial, extent, configure_ns = config[1], config[2], int(config[3])
        ack_ns = create_start = create_end = None
        old_latch_token = None
        old_acquire = None
        first_new_acquire = None
        first_latch_ns = None
        release = None
        attachment = None
        retained = 0
        matching = 0

        for previous in reversed(lines[:idx]):
            acquire = re.search(r"video acquire token=(\d+)", previous)
            if acquire:
                old_acquire = previous
                old_latch_token = acquire[1]
                break

        for item in lines[idx + 1:]:
            if "NG configure serial=" in item:
                break
            ack = re.search(rf"NG configure ack serial={serial} ns=(\d+)", item)
            if ack:
                ack_ns = int(ack[1])
            for stage in ("begin", "end"):
                mark = re.search(rf"NG VK create-{stage} ns=(\d+) extent={extent}\b", item)
                if mark:
                    if stage == "begin":
                        create_start = int(mark[1])
                    else:
                        create_end = int(mark[1])
            if f"changed its frame size:" in item and item.endswith("-> " + extent):
                attachment = item
            if not attachment:
                acquire = re.search(r"video acquire token=(\d+)", item)
                if acquire:
                    old_acquire = item
                    old_latch_token = acquire[1]
                    release = None
            elif first_new_acquire is None:
                acquire = re.search(r"video acquire token=(\d+)", item)
                if acquire:
                    first_new_acquire = acquire[1]
            elif first_latch_ns is None:
                latch = re.search(rf"video latch token={first_new_acquire} latch_ns=(\d+)", item)
                if latch:
                    first_latch_ns = int(latch[1])
            if old_latch_token and re.search(rf"NG display release signaled token={old_latch_token} ", item):
                if release is None:
                    release = item
            if item.find("NG prior-size direct") >= 0:
                retained += 1
            if "NG matching-size direct" in item:
                matching += 1
            if first_latch_ns and release:
                break
        if None in (ack_ns, create_start, create_end, first_latch_ns):
            raise RuntimeError(f"Incomplete resize trace for {tag} {extent}")
        # FrameTimeline and local trace markers use the same clock on this test device.
        # Include the gap crossing the configure and through the first new buffer latch.
        intervals = [(b - a) / 1e6 for a, b in zip(presents, presents[1:])
                     if b >= configure_ns and a <= first_latch_ns]
        if not intervals:
            raise RuntimeError(f"FrameTimeline and resize events do not overlap for {tag}")
        release_ms = (timestamp(release) - timestamp(old_acquire)).total_seconds() * 1000 if release and old_acquire else None
        release_after_new_acquire_ms = None
        if release and first_new_acquire and attachment:
            first_acquire = next(x for x in lines[lines.index(attachment) + 1:]
                                 if f"video acquire token={first_new_acquire} " in x)
            release_after_new_acquire_ms = (timestamp(release) - timestamp(first_acquire)).total_seconds() * 1000
        allocations = [(size, hit, end - start) for dimensions, size, hit, start, end in gralloc
                       if dimensions == extent and create_start <= start <= end <= create_end]
        rows.append({
            "trace": tag, "extent": extent,
            "configure_to_ack_ms": round((ack_ns - configure_ns) / 1e6, 2),
            "configure_to_create_ms": round((create_start - configure_ns) / 1e6, 2),
            "create_ms": round((create_end - create_start) / 1e6, 2),
            "gralloc_requests": len(allocations),
            "preallocated_hits": sum(hit for _, hit, _ in allocations),
            "gralloc_service_ms": round(sum(elapsed for _, _, elapsed in allocations) / 1e6, 2),
            "preallocated_bytes": sum(size * hit for size, hit, _ in allocations),
            "create_end_to_new_latch_ms": round((first_latch_ns - create_end) / 1e6, 2),
            "configure_to_new_latch_ms": round((first_latch_ns - configure_ns) / 1e6, 2),
            "old_submit_to_release_ms": release_ms,
            "old_release_after_new_submit_ms": release_after_new_acquire_ms,
            "old_direct_path_calls": retained,
            "matching_direct_path_calls": matching,
            "missed_refreshes": sum(max(0, round(gap * 0.12) - 1) for gap in intervals),
            "max_present_gap_ms": round(max(intervals), 2),
        })
filename = "cube-retain-comparison.csv" if all(tag.startswith("cube-retain-") for tag in tags) else "cube-resize-comparison.csv"
with (results / filename).open("w", newline="") as stream:
    writer = csv.DictWriter(stream, fieldnames=rows[0].keys())
    writer.writeheader()
    writer.writerows(rows)
