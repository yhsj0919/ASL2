"""Analyze NG Wayland real-display runs from ASL2/.stage/stress."""
import csv, io, re, statistics as st, subprocess, sys
from collections import Counter
from pathlib import Path

stage = Path('ASL2/.stage/stress')
out = Path(__file__).resolve().parent / 'stress-results'
out.mkdir(exist_ok=True)
sql = """SELECT a.display_frame_token token, a.surface_frame_token vsync,
a.present_type app_type, d.present_type display_type, d.jank_type jank,
d.ts+d.dur ns, d.dur duration
FROM actual_frame_timeline_slice a
LEFT JOIN actual_frame_timeline_slice d
ON a.display_frame_token=d.display_frame_token AND d.layer_name IS NULL
WHERE a.layer_name LIKE 'TX - droiddeck_wayland_game#%' ORDER BY a.ts"""

def percentile(xs, p):
    return round(sorted(xs)[int((len(xs)-1)*p)], 3)

def analyze(name):
    host = (stage/f'{name}.host').read_text(errors='replace')
    text = (stage/f'{name}.client').read_text(errors='replace')
    raw = subprocess.check_output([stage.parent/'trace_processor_shell.exe',
        stage/f'ng-{name}.pftrace','-Q',sql],text=True,stderr=subprocess.DEVNULL)
    rows = list(csv.DictReader(io.StringIO(raw)))
    assert rows and all('Display not ON' not in r['jank'] for r in rows), name
    frames = sorted(set(int(r['ns']) for r in rows if r['ns'].isdigit() and int(r['duration'])>0 and 'Dropped' not in r['app_type']))
    intervals = [(y-x)/1e6 for x,y in zip(frames,frames[1:])]
    misses = [max(0,round(x*0.12)-1) for x in intervals]
    fps = len(intervals)*1e3/sum(intervals)
    seen=set()
    busy=set()
    submitted=0
    for m in re.finditer(r'\.attach\(wl_buffer#(\d+)|wl_buffer#(\d+)\.release\(',text):
        if m[1]:
            assert m[1] not in busy, m
            busy.add(m[1])
            seen.add(m[1])
            submitted+=1
        else:
            busy.discard(m[2])
    assert len(seen)==int(name[-1]), (name,len(seen))
    print(name,'submitted, depth, records, presents, fps, missed slots, miss%, max ms, jank',
          submitted,len(seen),len(rows),len(frames),round(fps,3),sum(misses),
          round(100*sum(misses)/(len(intervals)+sum(misses)),3),max(intervals),
          sum(r['jank']!='None' for r in rows))
    print('present types',dict(Counter(r['display_type'] for r in rows)),dict(Counter(r['jank'] for r in rows)))
    print('signals, already, errors, copy transitions, acquire, pool drops',
          host.count('NG display release signaled'),host.count('NG display already released'),
          len(re.findall('NG display release error|NG display retirement unconfirmed|NG release watcher unavailable',host)),
          host.count('copy path:'),host.count('video acquire token='),sum(map(int,re.findall(r'(\d+) pool drops',host))))
    memory = stage/f'{name}.mem'
    if memory.exists():
        (out/memory.name).write_text(memory.read_text())
    counts=Counter(r['jank'] for r in rows)
    signals=host.count('NG display release signaled')
    with (out/f'{name}-metrics.csv').open('w',newline='') as fp:
        w=csv.writer(fp)
        w.writerow(['submits','images','reuses','presentations','seconds','fps','missed_slots','max_interval_ms','signals','app_present_types','display_jank'])
        w.writerow([submitted,len(seen),submitted-len(seen),len(frames),round(sum(intervals)/1000,4),
                    round(fps,4),sum(misses),max(intervals),signals,dict(Counter(r['app_type'] for r in rows)),dict(counts)])
    (out/f'{name}-summary.log').write_text('\n'.join(l for l in host.splitlines()
        if any(x in l for x in ('[perf] last', 'copy path:', 'display buffers: pid','presenting "', '[pacing] last','release error'))),encoding='utf8')
    with (out/f'{name}-windows.csv').open('w',newline='') as fp:
        w=csv.writer(fp)
        w.writerow(['start_s','intervals','missed_120hz_slots','longest_ms','first_present_ns','last_present_ns'])
        start=0
        for i,t in enumerate(frames[1:],1):
            if i==len(intervals) or (t-frames[0])//10000000000 != (frames[start]-frames[0])//10000000000:
                w.writerow([round((frames[start]-frames[0])/1e9,3),i-start,sum(misses[start:i]),max(intervals[start:i]),frames[start],t])
                start=i
    inputs=re.findall(r'INPUT (\d+) (\d+) (\d+) (\d+) (\d+)',text)
    if inputs:
        assert len(inputs)==80 and submitted==len(frames)==len(rows) and len(set(r['token'] for r in rows))==submitted, (len(inputs),submitted,len(frames))
        measurements=[]
        for item in inputs:
            k,i,sent,received,draw=map(int,item)
            ns=frames[i-1]
            assert sent<=received<=draw<ns<sent+500000000
            measurements.append((i,sent,received,draw,ns,(ns-sent)/1e6,(draw-sent)/1e6))
        with (out/f'{name}-latency.csv').open('w',newline='') as fp:
            w=csv.writer(fp)
            w.writerow(['frame','inject_ns','received_ns','draw_ns','present_ns','total_ms','to_draw_ms'])
            w.writerows(measurements)
        for label,idx in [('total',5),('to_draw',6)]:
            xs=[x[idx] for x in measurements]
            print(label,round(st.median(xs),3),percentile(xs,.95),max(xs))

for name in sys.argv[1:]:
    analyze(name)



