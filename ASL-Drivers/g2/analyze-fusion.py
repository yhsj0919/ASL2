"""Collect steady direct-display intervals while a fusion activity stays open."""
from pathlib import Path
import csv, io, re, subprocess, sys
stage=Path('ASL2/.stage/stress')
out=Path(__file__).resolve().parent/'fusion-results'
out.mkdir(exist_ok=True)
sql="""select a.display_frame_token token, d.ts+d.dur ns,d.jank_type jank,
       a.present_type status,d.dur dur
from actual_frame_timeline_slice a left join actual_frame_timeline_slice d
on a.display_frame_token=d.display_frame_token and d.layer_name is null
where a.layer_name like 'TX - droiddeck_wayland_game#%' order by a.ts"""
for tag in sys.argv[1:]:
    raw=subprocess.check_output([stage.parent/'trace_processor_shell.exe',stage/f'ng-{tag}.pftrace','-Q',sql],text=True)
    rows=list(csv.DictReader(io.StringIO(raw)))
    # Discard only boundary events which started before or ended after capture.
    while rows and not rows[0]['dur'].isdigit(): rows.pop(0)
    while rows and not rows[-1]['dur'].isdigit(): rows.pop()
    assert rows and all(r['dur'].isdigit() and 'Display not ON' not in r['jank'] for r in rows)
    times=sorted({int(r['ns']) for r in rows if 'Dropped' not in r['status']})
    delta=[(b-a)/1e6 for a,b in zip(times,times[1:])]
    host=(stage/f'{tag}.host').read_text(errors='replace')
    stats=[l for l in host.splitlines() if '[perf] last' in l]
    signals=host.count('NG display release signaled')
    errors=len(re.findall('release error|retirement unconfirmed|watcher unavailable',host))
    with (out/f'{tag}.csv').open('w',newline='') as f:
        w=csv.DictWriter(f,fieldnames=rows[0].keys())
        w.writeheader()
        w.writerows(rows)
    result=(f'{tag}: {len(times)} unique physical presents / {len(rows)} records, '
            f'{len(delta)*1000/sum(delta):.4f} fps, {sum(max(0,round(t*.12)-1) for t in delta)} missed slots, '
            f'max {max(delta):.3f} ms, host log {signals} confirmed releases, {errors} errors')
    print(result)
    frames_by_time = {int(row['ns']): row for row in rows if 'Dropped' not in row['status']}
    gaps = []
    for timestamp, interval in zip(times[1:], delta):
        if interval > 12.5:
            row = frames_by_time[timestamp]
            seconds = (timestamp - times[0]) / 1e9
            gaps.append(f'{seconds:.3f} s: {interval:.3f} ms, {row["jank"]}, {row["status"]}')
    (out/f'{tag}.log').write_text('\n'.join([result] + stats + gaps))
