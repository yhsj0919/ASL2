const fs = require('node:fs');
const path = require('node:path');
const target = path.join(process.argv[2], 'waylandcomp/src/compositor.c');
let source = fs.readFileSync(target, 'utf8');
const original = `static bool independent_dialog(struct surface *s) {
    if (g_desktop || !s->xdg_toplevel || !s->parent || !s->has_content || s->startup_dialog)
        return false;`;
const replacement = `static bool independent_dialog(struct surface *s) {
    if (g_desktop || !s->xdg_toplevel || !s->parent || !s->has_content)
        return false;
    /* The adjacent X11 host has a separate output for every XDG toplevel.
     * XDG popups still belong to the parent output. */
    if (getenv("NG_ADJACENT_X11_DIALOGS") &&
        (s->asl2_x11_window || s->parent->asl2_x11_window)) {
        if (!s->dialog_host) {
            s->dialog_host = true;
            s->dialog_host_since = now_ns();
        }
        return true;
    }
    if (s->startup_dialog) return false;`;
if (!source.includes(replacement)) {
    if (!source.includes(original)) throw Error('X11 dialog classification anchor missing');
    source = source.replace(original, replacement);
}
const closeAnchor = 'if (s->toplevel_id != id || s->parent) continue;\n        request_toplevel_close(s);';
const closeReplacement = 'if (s->toplevel_id != id || (s->parent && !s->dialog_host)) continue;\n        request_toplevel_close(s);';
if (!source.includes(closeReplacement)) {
    if (!source.includes(closeAnchor)) throw Error('X11 dialog close anchor missing');
    source = source.replace(closeAnchor, closeReplacement);
}
fs.writeFileSync(target, source);
