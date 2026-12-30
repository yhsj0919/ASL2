// 旧嵌套 KWin 的 xdg configure 是初始像素尺寸，进入 Plasma 后却按
// ceil(scale) 提交缓冲。250% 下 3408px 先缩至 1363px，输入又落到
// 1136px 上。只纠正这种缺少分数比例协议与 viewport 的嵌套顶层窗口。
// 新 KWin 绑定 fractional-scale 时 compositor 会重新配置逻辑尺寸。
const fs = require('node:fs');
const path = require('node:path');
const file = path.join(process.argv[2], 'waylandcomp/src/compositor.c');
let src = fs.readFileSync(file, 'utf8').replace(/\r\n/g, '\n');
if (src.includes('static bool legacy_nested_output(')) process.exit(0);
function replace(before, after) {
    if (src.split(before).length !== 2) throw Error('Unexpected nested compositor anchor: ' + before);
    src = src.replace(before, () => after);
}

replace('static int surface_scale(const struct surface *s) {', `static bool legacy_nested_output(const struct surface *s) {
    return s && s->xdg_toplevel && !s->preferred_scale && !s->fractional_scale &&
           !s->dst_set && !s->src_set &&
           !strcmp(client_name(wl_resource_get_client(s->resource)), "kwin_wayland");
}

static int surface_scale(const struct surface *s) {
    // Keep the submitted buffer in physical pixels, including for hit testing.
    if (legacy_nested_output(s) && s->buffer_scale >= 1 && s->buffer_scale <= 5)
        return 120 * s->buffer_scale;`);
replace('static int scale_to_scene(int value, int scale) {', `// Before its first buffer a legacy nested output expects pixels. Later it
// configures and handles events in logical coordinates, even when it submits
// ceil(scale) to wl_surface. Compare that same scale for late protocol binds.
static int output_coordinate_scale(const struct surface *s) {
    if (legacy_nested_output(s)) {
        if (!s->buf_w) return 120;
        const int requested = session_scene_scale(wl_resource_get_client(s->resource));
        if (s->buffer_scale == (requested + 119) / 120) return requested;
    }
    return surface_scale(s);
}

static int scale_to_scene(int value, int scale) {`);
replace('const int previous_scale = surface_scale(s);', 'const int previous_scale = output_coordinate_scale(s);');
replace(`    const int scale = surface_scale(s);
    const int output_w = scale_to_surface`, `    const int scale = output_coordinate_scale(s);
    const int output_w = scale_to_surface`);
// 2272 无法被 3 整除，不能先除后乘，否则整张纹理会压到 2271 并丢掉最后一行。
replace(`    const int scale = surface_scale(s);
    surface_logical_size(s, w, h);`, `    if (legacy_nested_output(s)) {
        *w = s->buf_w;
        *h = s->buf_h;
        return;
    }
    const int scale = surface_scale(s);
    surface_logical_size(s, w, h);`);
// 输入区域仍按 wl_surface 的协议坐标检查，转发到嵌套桌面时才转换到实际比例。
replace(`    surface_scene_origin(s, &tx, &ty);
    const double inv_scale = 120.0 / surface_scale(s);`, `    surface_scene_origin(s, &tx, &ty);
    const double inv_scale = 120.0 / output_coordinate_scale(s);`);
replace('const double inv_scale = 120.0 / surface_scale(target);',
        'const double inv_scale = 120.0 / output_coordinate_scale(target);');
fs.writeFileSync(file, src);
