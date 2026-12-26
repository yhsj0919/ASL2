import csv,io,re,subprocess,sys
from pathlib import Path
stage=Path('ASL2/.stage')
out=Path('ASL-Drivers/g2/scheduling')
out.mkdir(exist_ok=True)
sql="""select a.display_frame_token,d.ts+d.dur as ns,d.present_type,d.jank_type from actual_frame_timeline_slice a left join actual_frame_timeline_slice d on a.display_frame_token=d.display_frame_token and d.layer_name is null where a.layer_name like '%wayland_game%' order by ns"""
for f in stage.glob('sched-*.pftrace'):
 name=f.stem[6:]
 raw=subprocess.check_output([stage/'trace_processor_shell.exe',f,'-Q',sql],text=True,stderr=subprocess.DEVNULL)
 rows=list(csv.DictReader(io.StringIO(raw)))
 if not rows or any('Display not ON' in r['jank_type'] or not r['ns'].isdigit() for r in rows): print('invalid',name);continue
 t=[int(r['ns']) for r in rows]
 dt=[b-a for a,b in zip(t,t[1:])]
 if min(dt)<=0:print('duplicate',name);continue
 (out/(name+'.csv')).write_text(raw)
 active=set();seen=set();frames=late=0;callback=None
 for line in (stage/(name+'-run.log')).read_text(errors='replace').splitlines():
  m=re.search(r'\.attach\(wl_buffer#(\d+)',line)
  if m:
   assert m[1] not in active
   frames+=1;active.add(m[1]);seen.add(m[1])
  if m:=re.search(r'wl_buffer#(\d+)\.release',line):
   active.discard(m[1])
 print(name,frames,len(seen),len(t),round(1e9*len(dt)/sum(dt),2),sum(x>12500000 for x in dt),round(max(dt)/1e6,1),sum(r['jank_type']!='None' for r in rows))
 host=(stage/(name+'-host.log')).read_text(errors='replace').splitlines()
 pid=[line.split()[2] for line in host if 'presenting "vkcube"' in line][-1]
 host=[l for l in host if len(l.split())>3 and l.split()[2]==pid]
 print('signal',sum('NG display release signaled' in l for l in host),'already',sum('NG display already released' in l for l in host),'copy transition',sum('copy path:' in l for l in host),'error',sum('NG display release error' in l for l in host))
 (out/(name+'.log')).write_text('\n'.join(l for l in host if any(x in l for x in ['NG display','copy path:', 'presenting "vkcube"', '[perf] last','[pacing] last'])),encoding='utf8')
 import statistics
 pending={}; holds=[]; gaps=[]; releases={}
 for line in (stage/(name+'-run.log')).read_text(errors='replace').splitlines():
  if m:=re.search(r'\[\s*([\d.]+)\].*\.attach\(wl_buffer#(\d+)',line):
   pending[m[2]]=float(m[1])
   if m[2] in releases: gaps.append(float(m[1])-releases[m[2]])
  if m:=re.search(r'\[\s*([\d.]+)\].*wl_buffer#(\d+)\.release',line):
   releases[m[2]]=float(m[1])
   holds.append(float(m[1])-pending.pop(m[2]))
 print('hold median/p95, reuse within 1ms',round(statistics.median(holds),2),round(sorted(holds)[int(.95*len(holds))],2),sum(x<1 for x in gaps))
