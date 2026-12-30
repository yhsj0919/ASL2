// 只更新合成器构建副本。GTK 4 以 wl_keyboard.enter 确认活动窗口，
// 仅发送 xdg_toplevel.activated 会令相机等应用等到第一次点击才启动。
const fs = require('node:fs');
const path = require('node:path');
const target = path.join(process.argv[2], 'waylandcomp/src/compositor.c');
let source = fs.readFileSync(target, 'utf8').replace(/\r\n/g, '\n');
if (source.includes('/* NG initial keyboard focus */')) process.exit(0);
function replace(from, to) {
    if (source.split(from).length !== 2) throw Error('Unexpected focus anchor ' + from);
    source = source.replace(from, to);
}
replace('static void map_toplevel(struct surface *s) {',
`static void keyboard_focus(struct wl_resource *target);
static void map_toplevel(struct surface *s) {`);
replace('    if (!g_desktop) g_key_target = s;', `    if (!g_desktop) {
        /* NG initial keyboard focus */
        const bool initial = !g_key_target || !g_key_target->mapped;
        g_key_target = s;
        // Do not steal focus when another window or a dialog is already active.
        if (initial) keyboard_focus(s->resource);
    }`);
replace('        wl_keyboard_send_repeat_info(k, 25, 500);', `        wl_keyboard_send_repeat_info(k, 25, 500);
    // A late seat binding must receive the keymap before enter.
    if (!g_desktop && g_key_target && g_key_target->mapped &&
        wl_resource_get_client(g_key_target->resource) == c &&
        g_key_target->xdg_toplevel && wl_list_length(&g_toplevels) == 1)
        keyboard_focus(g_key_target->resource);`);
fs.writeFileSync(target, source);
