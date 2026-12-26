"""按实际显示帧复盘卡顿。客户端与主机只比较各自时钟域内的时间差。"""
import csv
import io
import re
import statistics as st
import subprocess
import sys
from pathlib import Path

root = Path('ASL2/.stage/stress')
out = Path(__file__).resolve().parent / 'stress-results'
out.mkdir(exist_ok=True)
sql = """
select d.display_frame_token token,d.ts start,d.ts+d.dur present,
       d.ts-e.ts delay,d.jank_type jank,d.present_type status
from actual_frame_timeline_slice a
join actual_frame_timeline_slice d on a.display_frame_token=d.display_frame_token
left join expected_frame_timeline_slice e on e.display_frame_token=d.display_frame_token and e.layer_name is null
where d.layer_name is null and a.layer_name like 'TX - droiddeck_wayland_game#%'
order by d.ts
"""

def summary(name):
    output = subprocess.check_output([root.parent/'trace_processor_shell.exe',
        root/f'ng-{name}.pftrace','-Q',sql], text=True, stderr=subprocess.DEVNULL)
    rows=list(csv.DictReader(io.StringIO(output)))
    host=(root/f'{name}.host').read_text(errors='replace')
    client=(root/f'{name}.client').read_text(errors='replace')
    latch=sorted((int(s),int(l),int(t)) for t,l,s in re.findall(
        r'video latch token=(\d+) latch_ns=(\d+) submit_ns=(\d+)',host))
    acquire=re.findall(r'video acquire token=(\d+) fd=-?\d+ ready=(\d+)',host)
    assert len(rows)==len(acquire), (name,len(rows),len(latch),len(acquire))
    # One missing diagnostic line is recoverable when all remaining token
    # positions match exactly. Never impute a timestamp for that slot.
    if len(latch)==len(acquire)-1:
        lost=next((i for i,item in enumerate(latch) if item[2]!=int(acquire[i][0])),len(latch))
        print(name,'missing latch record at frame',lost+1)
        latch.insert(lost,None)
    assert len(rows)==len(latch)
    assert all(item is None or item[2]==int(a[0]) for item,a in zip(latch,acquire))
    assert all(int(r['present'])>int(r['start']) and 'Display not ON' not in r['jank'] for r in rows)
    assert all(int(x['present'])<int(y['present']) for x,y in zip(rows,rows[1:]))
    # Ordered FIFO only. FrameTimeline may omit the final frame during teardown.
    attach=[]
    released={}
    for m in re.finditer(r'\[\s*([\d.]+)\].*?(?:\.attach\(wl_buffer#(\d+)|wl_buffer#(\d+)\.release\()',client):
        ts=float(m[1])
        if m[2]:
            attach.append((ts, released.get(m[2])))
            released[m[2]]=None
        else:
            released[m[3]]=ts
    assert len(attach)-len(rows) in (0,1)
    assert all(abs(int(r['present'])-item[1])<100000000 for r,item in zip(rows,latch) if item is not None)
    data=[]
    for i,r in enumerate(rows):
        if latch[i] is None: continue
        s,l,t=latch[i]
        p=int(r['present'])
        a,rel=attach[i]
        data.append([i+1,round((p-int(rows[0]['present']))/1e9,6),t,acquire[i][1],
            round(a-attach[i-1][0],3) if i else 0,round(a-rel,3) if rel else '',
            round((s-latch[i-1][0])/1e6,3) if i and latch[i-1] else '',round((l-s)/1e6,3),
            round(int(r['delay'])/1e6,3) if r['delay'].lstrip('-').isdigit() else '',
            round((p-int(rows[i-1]['present']))/1e6,3) if i else 0,r['jank'],r['status']])
    with (out/f'{name}-gaps.csv').open('w',newline='') as fp:
        w=csv.writer(fp)
        w.writerow(['frame','time_s','token','gpu_ready','attach_delta_ms','release_to_attach_ms',
                    'submit_delta_ms','submit_to_latch_ms','sf_start_delay_ms','present_delta_ms','jank','status'])
        selected=set()
        for i,x in enumerate(data):
            if x[9]>12.5 or (x[8] and x[8]>8) or x[7]>24:
                selected.update(range(max(0,i-4),min(len(data),i+5)))
        w.writerows(data[i] for i in sorted(selected))
    # Exclude the initial and final partial windows. The compositor reports
    # a mean in ms and sample count for each completed 10-second window.
    timing=re.findall(r'\[perf\] last .*?release ([\d.]+)/[\d.]+ ms \((\d+),',host)
    samples=[(float(avg),int(n)) for avg,n in timing[1:] if int(n)>0]
    if samples:
        mean=sum(avg*n for avg,n in samples)/sum(n for avg,n in samples)
        print('steady host release ms',round(mean,3),'n',sum(n for avg,n in samples))
    early=[x for x in data if 10<=x[1]<20]
    delay=[x[8] for x in data if x[8]!='']
    print(name,len(rows),'10-20s gaps',sum(x[9]>12.5 for x in early),
          'peak SF delay',max(delay),'max latch',max(x[7] for x in data),
          'immediate',host.count('immediate=1'),
          'release to attach ms median',round(st.median(x[5] for x in data if x[5]!=''),3))
for name in sys.argv[1:]:
    summary(name)


