#!/bin/bash
# 仅在独立包新建的普通用户空间运行。每次用独立目录，避免复用上轮结果和办公软件配置。
set -euo pipefail
test "$(id -u)" -ne 0
test "$PWD" = "$HOME"
case "${1-}" in
    blender|writer) ;;
    *) echo '用法：qa-creative.sh blender 或 writer' >&2; exit 2 ;;
esac
umask 077
work=$(mktemp -d "$HOME/ng-creative.XXXXXXXX")
cd "$work"
echo "TEST $1 $(id -un) $work"
trap 'echo "FAIL $1 line $LINENO" >&2' ERR

if [ "$1" = writer ]; then
    # 由 Writer 读取原始 UTF-8，转出后由独立的 Poppler 提取文字，核对全部内容。
    # 复用初始化时的文泉驿字体，单独指定配置目录，避免与正在运行的实例交接。
    printf '%s\n' '中文文稿' '本次交付 17 件' '合计 326.50 元' > report.txt
    office=(libreoffice "-env:UserInstallation=file://$work/profile" --headless --norestore)
    timeout -k 5s 30s "${office[@]}" --version
    timeout -k 5s 90s "${office[@]}" --infilter='Text (encoded):UTF8,LF,WenQuanYi Micro Hei,zh-CN' \
        --convert-to pdf:writer_pdf_Export --outdir "$work" report.txt
    test -s report.pdf
    LC_ALL=C pdfinfo report.pdf > report.info
    grep -E '^Pages:[[:space:]]+1[[:space:]]*$' report.info
    pdftotext -enc UTF-8 report.pdf extracted.txt
    # PDF 提取器可插入空格、换页符。除去排版空白，保留中文、数字与标点逐字节比对。
    expected=$(LC_ALL=C tr -d '[:space:]' < report.txt)
    actual=$(LC_ALL=C tr -d '[:space:]' < extracted.txt)
    test "$expected" = "$actual"
    echo "PASS Writer PDF $(stat -c %s report.pdf) bytes $actual"
    exit 0
fi

# 使用两个独立 Blender 进程，避免检查到仍驻留在第一个进程中的场景。
# 先构建带圆角的六棱柱，再从保存文件恢复模型和相机。只验证 CPU 离线渲染。
cat > model.py <<'PY'
import os
import bpy

if "DDNATV_ALLOC_BOOT" in os.environ:
    raise RuntimeError("加载器参数残留")
bpy.ops.wm.read_factory_settings(use_empty=True)
scene = bpy.context.scene
bpy.ops.mesh.primitive_cylinder_add(vertices=6, radius=1.0, depth=0.55)
part = bpy.context.object
part.name = "六棱柱"
edge = part.modifiers.new("圆角", 'BEVEL')
edge.width = 0.075
edge.segments = 3
bpy.ops.object.camera_add(location=(3, -4, 5))
camera = bpy.context.object
camera.rotation_euler = (-camera.location).to_track_quat('-Z', 'Y').to_euler()
camera.data.type = 'ORTHO'
camera.data.ortho_scale = 3.4
scene.camera = camera
bpy.ops.object.light_add(type='POINT', location=(2, -2, 4))
bpy.context.object.data.energy = 700
saved = bpy.ops.wm.save_as_mainfile(filepath=os.path.abspath("model.blend"))
if 'FINISHED' not in saved:
    raise RuntimeError("保存模型失败")
print("BLEND saved", bpy.app.version_string)
PY
cat > render.py <<'PY'
import os
import bpy

scene = bpy.context.scene
part = scene.objects["六棱柱"]
if len(part.data.vertices) != 12 or part.modifiers["圆角"].segments != 3:
    raise ValueError("重开后模型或倒角不一致")
if not scene.camera or scene.camera.data.type != 'ORTHO':
    raise ValueError("重开后相机不一致")
print("BLEND reopened", len(part.data.vertices), "vertices", flush=True)
if not bpy.app.build_options.cycles:
    raise RuntimeError("发行版的 Blender 未编入 Cycles")
scene.render.engine = 'CYCLES'
scene.cycles.device = 'CPU'
scene.cycles.samples = 2
scene.cycles.use_denoising = False
scene.render.resolution_x = 96
scene.render.resolution_y = 64
scene.render.resolution_percentage = 100
scene.render.film_transparent = True
scene.render.image_settings.file_format = 'PNG'
scene.render.image_settings.color_mode = 'RGBA'
scene.render.filepath = os.path.abspath("preview.png")
if 'FINISHED' not in bpy.ops.render.render(write_still=True):
    raise RuntimeError("渲染失败")
image = bpy.data.images.load(scene.render.filepath, check_existing=False)
if tuple(image.size) != (96, 64):
    raise ValueError("输出尺寸不一致")
# 读取落盘 PNG 的中央实体和透明角落，排除整张黑图、空图或错误输出。
center = (32 * 96 + 48) * 4
if image.pixels[3] >= 0.05 or image.pixels[center + 3] <= 0.95:
    raise ValueError("模型和背景透明度不一致")
if max(image.pixels[center:center + 3]) <= 0.01:
    raise ValueError("模型中心像素全黑")
print("BLEND checked PNG 96x64 RGBA")
PY
batch=(blender --background --factory-startup --disable-autoexec --threads 2)
timeout -k 5s 90s "${batch[@]}" --python-exit-code 23 --python model.py
test -s model.blend
timeout -k 5s 120s "${batch[@]}" model.blend --python-exit-code 23 --python render.py
test -s preview.png
echo "PASS Blender Cycles CPU $(stat -c %s model.blend) bytes PNG $(stat -c %s preview.png) bytes"
