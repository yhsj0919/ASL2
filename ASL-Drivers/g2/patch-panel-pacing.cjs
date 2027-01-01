// 双屏真机诊断使用 inode 跟踪小缓冲，不能从文件尺寸猜测光标或纹理。
module.exports = function patchPanelPacing(p) {
    p('static void send_buffer_release_at(struct wl_resource *buffer, int line) {', `
static void ng_small_trace(struct wl_resource *buffer, const char *op, int role) {
    if (!buffer) return;
    struct dmabuf_buffer *db = get_dmabuf(buffer);
    if (!db || db->width > 128 || db->height > 128 || !getenv("NG_PRESENT_FENCE_TRACE")) return;
    struct stat st;
    if (!fstat(db->fd[0], &st))
        droiddeck_log("resource", "NG small %s %dx%d inode=%llu role=%d id=%u", op,
            db->width, db->height, (unsigned long long)st.st_ino, role, wl_resource_get_id(buffer));
}
static void send_buffer_release_at(struct wl_resource *buffer, int line) {`);
    p('buf_trace_release(buffer, line); wl_buffer_send_release(buffer);',
        'ng_small_trace(buffer, "release", line); buf_trace_release(buffer, line); wl_buffer_send_release(buffer);');
    p('buf_trace_attach(buffer);', 'buf_trace_attach(buffer);\n        ng_small_trace(buffer, s->role == ROLE_CURSOR ? "cursor" : "commit", s->role);');
    p('cursor_publish_buffer(s, buffer);\n        send_buffer_release(buffer);',
      'ng_small_trace(buffer, "pointer", s->role);\n        cursor_publish_buffer(s, buffer);\n        send_buffer_release(buffer);');

    // 嵌套桌面会把未改变的指针图像去重。若上屏后立刻 release，
    // 下一次 EGL 会选中同一槽，而未 attach 的槽等不到新的 release。
    // 保留当前 DMA 图像到替换或销毁，沿用原 idle listener，不额外 dup。
    p('o != except && o->dmabuf == buffer', 'o != except && (o->dmabuf == buffer || o->idle_buffer == buffer)');
    p('struct wl_resource *buffer = surface_take_idle(s);\n    if (buffer) send_buffer_release(buffer);',
        'struct wl_resource *buffer = surface_take_idle(s);\n    if (buffer && !buffer_shown_elsewhere(buffer, s)) send_buffer_release(buffer);');
    p('    surface_take_idle(s);\n    surface_forget_idle_px(s);', '    surface_drop_idle(s);');
    p('        surface_drop_idle(s);\n        buf_trace_attach(buffer);',
      '        if (buffer && buffer == s->idle_buffer) surface_take_idle(s);\n        else surface_drop_idle(s);\n        buf_trace_attach(buffer);');
    for (const indent of ['        ', '                ']) {
        p('cursor_publish_buffer(s, buffer);\n'+indent+'send_buffer_release(buffer);',
            'cursor_publish_buffer(s, buffer);\n'+indent+'if (ng_ext_w && get_dmabuf(buffer)) surface_hold_idle(s, buffer);\n'+indent+'else send_buffer_release(buffer);');
    }

    // 部分客户端在同批请求中先 commit 后 set_cursor，只换热点时复用已读像素。
    p('s->role = ROLE_CURSOR;\n    g_cursor_surface = s;',
        'const bool reuse_cursor = s->role == ROLE_CURSOR && s == g_cursor_shown && s->idle_buffer && get_dmabuf(s->idle_buffer);\n    s->role = ROLE_CURSOR;\n    g_cursor_surface = s;');
    p('struct wl_resource *buffer = surface_take_idle(s);\n    if (buffer) {',
        'struct wl_resource *buffer = reuse_cursor ? NULL : surface_take_idle(s);\n    if (buffer) {');

    // 两个输出不共用 VSYNC。副屏同一批 Wayland 消息合并一次，在事件循环
    // idle 提交，避免被主屏限流或在一次子表面提交的中途读取尚未成帧的树。
    p('static bool ng_panel_detached, ng_wait_panel_buffer;', `static bool ng_panel_detached, ng_wait_panel_buffer;
static struct wl_event_source *ng_panel_idle;
static bool ng_panel_only, ng_panel_busy;
extern unsigned ng_panel_pending(struct sc_window_output *panel);
static bool ng_schedule_panel(struct surface *s);`);
    p('if (video_commit) g_video_commit_pending = true;', `if (video_commit) g_video_commit_pending = true;
    else if (ng_second(s) && ng_schedule_panel(s)) return;`);
    p('wl_list_for_each(s, &g_surfaces, link) fire_frames(&s->frames);',
      'wl_list_for_each(s, &g_surfaces, link) if (!(ng_panel_idle || ng_panel_busy) || !ng_second(s)) fire_frames(&s->frames);');
    p('        fire_frames(&s->frames);\n        feedback_discard_all(&s->feedback);',
      '        if ((ng_panel_idle || ng_panel_busy) && ng_second(s)) continue;\n        fire_frames(&s->frames);\n        feedback_discard_all(&s->feedback);');
    // 主屏渲染也可能进入 present_hosts。两个入口使用同一个副屏队列上限。
    p('static void present_hosts(void) {\n    collect_hosts();',
      'static void present_hosts(void) {\n    ng_panel_busy = false;\n    collect_hosts();');
    p('        if (!s->host_output || s->host_margin != margin) continue;', `        if (!s->host_output || s->host_margin != margin) continue;
        if (ng_second(s) && ng_panel_pending(s->host_output) >= 3) {
            ng_panel_busy = true;
            if (s->host_presented && snapshot_index < written) controls[snapshot_index] |= 4;
            schedule_render();
            continue;
        }`);
    p('        if (independent_dialog(s)) count++;', `        if (independent_dialog(s)) count++;
    if (ng_panel_only) count = 0;`);
    p('size_t written = 0;\n    wl_list_for_each(s, &g_toplevels, toplevel_link) {', `size_t written = 0;
    wl_list_for_each(s, &g_toplevels, toplevel_link) {
        if (ng_panel_only && !ng_second(s)) continue;`);
    p('    pthread_mutex_lock(&g_hosts_lock);\n    clear_host_snapshot();\n    g_host_ids = ids;', `    if (ng_panel_only) return;
    pthread_mutex_lock(&g_hosts_lock);
    clear_host_snapshot();
    g_host_ids = ids;`);
    p('extern int vkp_render_with_source_fence(int w,', `
extern int64_t ng_panel_tick(struct sc_window_output *panel, int64_t now, int64_t period);
static void ng_flush_panel(void *unused) {
    ng_panel_idle = NULL;
    if (ng_panel_detached || ng_wait_panel_buffer) return;
    struct surface *s;
    struct surface *root = NULL;
    wl_list_for_each(s, &g_surfaces, link) if (ng_second(s)) {
        if (!s->parent) root = s;
        s->drawn = 0;
    }
    if (!root || !root->ng_panel_dirty) return;
    if (!root->host_output) {
        schedule_render();
        return;
    }
    ng_panel_only = true;
    present_hosts();
    ng_panel_only = false;
    if (ng_panel_busy) return;
    if (root->ng_panel_dirty || !root->host_presented) {
        schedule_render();
        return;
    }
    const int64_t t = ng_panel_tick(root->host_output, now_ns(), 1000000000000LL/ng_ext_mhz);
    wl_list_for_each(s, &g_surfaces, link) if (ng_second(s)) {
        if (s->drawn) feedback_present_all(&s->feedback, t, (uint32_t)(1000000000000LL/ng_ext_mhz));
        else g_pace.undrawn += feedback_discard_all(&s->feedback);
        fire_frames(&s->frames);
    }
    wl_display_flush_clients(g_display);
}
static bool ng_schedule_panel(struct surface *s) {
    if (ng_panel_detached || ng_wait_panel_buffer || !asl2_desktop_direct ||
        !g_zero_copy || g_fps_limit || g_resize_deadline_ns || atomic_load(&g_stream_on) ||
        vkp_framegen_active() || g_bfi_running || ng_ext_mhz <= 0) return false;
    while (s->parent) s = s->parent;
    if (!s->host_output || !s->host_presented) return false;
    if (!ng_panel_idle)
        ng_panel_idle = wl_event_loop_add_idle(wl_display_get_event_loop(g_display), ng_flush_panel, NULL);
    return ng_panel_idle != NULL;
}
extern int vkp_render_with_source_fence(int w,`);
    p('g_render_idle, g_frame_timer, g_fallback_timer, g_stats_timer,', 'ng_panel_idle, g_render_idle, g_frame_timer, g_fallback_timer, g_stats_timer,');
    p('g_render_idle = g_frame_timer = g_fallback_timer =', 'ng_panel_idle = g_render_idle = g_frame_timer = g_fallback_timer =');
};
