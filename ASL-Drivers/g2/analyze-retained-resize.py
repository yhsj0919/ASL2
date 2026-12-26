"""Summarize stable fullscreen and the return to windowed mode separately."""
import csv
import re
import sys
from pathlib import Path

results = Path(__file__).resolve().parent / "fusion-results"
for tag in sys.argv[1:]:
    events = (Path("ASL2/.stage/stress") / f"{tag}.host").read_text(errors="replace")
    marker = re.search(r"NG configure serial=\d+ logical=2544x1600 ns=(\d+)", events)
    if not marker:
        raise ValueError(f"{tag}: missing window configure")
    configure = int(marker[1])
    with (results / f"{tag}.csv").open(newline="") as stream:
        presents = sorted({int(row["ns"]) for row in csv.DictReader(stream)
                           if "Dropped" not in row["status"]})
    stable = [ns for ns in presents if configure - 50_000_000_000 <= ns < configure - 1_000_000_000]
    transition = [ns for ns in presents if abs(ns - configure) <= 500_000_000]
    for name, sample in (("fullscreen", stable), ("return", transition)):
        gaps = [(b - a) / 1e6 for a, b in zip(sample, sample[1:])]
        missed = sum(max(0, round(gap * 0.12) - 1) for gap in gaps)
        print(f"{tag} {name}: {len(sample)} frames, {1000 * len(gaps) / sum(gaps):.4f} FPS, "
              f"{missed} missed refreshes, max {max(gaps):.3f} ms")
