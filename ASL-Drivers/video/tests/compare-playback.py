"""Join completed full-screen measurements to the decoder that produced them.

Input: browser-frames.cjs prefixes. Each run should use its own tag, with
the last dash-separated word being the sample ID. Save the logcat subset
from the start of the run after each movie and at browser shutdown. Use
only the isolated package. No profile or process logs enter the CSV.
"""
import argparse
import csv
import datetime as dt
import json
from pathlib import Path
import re
import statistics
import subprocess
import sys

HERE = Path(__file__).resolve().parent
SAMPLES = json.loads((HERE / 'local-clips.json').read_text(encoding='utf-8'))


def read(path):
    return path.read_text(encoding='utf-8-sig')


def check(condition, name):
    if not condition:
        raise ValueError(str(name))


def log_for(prefix):
    return prefix.with_name(prefix.name + '-session.log')


def process(p, offset, include_space=False):
    d = json.loads(read(p.with_suffix('.json')))
    info, result, media = d['info'], d['result'], d['media']
    quality = result['quality']
    stem, sample = p.name.rsplit('-', 1)
    spec = SAMPLES[sample]
    check(info.get('fullscreen') and not info.get('diagnosticScreenshot'), 'requires fullscreen without screenshots')
    check(sample == d['local'] and spec['sha'] == d['sha'], 'wrong video')
    check(quality['decoded'] == quality['total'] == spec['fps'] * spec['duration'], 'incomplete decode')
    prefix = p.with_name(stem)
    maps = read(prefix.with_name(stem + '-maps.log'))
    check('libvulkan_g2.so' in maps, 'G2 not loaded')
    identity = {}
    if include_space:
        launch = read(prefix.with_name(stem + '-start.log'))
        start = re.findall(r'\s' + str(d['pid']) + r'\s+\d+ I NGStartTiming: space=Id'
                           r'\[distribution=(\w+), number=(\d+)\] .*?driver=g2-([a-f0-9]{64}) ', launch)
        check(len(start) == 1, 'ambiguous launch')
        distro, number, sha = start[0]
        check(distro == info['distribution'], 'wrong guest distribution')
        check(set(re.findall(r'/drivers/g2-([a-f0-9]{64})/lib/libvulkan_g2\.so', maps)) == {sha},
              'unexpected G2 version in process maps')
        check(result['state'] == 'done' and not result['hidden'], 'incomplete or hidden playback')
        identity = dict(distribution=distro, space=number, driver_sha256=sha)
    if info['version'].startswith('Chrome/'):
        for key in ('gpu', 'gpuAfter'):
            sandbox, renderer, composite, decode = info[key]
            check(sandbox is True and 'Mali-G2' in renderer and composite == decode == 'enabled', key)
        check(any(m['value'] == 'VaapiVideoDecoder' for m in media), 'VA decoder not selected')
    else:
        for process_name in ('RDD Process', 'file:// Content'):
            part = maps.split('Name:\t'+process_name+'\n', 1)[1].split('Name:', 1)[0]
            check('NoNewPrivs:\t1' in part and 'Seccomp:\t2' in part and
                  'CapEff:\t0000000000000000' in part, process_name)
        check(quality['presented'] == quality['total'] - quality['dropped'], 'presented counter')

    # Same browser may open a second decoder of the same resolution.
    # Only the last decoder created before this clip ended is its producer.
    clip_log = read(log_for(p))
    thread, w, h = re.findall(r'\s'+str(d['pid'])+r'\s+(\d+) I DroidDeckVenc: decoding video/avc (\d+)x(\d+) with c2\.xring\.avc\.decoder', clip_log)[-1]
    check(int(w) == spec['width'] and 0 <= int(h)-spec['height'] < 16, 'decoder dimensions')
    thread_pattern = re.compile(r'\s'+str(d['pid'])+r'\s+'+thread+r' I DroidDeckVenc: (.*)')
    # Chrome can release the previous decoder only on the next load.
    lines = set(thread_pattern.findall(clip_log))
    for f in prefix.parent.glob(stem+'*-session.log'):
        if f.name.startswith(stem+'-'):
            lines.update(thread_pattern.findall(read(f)))
    dec = '\n'.join(lines)
    summary = re.findall(r'NV12 output summary direct=(\d+) transferred=(\d+) held=(\d+)', dec)
    check(len(summary) == 1, 'missing or ambiguous NV12 summary, check the log after browser shutdown')
    direct, copies, held = map(int, summary[0])
    check(direct + copies == quality['total'] and held == 0, 'unaccounted NV12 frames')
    leases = re.search(r'NG M2M leases raw=(\d+) fallback=(\d+) returned=(\d+) deferred=(\d+) retired=(\d+)(?: staging=(\d+))?', dec)
    pending = staging = ''
    if leases:
        raw, fallback, returned, pending, retired, staging = leases.groups()
        check((int(raw),int(fallback),int(returned),int(retired)) == (direct,copies,direct,0), 'unreleased leases')
    # Host clock is not used for aligning screen and decoder records.
    samples = []
    for hm in re.findall(r'^\d\d-\d\d (\d\d:\d\d:\d\d\.\d+).*Client:com\.android\.shell,Component:c2\.xring\.avc\.encoder', clip_log, re.M):
        stamp = dt.time.fromisoformat(hm)
        ts = stamp.hour*3600 + stamp.minute*60 + stamp.second + stamp.microsecond/1e6
        t = (ts - result['start']/1000 - offset*3600 + 43200) % 86400 - 43200
        if 0 <= t <= spec['duration']:
            samples.append(t)
    mirror = 'off'
    if samples:
        check(max(samples) >= spec['duration']-6.5 and min(samples) < 6.5, 'partial mirroring')
        mirror = 'on'

    measures = subprocess.run([sys.executable, str(HERE/'measure-presentation.py'), str(p)],
                              check=True, text=True, stdout=subprocess.PIPE).stdout
    check('matched within 0.5ms' in measures, 'no physical screen data')
    timings = list(csv.DictReader(read(p.with_name(p.name+'-intervals.csv')).splitlines()))
    delta = [float(r['present_delta_ms']) for r in timings]
    frame_count = int(re.search(r'(\d+) layer presents', measures)[1])
    check(len(delta) == frame_count-1, 'missing interval data')
    slow = [r for r in timings if float(r['present_delta_ms']) > 1500/spec['fps']+.5]
    return dict(run=stem, **identity, browser=info['version'], sample=sample, scrcpy=mirror,
                encoded=quality['total'], dropped=quality['dropped'],
                drop_pct=round(100*quality['dropped']/quality['total'], 4),
                effective_fps=round(1000*(quality['total']-quality['dropped'])/(result['end']-result['start']), 3),
                waits=len(result['waits']), layer_presents=frame_count,
                layer_fps=round(1000/statistics.mean(delta), 3),
                p95_ms=sorted(delta)[int(.95*len(delta))], max_ms=max(delta),
                sf_cpu_misses=sum('SurfaceFlinger CPU Deadline Missed' in t['jank'] for t in timings),
                sf_stuffing=sum('SurfaceFlinger Stuffing' in t['jank'] for t in timings),
                long_gaps=len(slow), long_after_ready=sum(float(t['change_after_ready_ms'])>8 for t in slow),
                direct_nv12=direct, copied_nv12=copies, pending_fence_checks=pending, staging_buffers=staging)


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--include-space', action='store_true',
                        help='verify and include guest distribution, space and mapped G2 build')
    parser.add_argument('--timezone', type=float, default=8, help='logcat UTC offset in hours')
    parser.add_argument('prefix', type=Path, nargs='+')
    args = parser.parse_args()
    writer = None
    for prefix in args.prefix:
        try:
            line = process(prefix.resolve(), args.timezone, args.include_space)
        except Exception as e:
            raise RuntimeError(f'{prefix.name}: {e}') from e
        if writer is None:
            writer = csv.DictWriter(sys.stdout, fieldnames=list(line), lineterminator='\n')
            writer.writeheader()
        writer.writerow(line)
