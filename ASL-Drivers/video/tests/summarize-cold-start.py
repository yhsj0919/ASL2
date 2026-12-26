"""Join Chrome cold starts using device wall time. Only export aggregate measurements."""
import argparse
import csv
import datetime as dt
import json
import re
import sys
from pathlib import Path


def measure(prefix, zone):
    def read(suffix):
        return prefix.with_name(prefix.name + '-' + suffix).read_text(encoding='utf-8-sig')

    def check(condition, what):
        if not condition:
            raise ValueError(f'{prefix.name}: {what}')

    data = json.loads(read('cdp.json'))
    launch, tail = read('launch.log'), read('exit.log')
    scene = data['page']
    check('LaunchState: COLD' in read('start.txt'), 'expected an Android cold start')
    check(data['version'] == 'Chrome/158.0.8127.107' and data['sandboxed'] is True and
          'Mali-G2' in data['renderer'] and data['composite'] == data['decode'] == 'enabled',
          'browser, GPU or sandbox mismatch')
    check(scene['visible'] and scene['paint'] > 0 and scene['title'] == 'NG video test', 'page not painted')
    check(data['frame'][:2] == [1280, 720] and data['frame'][2] > 0 and
          'VaapiVideoDecoder' in data['decoders'], 'no VA-API video frame')
    origin = scene['origin']
    day = dt.datetime.fromtimestamp(origin / 1000, zone).date()

    def stamp(line):
        # Choose the date closest to navigation, including midnight and New Year.
        for offset in (0, -1, 1):
            date = day + dt.timedelta(days=offset)
            if line.startswith(date.strftime('%m-%d ')):
                clock = dt.time.fromisoformat(line[6:18])
                return round(dt.datetime.combine(date, clock, zone).timestamp() * 1000)
        raise ValueError('log date differs from page time origin')

    def lines(pattern, text=launch):
        return [s for s in text.splitlines() if re.search(pattern, s)]

    begin = stamp(read('request.txt').strip())
    timing, = lines(r'I NGStartTiming: space=')
    app = timing.split()[2]
    check('distribution=' + data['distro'] + ',' in timing and 'driver=g2-' in timing, 'guest mismatch')
    root, = lines(r'birth host=\d+ gen=1 parent=0 ')
    leader = re.search(r'birth host=(\d+)', root)[1]
    uid = int(re.search(r' uid=(\d+) ', root)[1])
    check(uid > 0, 'must use ordinary guest account')
    shell, chrome = lines(r'exec host=' + leader + r' gen=1$')
    child = next(s for s in lines(r'birth host=\d+ gen=\d+ parent=1 ') if launch.index(s) > launch.index(chrome))
    endpoint, = lines(r'\s' + app + r'\s+\d+ I NGFusion: DevTools listening on ws://127\.0\.0\.1:')
    check(lines(r'\s' + app + r'\s+\d+ I DroidDeckVenc: decoding video/avc 1280x720 with c2\.xring\.avc\.decoder', tail),
          'missing matching hardware decoder')
    done, = lines('complete root=' + leader + ' births=', tail)
    retired = re.search(r'births=(\d+) execs=\d+ retired=(\d+) pending=0 ', done)
    check(retired and retired[1] == retired[2], 'process tree still busy')
    check(not lines(r'NGGuest .*Outcome\[(?!kind=EXITED, code=0\])', tail), 'guest failure')
    submitted = re.search(r'NGFirstFrame: .*source=wayland-frame-submitted elapsedMs=([\d.]+)', tail)
    check(begin < stamp(shell) <= stamp(chrome) <= stamp(child) <= stamp(endpoint)
          and 0 < origin + scene['paint'] - begin < 60000, 'inconsistent timestamps')
    return dict(run=prefix.name, distro=data['distro'], guest_uid=uid,
                ng_setup_ms=round(sum(int(v) for v in re.findall(r'\w+Us=(\d+)', timing)) / 1000, 3),
                script_ms=stamp(chrome)-stamp(shell), exec_to_child_ms=stamp(child)-stamp(chrome),
                exec_to_endpoint_ms=stamp(endpoint)-stamp(chrome),
                request_to_endpoint_ms=stamp(endpoint)-begin, request_to_paint_ms=round(origin+scene['paint']-begin, 1),
                fusion_to_submit_ms=round(float(submitted[1]), 3) if submitted else '',
                sandboxed=data['sandboxed'], decoder='VaapiVideoDecoder', retired=int(retired[2]))


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--timezone', type=float, default=8, help='device logcat offset from UTC')
    parser.add_argument('prefixes', type=Path, nargs='+')
    args = parser.parse_args()
    zone = dt.timezone(dt.timedelta(hours=args.timezone))
    rows = [measure(p, zone) for p in args.prefixes]
    output = csv.DictWriter(sys.stdout, fieldnames=rows[0].keys(), lineterminator='\n')
    output.writeheader()
    output.writerows(rows)
