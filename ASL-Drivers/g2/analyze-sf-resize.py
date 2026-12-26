"""Attribute gaps around a fullscreen return using Android FrameTimeline and layer locks."""
import csv
import io
from pathlib import Path
import re
import subprocess
import sys

stage = Path("ASL2/.stage/stress")
results = Path(__file__).resolve().parent / "fusion-results"
for tag in sys.argv[1:]:
    host = (stage / f"{tag}.host").read_text(errors="replace")
    configure = int(re.search(r"NG configure serial=\d+ logical=2544x1600 ns=(\d+)", host)[1])
    attachment = host.index("-> 2544x1600", host.index(f"ns={configure}"))
    token = re.search(r"video acquire token=(\d+)", host[attachment:])[1]
    latch = int(re.search(rf"video latch token={token} latch_ns=(\d+)", host[attachment:])[1])
    sql = f"""select display_frame_token token, ts+dur ns, jank_type jank, present_type status
    from actual_frame_timeline_slice where layer_name is null and dur > 0
    and ts+dur between {configure-500_000_000} and {configure+500_000_000}
    order by ns"""
    data = subprocess.check_output([stage.parent / "trace_processor_shell.exe",
                                    stage / f"ng-{tag}.pftrace", "-Q", sql], text=True)
    display = list(csv.DictReader(io.StringIO(data)))
    with (results / f"{tag}.csv").open(newline="") as stream:
        game = sorted({int(row["ns"]) for row in csv.DictReader(stream)
                       if "Dropped" not in row["status"]})
    print(f"{tag} configure-to-new-latch {(latch-configure)/1e6:.2f} ms")
    for start, end in zip(game, game[1:]):
        missed = round((end-start)/8_333_333)-1
        if missed <= 0 or abs(end-configure) > 400_000_000:
            continue
        phase = "before configure" if end <= configure else "before latch" if end <= latch else (
            "after latch" if start >= latch else "across latch")
        between = [row for row in display if start < int(row["ns"]) < end]
        states = ", ".join(row["jank"] + "/" + row["status"] for row in between)
        print(f"  {(start-configure)/1e6:+.2f} to {(end-configure)/1e6:+.2f} ms, "
              f"{phase}, missing game frames {missed}, intervening display records {len(between)} {states}")
