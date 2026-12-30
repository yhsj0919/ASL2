#!/usr/bin/env python3
"""核对独立包一次完整桌面会话的 G2 直出和回收。传入该会话的 logcat 文本。"""
import re
import sys
from collections import Counter
from pathlib import Path


def check(path):
    # 同一个 token 会重复显示，逐次检查，避免一次提前复用被后来的 release 抵消。
    active, held, latched = {}, set(), set()
    imports, full = set(), set()
    counters = Counter()
    errors = []

    for pos, line in enumerate(path.read_text(encoding="utf-8-sig").splitlines(), 1):
        if found := re.search(r'NG nested scene (\d+x\d+) count=', line):
            full.add(found[1])
        if found := re.search(r'NG-GBM import pid=(\d+) (\d+x\d+) .*same=1 inode=(\d+)', line):
            imports.add(found.groups())
        if found := re.search(r'\[resource\] (adopt|free) pid=(\d+) token=(\d+).*inode=(\d+)', line):
            event, pid, token, inode = found.groups()
            if event == "adopt":
                if token in active:
                    errors.append((pos, "重复接管", token))
                active[token] = (pid, inode)
            elif active.pop(token, None) != (pid, inode) or token in held:
                errors.append((pos, "提前释放或归属错误", token))
            counters[event] += 1
        elif found := re.search(r'video acquire token=(\d+) fd=(-?\d+) ready=(\d+)', line):
            # 合成器沿用 video 标签，桌面路径同样使用 SurfaceControl 回调。
            token = found[1]
            if token not in active or token in held:
                errors.append((pos, "未接管或尚未释放就提交", token))
            elif any((active[token][0], size, active[token][1]) in imports for size in full):
                counters["gbm"] += 1
            held.add(token)
            counters["submit"] += 1
        elif found := re.search(r'video latch token=(\d+) latch_ns=(\d+)', line):
            token = found[1]
            if token not in held or token in latched or not int(found[2]):
                errors.append((pos, "缺失或异常锁存", token))
            latched.add(token)
            counters["latch"] += 1
        elif found := re.search(r'NG display (release signaled|already released) token=(\d+)', line):
            token = found[2]
            if token not in held or token not in latched:
                errors.append((pos, "未提交或未锁存", token))
            latched.discard(token)
            held.discard(token)
            counters["fence" if found[1] == "release signaled" else "already"] += 1
        if found := re.search(r'\(copy (\d+), zero-copy (\d+), layer copy (\d+)\).*?(\d+) pool drops', line):
            counters["samples"] += 1
            counters["copy"] += int(found[1]) + int(found[3])
            counters["pool_drops"] += int(found[4])
        if re.search(r'copy scene at|NG display release error|retirement unconfirmed|watcher unavailable', line):
            errors.append((pos, "复制或释放异常"))

    print(path.name, dict(counters))
    if active or held or latched or errors:
        print("未回收", sorted(active), sorted(held), sorted(latched), "异常", errors[:5])
        return False
    return bool(counters["gbm"] and counters["samples"] and not counters["copy"] and not counters["pool_drops"])


if __name__ == "__main__":
    if len(sys.argv) < 2:
        sys.exit("请指定一个或多个从桌面冷启动到停止后的独立会话日志文件")
    sys.exit(0 if all([check(Path(name)) for name in sys.argv[1:]]) else 1)
