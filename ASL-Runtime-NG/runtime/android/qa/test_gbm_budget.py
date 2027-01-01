"""在独立验收包 G2 桌面的客体终端中运行。只调整测试子进程的环境。"""
import os
import subprocess
import sys

PARENT = "NG_GBM_DUAL_PARENT"
DEPTH = "PANVK_KBASE_MAX_INFLIGHT"
BASE = {PARENT: str(os.getpid()), "VK_ICD_FILENAMES": "/opt/ng-graphics/g2.json",
        "GALLIUM_DRIVER": "zink"}

def check(expected, **changes):
    child = os.environ.copy()
    for key in ("VK_DRIVER_FILES", "LIBGL_ALWAYS_SOFTWARE"):
        child.pop(key, None)
    child.update(BASE)
    child.update(changes)
    code = f"""
import os,subprocess
assert os.environ.get('{DEPTH}') == {expected!r}, os.environ.get('{DEPTH}')
applied = os.environ.get('{PARENT}') == 'applied'
assert applied == {expected == '4' and DEPTH not in changes}
lines = subprocess.check_output(['/usr/bin/env', '-0'], text=True).split('\\0')
values = dict(line.split('=', 1) for line in lines if '=' in line)
assert '{PARENT}' not in values
assert values.get('{DEPTH}') == {changes.get(DEPTH)!r}
"""
    subprocess.run([sys.executable, "-c", code], env=child, check=True)

if __name__ == "__main__":
    assert PARENT not in os.environ and DEPTH not in os.environ, "unexpected inherited settings"
    check("4")
    check("6", PANVK_KBASE_MAX_INFLIGHT="6")
    check("4", PANVK_KBASE_MAX_INFLIGHT="4")
    check(None, NG_GBM_DUAL_PARENT="0")
    check(None, VK_DRIVER_FILES="/opt/ng-graphics/other.json")
    check(None, LIBGL_ALWAYS_SOFTWARE="1")
    check(None, GALLIUM_DRIVER="llvmpipe")
    print("PASS: nested GBM submit budget")
