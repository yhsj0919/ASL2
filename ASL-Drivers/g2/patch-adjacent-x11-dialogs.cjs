const fs = require('node:fs');
const path = require('node:path');
const target = path.join(process.argv[2], 'waylandcomp/src/compositor.c');
let source = fs.readFileSync(target, 'utf8').replace(/\r\n/g, '\n');
// 0019 将弹窗角色和是否请求服务端装饰分开传递。保留旧 dialog 的自然
// 尺寸路径，不能因为请求关闭按钮就按普通根窗先配置成全屏。
const frame = '        s->x11_server_frame = id && !strcmp(id, "org.asl.Xwayland.server-frame");';
const role = '    if (s && id && !strcmp(id, "org.asl.Xwayland.dialog")) {';
const framedRole = `    if (s && id && (!strcmp(id, "org.asl.Xwayland.dialog") ||
                    !strcmp(id, "org.asl.Xwayland.dialog.server-frame"))) {
        s->x11_server_frame = !strcmp(id, "org.asl.Xwayland.dialog.server-frame");`;
if (!source.includes(framedRole)) {
    if (!source.includes(frame) || !source.includes(role)) throw Error('X11 dialog frame anchor missing');
    source = source.replace(role, framedRole);
}
const original = `static bool independent_dialog(struct surface *s) {
    if (g_desktop || !s->xdg_toplevel || !s->parent || !s->has_content || s->startup_dialog)
        return false;`;
// 既支持从归档构建，也支持重复使用上一版已打补丁的构建目录。
const previous = `static bool independent_dialog(struct surface *s) {
    if (g_desktop || !s->xdg_toplevel || !s->parent || !s->has_content)
        return false;
    /* The adjacent X11 host has a separate output for every XDG toplevel.`;
const replacement = `/* WM_TRANSIENT_FOR can name an unmapped group leader. Xwayland then
 * reports an explicit dialog without an xdg parent. A lone initial dialog
 * is visible in the main scene. Once a root of this same Xwayland client
 * gets its own Android output the scene is hidden, so host the dialog too.
 * Never infer a parent by size, title, or a different client's windows. */
static bool x11_has_host_root(const struct surface *dialog) {
    struct surface *root;
    wl_list_for_each(root, &g_toplevels, toplevel_link) {
        if (root != dialog && root->asl2_x11_window && independent_root(root) &&
            wl_resource_get_client(root->resource) == wl_resource_get_client(dialog->resource))
            return true;
    }
    return false;
}

static bool independent_dialog(struct surface *s) {
    if (g_desktop || !s->xdg_toplevel || !s->has_content)
        return false;
    /* Keep the same host through late set_parent or a transient root unmap. */
    if (s->startup_dialog && s->dialog_host) return true;
    /* The adjacent X11 host has a separate output for every XDG toplevel.
     * XDG popups still belong to the parent output. */
    if ((!s->parent && s->startup_dialog && x11_has_host_root(s)) ||
        (s->parent && getenv("NG_ADJACENT_X11_DIALOGS") &&
         (s->asl2_x11_window || s->parent->asl2_x11_window))) {
        if (!s->dialog_host) {
            s->dialog_host = true;
            s->dialog_host_since = now_ns();
        }
        return true;
    }
    if (!s->parent || s->startup_dialog) return false;`;
if (!source.includes(replacement)) {
    const end = '    if (s->startup_dialog) return false;';
    const start = source.indexOf(previous);
    const finish = source.indexOf(end, start);
    if (source.includes(original)) source = source.replace(original, replacement);
    else if (start >= 0 && finish > start && finish < source.indexOf('\n}', start))
        source = source.slice(0, start) + replacement + source.slice(finish + end.length);
    else throw Error('X11 dialog classification anchor missing');
}
const unmapAnchor = 'static void unmap_toplevel(struct surface *s) {\n    if (!s->mapped) return;\n    s->mapped = 0;';
const unmapReplacement = unmapAnchor + `
    if (s->startup_dialog && s->dialog_host) {
        /* An unmapped surface leaves g_toplevels before Android detaches
         * its view. Retire through the normal fence path here. A remap on
         * the same xdg_toplevel needs a fresh id even between host polls,
         * so late input, close and surface callbacks cannot target it. */
        retire_host(s);
        s->host_detached = s->dialog_host = false;
        s->host_width = s->host_height = 0;
        if (s->xdg_toplevel) {
            if (++g_next_toplevel_id == 0) ++g_next_toplevel_id;
            s->toplevel_id = g_next_toplevel_id;
        }
    }`;
if (!source.includes(unmapReplacement)) {
    if (!source.includes(unmapAnchor)) throw Error('X11 dialog unmap anchor missing');
    source = source.replace(unmapAnchor, unmapReplacement);
}
const closeAnchor = 'if (s->toplevel_id != id || s->parent) continue;\n        request_toplevel_close(s);';
const closeReplacement = 'if (s->toplevel_id != id || (s->parent && !s->dialog_host)) continue;\n        request_toplevel_close(s);';
if (!source.includes(closeReplacement)) {
    if (!source.includes(closeAnchor)) throw Error('X11 dialog close anchor missing');
    source = source.replace(closeAnchor, closeReplacement);
}
fs.writeFileSync(target, source);
