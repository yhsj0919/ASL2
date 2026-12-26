"""Diagnose a short AVC burst from a -TraceCodec build and FrameTimeline.

Usage: measure-presentation.py PREFIX, then codec-timeline.py PREFIX.
Queue depth counts accepted packets until write_surface returns. It is not
a measurement of outstanding Vulkan fences or SurfaceFlinger CPU time.
"""
import argparse
import csv
import io
import os
from pathlib import Path
import re
from statistics import median
import subprocess


def analyze(prefix):
    def file(suffix):
        return prefix.with_name(prefix.name + suffix)

    def query(sql):
        cmd = [os.environ.get('TRACE_PROCESSOR', 'trace_processor_shell'), file('.pftrace'), '-Q', sql]
        return list(csv.DictReader(io.StringIO(subprocess.run(
            cmd, text=True, capture_output=True, check=True).stdout)))

    log = file('-session.log').read_text(encoding='utf-8-sig')
    # Select the exact producer even if the browser retained earlier decoders.
    pid, worker = re.findall(r'\s(\d+)\s+(\d+) I DroidDeckVenc: decoding video/avc ', log)[-1]
    tag = rf'\s{pid}\s+{worker} I DroidDeckVenc: NG '
    inputs = {int(n): int(end) for n, end in re.findall(tag + r'input (\d+) \d+ (\d+)', log)}
    outputs = {int(n): (int(start), int(end)) for n, start, end in
               re.findall(tag + r'output (\d+) \d+ (\d+) (\d+)', log)}
    if not inputs or inputs.keys() != outputs.keys():
        raise ValueError('Missing input/output timestamps')
    ticks = sorted([(ns, 1) for ns in inputs.values()] + [(ns, -1) for _, ns in outputs.values()])
    depth, peak = 0, 0
    for _, inc in ticks:
        depth += inc
        if depth < 0:
            raise ValueError('Output without input')
        peak = max(depth, peak)

    # FrameTimeline is in trace time. Native codec events use MONOTONIC.
    offsets = [int(r['n']) for r in query(
        "select ts-clock_value n from clock_snapshot where clock_name='MONOTONIC'")]
    if max(offsets)-min(offsets) > 500000:
        raise ValueError('Monotonic clock discontinuity')
    offset = median(offsets)
    display = {r['token']: int(r['ns'])-offset for r in query(
        'select display_frame_token token,ts ns from actual_frame_timeline_slice '
        'where layer_name is null and dur >= 0')}
    with file('-video.csv').open() as f:
        frames = list(csv.DictReader(f))
    with file('-intervals.csv').open() as f:
        timing = list(csv.DictReader(f))
    if len(timing) != len(frames)-1:
        raise ValueError('Inconsistent layer samples')
    events = []
    missed = busy = overlap = 0
    for frame, interval in zip(frames[1:], timing):
        t = display[frame['token']]
        inflight = sum(start <= t < outputs[token][1] for token, start in inputs.items())
        late = 'SurfaceFlinger CPU Deadline Missed' in frame['jank']
        busy += bool(inflight)
        missed += late
        overlap += late and bool(inflight)
        events.append([frame['token'], frame['ms'], interval['present_delta_ms'],
                       interval['ready_delta_ms'], inflight, frame['jank']])
    with file('-codec.csv').open('w', newline='') as f:
        writer = csv.writer(f)
        writer.writerow(['token', 'ms', 'interval_ms', 'ready_delta_ms', 'pending_at_sf_start', 'jank'])
        writer.writerows(events)
    print(prefix.name, 'frames', len(inputs), 'peak', peak,
          'median queue-to-write ms', round(median(outputs[i][1]-v for i,v in inputs.items())/1e6, 3),
          'median NV12 transfer ms', round(median(end-start for start,end in outputs.values())/1e6, 3),
          'display intervals', len(timing), 'during decode', busy, 'SF CPU misses', missed,
          'during decode', overlap)


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('prefix', type=Path, nargs='+')
    for p in parser.parse_args().prefix:
        analyze(p.resolve())
