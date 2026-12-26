"""Map frontmost browser QA samples to SurfaceFlinger FrameTimeline display tokens."""
from pathlib import Path
import bisect
from collections import Counter
import csv
import io
import json
import os
import statistics
import subprocess
import sys

prefix = Path(sys.argv[1]).resolve()
processor = os.environ.get("TRACE_PROCESSOR", "trace_processor_shell")
data = json.loads(prefix.with_suffix('.json').read_text(encoding='utf-8'))
result = data['result']
local = data.get('local')
spec = json.loads(Path(__file__).with_name('local-clips.json').read_text(encoding='utf-8'))[local or '720p30']
rate = spec['fps']
duration = spec['duration']
if (result['state'] != 'done' or result['hidden'] or
        data['sha'] != spec['sha'] or result['quality']['total'] <= 0 or
        result['quality']['time'] != duration or
        not (0 <= result['quality']['dropped'] <= result['quality']['total'])):
    raise ValueError('incomplete, hidden or wrong media')
if result['quality']['total'] != rate * duration:
    raise ValueError('wrong frame count')
def rows(sql):
    raw = subprocess.run([processor, prefix.with_suffix('.pftrace'), '-Q',sql],capture_output=True,text=True,check=True).stdout
    return list(csv.DictReader(io.StringIO(raw)))
def hz(x): return (len(x)-1)*1000/(x[-1]-x[0]) if len(x)>1 else 0
offsets = [int(i['n']) for i in rows("select clock_value-ts n from clock_snapshot where clock_name='REALTIME'")]
offset = int(statistics.median(offsets))
print('timebase jitter ms', (max(offsets)-min(offsets))/1e6)
if max(offsets)-min(offsets) >= 2e6:
    raise RuntimeError("Wall clock jitter exceeds 2 ms")
sf_file = prefix.with_suffix('.sf.json')
sf = json.loads(sf_file.read_text(encoding='utf-8'))
diff=int(statistics.median(int(r['v']) for r in rows("select ts-clock_value v from clock_snapshot where clock_name='MONOTONIC'")))
# A blank local tab can be idle at 50 Hz before play. Count a sampling
# discontinuity or a changed display period if its span overlaps the
# measured playback interval. Never silently drop an in-play discontinuity.
trim = 5 if duration >= 40 else 1
begin, end = result['start'] + trim*1000, result['end'] - trim*1000
def measured(t):
    return (t+diff+offset)/1e6
frames=set()
ready={}
gaps=idle_gaps=0
active_periods=set()
for snap in sf['points']:
    seen={int(x[1]) for x in snap['frames']}
    if not seen:
        gaps+=1
        continue
    if frames and not frames.intersection(seen):
        if local and (measured(min(seen))<begin or measured(max(frames))>end):
            idle_gaps+=1
        else:
            gaps+=1
    if not local or (measured(max(seen))>=begin and (not frames or measured(max(frames))<=end)):
        active_periods.add(int(snap['period']))
    for desired, actual, signal in snap['frames']:
        # FrameTracker::dumpStats emits desired, actual, ready, in nanoseconds.
        # The desired time can be a hint rather than the queueBuffers timestamp.
        if 0 < int(signal) <= int(actual):
            ready[int(actual)] = (int(desired), int(signal))
    frames.update(seen)
display=rows("select display_frame_token token,ts+dur ns,present_type status,jank_type jank from actual_frame_timeline_slice where layer_name is null and dur >= 0 order by ns")
times=[int(r['ns']) for r in display]
if not times:
    raise RuntimeError('Missing physical display events')
matched={}
total=0
for t in sorted(frames):
    t+=diff
    if t<times[0]-500000 or t>times[-1]+500000:continue
    total+=1
    index=bisect.bisect_left(times,t)
    i=min(range(max(index-1,0),min(len(times),index+1)),key=lambda x:abs(times[x]-t))
    if abs(times[i]-t)<=500000:
        r=display[i]
        matched[times[i]]=dict(r,layer=sf['layer'],ns=str(times[i]),mono=t-diff)
print('latency layer',sf['layer'],'matched within 0.5ms',len(matched),'/',total,'gaps',gaps,'periods',sorted(active_periods),'outside gaps',idle_gaps,'all periods',sorted({int(x['period']) for x in sf['points']}))
slices=list(matched.values())
if (gaps or not total or len(matched)/total < 0.999 or
        not active_periods or not all(8_300_000 <= p <= 8_400_000 for p in active_periods)):
    raise RuntimeError("SurfaceFlinger gaps, unmatched samples or variable panel rate")
