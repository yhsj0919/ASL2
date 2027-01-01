// 在 patch-dual-panel.cjs 后应用。KWin 的两个嵌套输出来自同一个客户端。
// wl_pointer 隐式抓取一直保持到松键，跨屏时向原 surface 发送允许越界的
// 逻辑坐标。直接 leave/enter 或清空 g_grab 会导致拖动在拼接处中断。
const fs = require('node:fs'), path = require('node:path');
const file = path.join(process.argv[2], 'waylandcomp/src/compositor.c');
let src = fs.readFileSync(file, 'utf8').replace(/\r\n/g, '\n');
if (src.includes('/* NG_PANEL_GRAB */')) process.exit(0);
function replace(key, value) {
    if (src.split(key).length !== 2) throw Error('compositor.c anchor ' + key);
    src = src.replace(key, () => value);
}
const pointer = 'static void pointer_input(double x, double y, int relative, uint32_t button, int pressed) {';
replace(pointer, `/* NG_PANEL_GRAB */
static struct surface *find_host_root(uint32_t id);
static void ng_drag_coordinates(double *x, double *y) {
    if (!ng_ext_w || !g_grab) return;
    struct surface *origin = g_grab;
    while (origin->parent) origin = origin->parent;
    const bool from_panel = ng_second(origin);
    const bool on_panel = ng_second(g_input_root);
    if (from_panel == on_panel) return;
    struct surface *primary = find_host_root(1);
    struct surface *panel = find_host_root(2);
    if (!primary || !panel || !panel->host_presented ||
        origin != (from_panel ? panel : primary) ||
        wl_resource_get_client(primary->resource) != wl_resource_get_client(panel->resource)) return;
    // 双屏默认右接、顶部对齐。先换算至 KWin 全局逻辑坐标，再回到抓取窗口的
    // 像素坐标。surface_input_position 仍负责子表面偏移和最终的 wl_fixed 转换。
    const double main_scale = output_coordinate_scale(primary) / 120.0;
    const double panel_scale = output_coordinate_scale(panel) / 120.0;
    const double seam = ceil(g_client_output_w / main_scale);
    const double ratio = from_panel ? panel_scale / main_scale : main_scale / panel_scale;
    *x = *x * ratio + (from_panel ? -seam * panel_scale : seam * main_scale);
    *y *= ratio;
    g_input_root = from_panel ? panel : NULL;
}

${pointer}
    if (!relative && !button) ng_drag_coordinates(&x, &y);`);
// 原先按下动作走相对位移 0，会将大于内屏尺寸的副屏坐标截断到内屏边缘。
replace('pointer_input(0, 0, 1, button, pressed);',
        'if (ng_second(g_input_root)) pointer_input(g_ptr_x, g_ptr_y, 0, button, pressed);\n        else pointer_input(0, 0, 1, button, pressed);');
fs.writeFileSync(file, src);
