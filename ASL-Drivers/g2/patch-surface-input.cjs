// Follow the same tree and stacking order as add_tree. A visible wl_subsurface
// can own a control or be a completely input-transparent overlay.
const fs = require('node:fs');
const path = require('node:path');
const target = path.join(process.argv[2], 'waylandcomp/src/compositor.c');
let source = fs.readFileSync(target, 'utf8').replace(/\r\n/g, '\n');
if (source.includes('static struct surface *input_tree_at(')) process.exit(0);
function replace(from, to) {
    if (source.split(from).length !== 2) throw Error('Missing or ambiguous input anchor: ' + from);
    source = source.replace(from, to);
}
function block(first, after, value) {
    const start = source.indexOf(first);
    const end = source.indexOf(after, start);
    if (start < 0 || end < 0) throw Error('Missing input block: ' + first);
    source = source.slice(0, start) + value + '\n\n' + source.slice(end);
}

replace('struct surface {', `struct input_rect { int32_t x, y, width, height; bool add; };
struct surface {
    struct wl_array input_rects, pending_input_rects;
    bool has_input_region, pending_has_input_region, pending_input_set;`);
replace('struct region { int set, exact; int x, y, w, h; };',
`struct region { int set, exact; int x, y, w, h; };
// Keep the existing bounds as the first field for opacity and constraints.
struct region_resource { struct region bounds; struct wl_array rects; };

static void record_rect(struct wl_client *c, struct wl_resource *r,
                        int32_t x, int32_t y, int32_t w, int32_t h, bool add) {
    struct region_resource *rg = wl_resource_get_user_data(r);
    struct input_rect *op = wl_array_add(&rg->rects, sizeof(*op));
    if (!op) { wl_client_post_no_memory(c); return; }
    *op = (struct input_rect){ x, y, w, h, add };
}`);
replace('if (!rg->set) { rg->x = x;', `record_rect(c, r, x, y, w, h, true);
    if (!rg->set) { rg->x = x;`);
replace('if (rg && w > 0 && h > 0) rg->exact = 0;', `if (rg && w > 0 && h > 0) {
        record_rect(c, r, x, y, w, h, false);
        rg->exact = 0;
    }`);
replace('static void region_resource_destroy(struct wl_resource *r) { free(wl_resource_get_user_data(r)); }',
`static void region_resource_destroy(struct wl_resource *r) {
    struct region_resource *rg = wl_resource_get_user_data(r);
    wl_array_release(&rg->rects);
    free(rg);
}`);
replace(`wl_resource_set_implementation(reg, &region_impl, calloc(1, sizeof(struct region)),
                                   region_resource_destroy);`, `struct region_resource *rg = calloc(1, sizeof(*rg));
    if (!rg) { wl_resource_destroy(reg); wl_client_post_no_memory(c); return; }
    wl_array_init(&rg->rects);
    wl_resource_set_implementation(reg, &region_impl, rg, region_resource_destroy);`);

block('static void surface_set_input(', 'static void send_toplevel_configure(',
`static void surface_set_input(struct wl_client *c, struct wl_resource *r,
                              struct wl_resource *region) {
    struct surface *s = wl_resource_get_user_data(r);
    struct region_resource *rg = region ? wl_resource_get_user_data(region) : NULL;
    // The client can destroy or modify the region before wl_surface.commit.
    s->pending_input_rects.size = 0;
    if (rg && rg->rects.size && wl_array_copy(&s->pending_input_rects, &rg->rects) < 0) {
        wl_client_post_no_memory(c);
        return;
    }
    s->pending_has_input_region = rg != NULL;
    s->pending_input_set = true;
}`);
replace('if (s->pending_opaque_set) {', `if (s->pending_input_set) {
        struct wl_array old = s->input_rects;
        s->input_rects = s->pending_input_rects;
        s->pending_input_rects = old;
        s->has_input_region = s->pending_has_input_region;
        s->pending_input_set = false;
    }
    if (s->pending_opaque_set) {`);
replace('wl_list_init(&s->children);', `wl_array_init(&s->input_rects);
    wl_array_init(&s->pending_input_rects);
    wl_list_init(&s->children);`);
replace('retire_host(s);\n    free(s);', `retire_host(s);
    wl_array_release(&s->input_rects);
    wl_array_release(&s->pending_input_rects);
    free(s);`);

block('static struct surface *popup_at(', 'static void surface_scene_origin(',
`static bool accepts_input(const struct surface *s, double x, double y) {
    int w, h;
    surface_size(s, &w, &h);
    if (x < 0 || y < 0 || x >= w || y >= h) return false;
    if (!s->has_input_region) return true;  // NULL resets the region to infinite.
    const double inv_scale = 120.0 / surface_scale(s);
    x *= inv_scale;
    y *= inv_scale;
    // The last add/subtract covering the point decides membership. A supplied
    // empty region receives no events, including on a full-output buffer.
    const struct input_rect *rects = s->input_rects.data;
    for (size_t n = s->input_rects.size / sizeof(*rects); n; n--) {
        const struct input_rect *op = &rects[n - 1];
        if (x >= op->x && y >= op->y && x - op->x < op->width && y - op->y < op->height)
            return op->add;
    }
    return false;
}

static struct surface *input_tree_at(struct surface *s, double x, double y, unsigned depth) {
    if (depth > 8 || !s->has_content) return NULL;
    // Reverse of add_tree: children above, parent, children below. Children
    // need not be inside the parent's input region or even its bounds.
    for (int below = 0; below <= 1; below++) {
        struct surface *child;
        wl_list_for_each_reverse(child, &s->children, child_link) {
            if (child->below_parent != below || !in_parent_scene(child)) continue;
            struct surface *hit = input_tree_at(child, x - surface_child_offset(child, 0),
                                               y - surface_child_offset(child, 1), depth + 1);
            if (hit) return hit;
        }
        if (!below && accepts_input(s, x, y)) return s;
    }
    return NULL;
}

static struct surface *toplevel_at(double x, double y) {
    struct surface *s;
    wl_list_for_each_reverse(s, &g_toplevels, toplevel_link) {
        if (g_input_root ? s != g_input_root : (s->parent || s->host_detached)) continue;
        struct surface *hit = input_tree_at(s, x - (s->placed ? s->x : 0),
                                           y - (s->placed ? s->y : 0), 0);
        if (hit) return hit;
    }
    return NULL;
}`);
block('static int is_xdg_popup(', 'static void pointer_input(',
`static struct surface *input_keyboard_owner(struct surface *s) {
    // Deliver pointer events in child coordinates but keep keyboard/IME
    // focus on the owning window. An xdg_popup preserves existing focus.
    while (s && s->subsurface) {
        if (!strcmp(wl_resource_get_class(s->subsurface), "xdg_popup")) return NULL;
        s = s->parent;
    }
    return s;
}`);
replace('if (!is_xdg_popup(target)) g_key_target = target;',
`struct surface *owner = input_keyboard_owner(target);
                if (owner) g_key_target = owner;`);
replace(`struct surface *clicked = toplevel_at(g_ptr_x, g_ptr_y);
        // A popup receives pointer events without taking focus from the owner's keyboard.
        if (clicked && !is_xdg_popup(clicked)) {`,
`struct surface *clicked = input_keyboard_owner(toplevel_at(g_ptr_x, g_ptr_y));
        if (clicked) {`);
fs.writeFileSync(target, source);
