const fs = require('node:fs');
const path = require('node:path');
const target = path.join(process.argv[2], 'waylandcomp/src/compositor.c');
let source = fs.readFileSync(target, 'utf8');

function patch(anchor, updated) {
    if (source.includes(updated)) return;
    if (!source.includes(anchor)) throw Error('Resize patch anchor missing: ' + anchor);
    source = source.replace(anchor, updated);
}

patch('    xdg_surface_send_configure(s->xdg_surface, wl_display_next_serial(g_display));',
`    const uint32_t serial = wl_display_next_serial(g_display);
    xdg_surface_send_configure(s->xdg_surface, serial);
    if (getenv("NG_PRESENT_FENCE_TRACE"))
        droiddeck_log("display", "NG configure serial=%u logical=%dx%d ns=%lld",
                      serial, width, height, (long long)now_ns());`);
patch('static void xdg_surface_ack_configure(struct wl_client *c, struct wl_resource *r, uint32_t serial) {}',
`static void xdg_surface_ack_configure(struct wl_client *c, struct wl_resource *r, uint32_t serial) {
    if (getenv("NG_PRESENT_FENCE_TRACE"))
        droiddeck_log("display", "NG configure ack serial=%u ns=%lld", serial, (long long)now_ns());
}`);

if (!source.includes('static bool can_keep_resize_layer(void)')) patch(`static void render_scene(void) {
    /* Keep the last presented frame and input map while resize is in flight.
     * Bound the wait for clients that cannot match the configured size. */
    if (g_resize_deadline_ns) {
        if (now_ns() < g_resize_deadline_ns && !resize_frame_ready()) {
            schedule_render();
            return;
        }
        g_resize_deadline_ns = 0;
    }`,
`static bool can_keep_resize_layer(void) {
    if (!getenv("NG_FUSION_RESIZE_DIRECT") || !g_zero_copy || g_desktop ||
        atomic_load(&g_stream_on) || atomic_load(&g_cursor_composite) || g_bfi_running ||
        vkp_effects_active() || vkp_framegen_active() || vkp_cardboard_active() ||
        vkp_quest_layer_presentation() || wl_list_length(&g_toplevels) != 1)
        return false;
    struct surface *root = wl_container_of(g_toplevels.next, root, toplevel_link);
    int w, h;
    surface_size(root, &w, &h);
    return root->mapped && !root->parent && !root->host_detached && !natural_toplevel(root) &&
           w == g_scene_w && h == g_scene_h && (w != g_configured_w || h != g_configured_h) &&
           root->dmabuf_buf && ahb_swapchain_has_ahb(root->dmabuf_buf) &&
           ahb_swapchain_ahb_format(root->dmabuf_buf) == 5u;
}

static void render_scene(void) {
    bool retaining_resize = false;
    if (g_resize_deadline_ns) {
        if (now_ns() < g_resize_deadline_ns && !resize_frame_ready()) {
            if (!can_keep_resize_layer()) {
                schedule_render();
                return;
            }
            retaining_resize = true;
        } else {
            g_resize_deadline_ns = 0;
        }
    }`);

patch('    if (li >= 0 || ls) {\n        vkp_apply_window_request();',
`    if (retaining_resize && (li < 0 || !ls || pass_on || hdr_route)) {
        free(hs.is_hdr);
        free(dl.d);
        schedule_render();
        return;
    }
    if (li >= 0 || ls) {
        vkp_apply_window_request();`);
if (!source.includes('        if (retaining_resize && r != 0)')) patch('        if (!fg_pass && generated >= 0 && r != 0 && li >= 0 && !desktop_alpha)',
`        if (retaining_resize && r != 0) {
            free(hs.is_hdr);
            free(dl.d);
            schedule_render();
            return;
        }
        if (retaining_resize && getenv("NG_PRESENT_FENCE_TRACE"))
            droiddeck_log("display", "NG prior-size direct %dx%d output=%dx%d ns=%lld",
                          w, h, g_configured_w, g_configured_h, (long long)now_ns());
        if (!fg_pass && generated >= 0 && r != 0 && li >= 0 && !desktop_alpha)`);

source = source.replace('           (!getenv("NG_FUSION_RESIZE_PRIOR_ONLY") || w != g_configured_w || h != g_configured_h) &&\n', '');
patch('           w == g_scene_w && h == g_scene_h && (w != g_configured_w || h != g_configured_h) &&',
`           ((w == g_scene_w && h == g_scene_h) ||
            (w == g_configured_w && h == g_configured_h)) &&`);
patch('            droiddeck_log("display", "NG prior-size direct %dx%d output=%dx%d ns=%lld",\n                          w, h, g_configured_w, g_configured_h, (long long)now_ns());',
`            droiddeck_log("display", "NG %s-size direct %dx%d output=%dx%d ns=%lld",
                          w == g_configured_w && h == g_configured_h ? "matching" : "prior",
                          w, h, g_configured_w, g_configured_h, (long long)now_ns());`);

fs.writeFileSync(target, source);
