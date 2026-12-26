"""按 SurfaceFlinger 物理呈现时间统计直出帧，并检查 Wayland 复用顺序。"""
import csv, io, re, subprocess, sys
from pathlib import Path
stage=Path(sys.argv[1])
out=Path(__file__).resolve().parent/'wsi-results'
out.mkdir(exist_ok=True)
sql="""select a.display_frame_token,a.surface_frame_token,a.present_type as app_type,
d.present_type,d.jank_type,d.ts+d.dur as ns
from actual_frame_timeline_slice a left join actual_frame_timeline_slice d
on d.display_frame_token=a.display_frame_token and d.layer_name is null
where a.layer_name like '%wayland_game%' order by ns"""
for app,prefix in [('weston','egl'),('cube','ng')]:
 for driver in ('panvk_g2','manet'):
    name=f'{driver}-{app}'
    trace=stage/f'{prefix}-{driver}.pftrace'
    raw=subprocess.check_output([stage/'trace_processor_shell.exe',trace,'-Q',sql],text=True)
    rows=list(csv.DictReader(io.StringIO(raw)))
    assert rows and all(r['present_type'] in ('On-time Present','Early Present','Late Present') and r['jank_type']!='Display not ON' for r in rows)
    times=[int(r['ns']) for r in rows]
    assert all(y>x for x,y in zip(times,times[1:]))
    (out/f'{name}.csv').write_text(raw)
    active=set()
    seen=set()
    reuse=frames=0
    for line in (stage/f'{name}.log').read_text(errors='replace').splitlines():
        m=re.search(r'\.attach\(wl_buffer#(\d+)',line)
        if m:
            key=m[1]
            assert key not in active, line
            reuse+=key in seen
            seen.add(key)
            active.add(key)
            frames+=1
        m=re.search(r'wl_buffer#(\d+)\.release\(',line)
        if m: active.discard(m[1])
    dt=[y-x for x,y in zip(times,times[1:])]
    print(name,frames,len(times),reuse,round(1e9*len(dt)/sum(dt),2),sum(t>12500000 for t in dt),round(max(dt)/1e6,2),set(r['app_type'] for r in rows))