print('profile',data['pid'],data['info'],result['quality'],result['geometry'])
def segment(name,begin,end,period):
    frames=[]
    for r in slices:
        if not r['ns'].isdigit() or 'Dropped' in r['status'] or 'Display not ON' in r['jank']: continue
        t=(int(r['ns'])+offset)/1e6
        if begin<=t<end: frames.append((t,r))
    times=sorted(set(t for t,_ in frames))
    if len(times)<2:
        raise RuntimeError(f'{name}: missing presentation timestamps')
    if times[0]-begin>250 or end-times[-1]>250:
        raise RuntimeError(f'{name}: display events do not cover the test interval')
    delta=[b-a for a,b in zip(times,times[1:])]
    print('%s: %.2f s, %d layer presents, %.3f fps, median %.3f ms, p95 %.3f ms, longest %.3f ms, intervals > 1.5x + 0.5ms %d' % (name,(end-begin)/1000,len(times),hz(times),statistics.median(delta),sorted(delta)[int(len(delta)*.95)],max(delta),sum(d>period*1.5 + .5 for d in delta)))
    print('apps', {l:sum(r['layer']==l for _,r in frames) for l in set(r['layer'] for _,r in frames)})
    with prefix.with_name(prefix.name+'-'+name+'.csv').open('w',newline='') as f:
        w=csv.writer(f);w.writerow(['ms','token','app_layer','present','jank'])
        for t,r in frames:w.writerow([round(t-begin,3),r['token'],r['layer'],r['status'],r['jank']])
    if name == 'video' and all(r['mono'] in ready for _,r in frames):
        by_time = sorted(frames, key=lambda pair: pair[0])
        rows = []
        previous = None
        for present,record in by_time:
            desired,signal = ready[record['mono']]
            lag = (record['mono'] - signal) / 1e6
            if previous:
                last,last_signal,last_lag = previous
                rows.append((present-begin,present-last,(signal-last_signal)/1e6,
                             lag,lag-last_lag,(record['mono']-desired)/1e6,
                             record['status'],record['jank']))
            previous = present,signal,lag
        with prefix.with_name(prefix.name+'-intervals.csv').open('w',newline='') as f:
            w = csv.writer(f)
            w.writerow(['ms','present_delta_ms','ready_delta_ms','ready_to_display_ms',
                        'change_after_ready_ms','desired_to_display_ms','present','jank'])
            for row in rows:
                w.writerow([round(v,3) for v in row[:6]]+list(row[6:]))
        # Allow 0.5ms for refresh jitter e.g. 50.003ms = 6 ticks, not 7.
        slow = [r for r in rows if r[1] > period*1.5 + .5]
        if slow:
            print('long intervals',len(slow),'median ready delta %.3f ms, median change after ready %.3f ms, >1 refresh added after ready %d' %
                  (statistics.median(r[2] for r in slow),statistics.median(r[4] for r in slow),
                   sum(r[4]>8.0 for r in slow)),Counter(r[7] for r in slow))
    return times
# Each layer presentation can repeat old content. Keep video and rAF
# counters separate. requestVideoFrameCallback can be coalesced.
video=result['video']
anim=result['animation']
quality=result['quality']
print("stream fps %.3f, drop %.4f%%" % (
    1000*(quality["total"]-quality["dropped"])/(result['end']-result['start']),
    100*quality["dropped"]/quality["total"]))
print('video rVFC',len(video),round(hz([v[0] for v in video]),3), 'elapsed', (result['end']-result['start'])/1000)
if video:
    # reported by the compositor. One callback can cover several frames.
    counts = [v[4] for v in video]
    if any(b < a for a, b in zip(counts, counts[1:])):
        raise ValueError("Video frame counter reset")
    print("video presentedFrames", counts[0], "to", counts[-1],
          "increments without individual callbacks",
          sum(max(0, b - a - 1) for a, b in zip(counts, counts[1:])))
if local:
    # Align presentation, source and quality samples on the same central
    # interval. Timeupdate samples are not synchronized to panel refresh.
    times = segment('video',begin,end,1000/rate)
    samples = result['samples']
    a,b = [min(samples,key=lambda x:abs(x[0]-cut)) for cut in (begin,end)]
    total, lost = b[2]-a[2], b[3]-a[3]
    if total <= 0 or not (0 <= lost <= total) or b[0] <= a[0]:
        raise ValueError('invalid quality interval')
    print('stable: %.3f s, quality %d lost %d (%.3f%%) effective %.3f fps, waits %d' %
          ((b[0]-a[0])/1000,total,lost,lost*100/total,(total-lost)*1000/(b[0]-a[0]),len(result['waits'])))
    stable_video = [r for r in video if begin <= r[1]+result['origin'] < end]
    if len(stable_video)<2:
        raise ValueError('missing video frame callbacks')
    first,last=stable_video[0],stable_video[-1]
    print('compositor %.3f fps, media time %.3f s, callback samples %d' %
          ((last[4]-first[4])*1000/(last[1]-first[1]),last[3]-first[3],len(stable_video)))
    with prefix.with_name(prefix.name+'-callbacks.csv').open('w',newline='') as f:
        w = csv.writer(f)
        w.writerow(['callback_ms','submit_ms','expected_ms','media_s','presented','processing_s'])
        for r in stable_video:
            w.writerow([round(t+result['origin']-begin,3) for t in r[:3]]+r[3:])
    sys.exit(0)
if not anim or anim[-1][0] - anim[0][0] < 12900:
    raise ValueError("Short animation sample")
print('animation rAF', len(anim),round(hz([v[0] for v in anim]),3),'real',round(hz([v[1] for v in anim]),3))
stable = [t for t, _ in anim if anim[0][0] + 1000 <= t < anim[-1][0] - 1000]
print("stable animation rAF", len(stable), round(hz(stable), 3),
      "intervals > 12.5 ms", sum(b-a > 12.5 for a,b in zip(stable,stable[1:])))
segment('video',result['start']+1000,result['end']-1000,1000/30)
segment('animation',result['origin']+anim[0][0]+1000,result['origin']+anim[-1][0]-1000,1000/120)
