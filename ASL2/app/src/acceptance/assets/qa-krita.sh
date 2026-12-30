#!/bin/bash
# 在独立验收空间的普通用户下运行，依赖 krita、python3-pil 和 coreutils。
set -euo pipefail
test "$(id -u)" -ne 0
umask 077
work=$(mktemp -d "$HOME/ng-krita.XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
trap 'echo "FAIL Krita line $LINENO" >&2' ERR
cd "$work"
echo "TEST Krita $(id -un) OpenRaster"

# 仅写图层，不附预先合成的平面图，确保导出必须处理图层顺序、偏移和透明区域。
python3 - <<'PY'
from io import BytesIO
from zipfile import ZipFile
from PIL import Image

base = Image.new("RGBA", (96, 64), (0, 0, 255, 255))
frame = Image.new("RGBA", (48, 32), (255, 0, 0, 255))
frame.paste((0, 0, 0, 0), (16, 8, 32, 24))
with ZipFile("layers.ora", "w") as ora:
    ora.writestr("mimetype", "image/openraster")
    ora.writestr("stack.xml", """<image version="0.0.2" w="96" h="64">
      <stack>
        <layer name="Frame" src="data/frame.png" x="24" y="16" opacity="1.0" visibility="visible" composite-op="svg:src-over"/>
        <layer name="Base" src="data/base.png" x="0" y="0" opacity="1.0" visibility="visible" composite-op="svg:src-over"/>
      </stack>
    </image>""")
    for name, layer in [("frame", frame), ("base", base)]:
        out = BytesIO()
        layer.save(out, format="PNG")
        ora.writestr("data/" + name + ".png", out.getvalue())
PY

# 仅本次导出使用离屏 Qt 和临时用户配置，不影响融合窗口的渲染设置。
mkdir runtime
QT_QPA_PLATFORM=offscreen XDG_RUNTIME_DIR="$work/runtime" XDG_CONFIG_HOME="$work/config" \
    XDG_DATA_HOME="$work/data" XDG_CACHE_HOME="$work/cache" XDG_STATE_HOME="$work/state" \
    timeout -k 5s 90s krita --nosplash "$work/layers.ora" --export --export-filename "$work/result.png"
test -s result.png

# 从导出文件逐像素检查蓝底、红框和中央镂空。只接受色彩转换的微小舍入误差。
python3 - <<'PY'
from PIL import Image

with Image.open("result.png") as result:
    if result.format != "PNG" or result.size != (96, 64):
        raise ValueError((result.format, result.size))
    pixels = result.convert("RGBA").load()
    for y in range(64):
        for x in range(96):
            outer = 24 <= x < 72 and 16 <= y < 48
            hole = 40 <= x < 56 and 24 <= y < 40
            expected = (255, 0, 0, 255) if outer and not hole else (0, 0, 255, 255)
            actual = pixels[x, y]
            if max(abs(a - b) for a, b in zip(actual, expected)) > 2:
                raise ValueError(f"pixel ({x},{y}): {actual} != {expected}")
PY
echo "PASS Krita OpenRaster 2 layers -> PNG 96x64 6144 pixels $(stat -c %s result.png) bytes"
