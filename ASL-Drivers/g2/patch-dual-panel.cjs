// 双输出仅在宿主显式请求扩展时启用。每个输出分别持有 SurfaceControl、
// 当前缓冲令牌及释放回调，不把主屏的几何变换和栅栏借给另一块屏。
const fs = require('node:fs'), path = require('node:path');
function edit(file, apply) {
    const target = path.join(process.argv[2], 'waylandcomp/src', file);
    let src = fs.readFileSync(target,'utf8').replace(/\r\n/g,'\n');
    if (src.includes('/* NG_DUAL_PANEL */')) return;
    apply((key, value) => {
        if (src.split(key).length !== 2) throw Error(file+' anchor '+key);
        src = src.replace(key, () => value);
    });
    fs.writeFileSync(target,'/* NG_DUAL_PANEL */\n'+src);
}
edit('sc_layer.c', p => {
    // 热接入时嵌套合成器可将一个小窗口直接放在单像素黑色底面上。
    // 仅当合成树已经验证该底面时，复用只读的纯色 AHB，独立于内屏的底面。
    p('struct sc_window_output {\n    struct layer layer;', `struct sc_window_output {
    ASurfaceControl *ng_backdrop;
    struct layer layer;`);
    p('    retire_sc(&output->layer);', `    retire_sc(&output->layer);
    if (output->ng_backdrop) {
        ASurfaceTransaction *tx = api.txCreate();
        if (tx) {
            retire_ops(tx, output->ng_backdrop);
            api.txApply(tx);
            api.txDelete(tx);
        }
        api.release(output->ng_backdrop);
        output->ng_backdrop = NULL;
    }`);
    p('int ng_layer_still_current(void *token) {\n    struct layer *l = layer_of(SC_LAYER_GAME);', `
static _Thread_local struct sc_window_output *ng_panel;
static int ng_panel_base(ASurfaceTransaction *tx, int w, int h) {
    AHardwareBuffer *black = blank_buffer();
    if (!black) return -1;
    if (!ng_panel->ng_backdrop)
        ng_panel->ng_backdrop = api.createFromWindow(ng_panel->window, "asl_panel_backdrop");
    ASurfaceControl *base = ng_panel->ng_backdrop;
    if (!base) return -1;
    ARect src = {0,0,16,16}, dst = {0,0,w,h};
    api.setBuffer(tx, base, black, -1);
    api.setBufferTransparency(tx, base, ASC_TRANSPARENCY_OPAQUE);
    api.setZOrder(tx, base, 0);
    api.setGeometry(tx, base, &src, &dst, 0);
    api.setVisibility(tx, base, ASC_VISIBILITY_SHOW);
    return 0;
}
int ng_current_panel(void) { return ng_panel != NULL; }
// 副屏不借用内屏的 Choreographer 时间。以本层最近一次 SF latch 为
// 节拍参考，按该输出周期给出最近的时隙。它只用于嵌套合成器调度，
// 不是物理呈现测量，不参与 release fence，也不允许外推到未来。
int64_t ng_panel_tick(struct sc_window_output *panel, int64_t now, int64_t period) {
    if (!panel || period <= 0) return now;
    struct layer *l = &panel->layer;
    pthread_mutex_lock(&g_lock);
    int64_t latch = l->ng_latch;
    pthread_mutex_unlock(&g_lock);
    // 120 Hz 宿主可在两个相邻的 8.33 ms 时隙接收 60 Hz 副屏。直接以每次
    // latch 重新起算会让反馈抖动半周期。活跃期间保持首个时隙的相位，
    // 换模式、停顿或新建图层后重新取样，超出观测窗口退回提交时间。
    if (!latch || now < latch || now - latch > 4 * period) {
        l->ng_phase = 0;
        return now;
    }
    if (!l->ng_phase || l->ng_period != period || now - l->ng_phase > 5 * period)
        l->ng_phase = latch;
    l->ng_period = period;
    l->ng_phase += (now - l->ng_phase) / period * period;
    return l->ng_phase;
}
unsigned ng_panel_pending(struct sc_window_output *panel) {
    pthread_mutex_lock(&g_lock);
    unsigned n = panel->layer.pending_callbacks;
    pthread_mutex_unlock(&g_lock);
    return n;
}
void ng_select_panel(struct sc_window_output *panel, int mhz) {
    ng_panel = panel;
    if (panel) panel->layer.ng_rate = mhz * 0.001f;
}
int ng_layer_still_current(void *token) {
    struct layer *l = ng_panel ? &ng_panel->layer : layer_of(SC_LAYER_GAME);`);
    p(`    struct layer *l = layer_of(SC_LAYER_GAME);
    int r[8];
    if (!ahb || !token || ensure_sc(l) != 0) goto unavailable;
    int g = layer_geometry(w, h, scene_w, scene_h, draw, r);`, `    struct layer *l = ng_panel ? &ng_panel->layer : layer_of(SC_LAYER_GAME);
    int r[8] = {0,0,w,h,0,0,scene_w,scene_h};
    if (!ahb || !token || (ng_panel ? ensure_window_sc(l, ng_panel->window) : ensure_sc(l)) != 0) goto unavailable;
    const int ng_partial = ng_panel && draw && (draw->dx || draw->dy ||
        draw->dw != scene_w || draw->dh != scene_h);
    if (ng_partial) {
        r[4] = draw->dx; r[5] = draw->dy;
        r[6] = r[4] + draw->dw; r[7] = r[5] + draw->dh;
    }
    int g = ng_panel ? 1 : layer_geometry(w, h, scene_w, scene_h, draw, r);`);
    p('            api.setBufferTransparency(tx, l->sc, transparency);\n            apply_geometry(tx, l, r);', `            if (ng_partial && ng_panel_base(tx, scene_w, scene_h)) {
                api.txDelete(tx);
                return -1;
            }
            api.setBufferTransparency(tx, l->sc, transparency);
            apply_geometry(tx, l, r);`);
    p('if (black_base && base_black_ops(tx, base_w, base_h) != 0) {',
      'if ((black_base && base_black_ops(tx, base_w, base_h) != 0) || (ng_partial && ng_panel_base(tx, scene_w, scene_h))) {');
    p('const int black_base = video || translucent;', 'const int black_base = !ng_panel && (video || translucent);');
    // Android FrameTimeline 的 vsync ID 属于内屏。不能让副屏的事务引用另一块
    // 屏的预计呈现时间，交给副屏自己的 SurfaceFlinger 调度，保留其缓冲反压。
    p('apply_present_time(tx, 1);', 'if (!ng_panel) apply_present_time(tx, 1);');
    p('unsigned pending_callbacks;', 'unsigned pending_callbacks;\n    float ng_rate;\n    int64_t ng_latch, ng_phase, ng_period;');
    p('int64_t video_submit_ns;', 'int64_t video_submit_ns;\n    int ng_external;');
    p('ctx->video_token = video_token;', 'ctx->ng_external = l->ng_rate > 0;\n    ctx->video_token = video_token;');
    p('ctx->layer->pending_callbacks--;', `if (ctx->ng_external && stats && api.latchTime) {
        const int64_t latch = api.latchTime(stats);
        if (latch > ctx->layer->ng_latch && latch <= now_ns()) ctx->layer->ng_latch = latch;
    }
    ctx->layer->pending_callbacks--;`);
    p('float want = l->votes_rate ?', 'float want = l->ng_rate > 0 ? l->ng_rate : l->votes_rate ?');
});
edit('ahb_swapchain.c', p => {
    // 双屏交替提交时不能把每次输出切换都当作新应用并重复查询名称、打日志。
    p('static struct surface *g_announced;', 'extern int ng_current_panel(void);\nstatic struct surface *g_announced[2];');
    p('if (s && g_announced != s) {', 'int output = ng_current_panel();\n    if (s && g_announced[output] != s) {');
    p('g_announced = s;', 'g_announced[output] = s;');
    p('g_announced = NULL;', 'memset(g_announced, 0, sizeof(g_announced));');
});
edit('display_buffers.c', p => {
    // 嵌套桌面启动时大量小纹理会先到。原先的 FIFO 会在 KWin 首次转交前
    // 淘汰整屏缓冲。只提高整屏候选的转交优先级，仍保留 256 MiB / 16 项硬限。
    // 分配 socket 每次握手就会关闭。生产者仍持有 DMA-BUF，静止桌面首次
    // 转交可能晚于 20 秒。跟踪 SO_PEERCRED 的进程目录和实际输出生命周期，
    // 不给合法的首次转交设截止时间。只管理待匹配引用，绝不改动显示栅栏。
    p('bool adopted;', 'bool adopted;\n    pid_t allocator_pid;\n    ino_t allocator_inode;');
    p('static int expire_handoff(void *data) {\n    entry_free(data);', `extern int ng_output_layout(int width, int height);
static ino_t ng_allocator_inode(pid_t pid) {
    if (pid <= 0) return 0;
    char path[48];
    struct stat info;
    snprintf(path, sizeof(path), "/proc/%d", (int)pid);
    return stat(path, &info) == 0 ? info.st_ino : 0;
}
void ng_forget_panel_handoffs(void) {
    struct entry *e, *tmp;
    unsigned removed = 0;
    wl_list_for_each_safe(e, tmp, &handoffs, handoff_link) {
        if (ng_output_layout(e->width, e->height) != 2) continue;
        entry_free(e);
        removed++;
    }
    if (getenv("NG_PRESENT_FENCE_TRACE"))
        droiddeck_log("layer", "NG panel detached: reclaimed %u unclaimed references", removed);
}
// KWin 即使没退出也会重建交换链。只保留同一生产者、同一输出最近的
// 五个未接管候选；同尺寸双屏共享十个。GEM 导入后 fd 可能先于 BO 关闭，
// 不能用扫描进程 fd 的结果推断生产者已不再持有缓冲。
void ng_trim_handoffs(void) {
    struct entry *e, *tmp;
    wl_list_for_each_safe(e, tmp, &handoffs, handoff_link) {
        if (!e->allocator_inode) continue;
        int layout = ng_output_layout(e->width, e->height);
        if (!layout) continue;
        unsigned newer = 0;
        struct wl_list *link;
        for (link = e->handoff_link.next; link != &handoffs; link = link->next) {
            struct entry *next = wl_container_of(link, next, handoff_link);
            if (e->allocator_pid == next->allocator_pid && e->allocator_inode == next->allocator_inode &&
                ng_output_layout(next->width, next->height) == layout)
                ++newer;
        }
        if (newer >= (layout == 3 ? 10u : 5u)) entry_free(e);
    }
}
static int expire_handoff(void *data) {
    struct entry *e = data;
    if (e->allocator_inode && ng_output_layout(e->width, e->height) &&
        ng_allocator_inode(e->allocator_pid) == e->allocator_inode &&
        wl_event_source_timer_update(e->handoff, 2500) == 0)
        return 0;
    entry_free(data);`);
    p('e->peer->count--;\n    e->peer = NULL;', `if (ng_output_layout(e->width, e->height)) {
        e->allocator_pid = e->peer->pid;
        e->allocator_inode = ng_allocator_inode(e->allocator_pid);
    }
    e->peer->count--;
    e->peer = NULL;`);
    p('while (handoff_count > 16 ||', 'if (handoff_count > 5) ng_trim_handoffs();\n    while (handoff_count > 16 ||');
    p('(handoff_count > 5 && handoff_bytes > HANDOFF_BYTES)',
      '(handoff_count > (getenv("NG_KDE_PANEL") ? 10 : 5) && handoff_bytes > HANDOFF_BYTES)');
    p('e = wl_container_of(handoffs.next, e, handoff_link);', `e = wl_container_of(handoffs.next, e, handoff_link);
        wl_list_for_each(tmp, &handoffs, handoff_link) {
            if (!ng_output_layout(tmp->width, tmp->height)) { e = tmp; break; }
        }`);
});
edit('compositor.c', p => {
    // 主屏独立刷新时不要反复提交副屏旧缓冲，否则未释放的令牌会触发无效的 GPU 复制。
    p('bool host_presented;', 'bool host_presented, ng_panel_dirty;');
    p('bool video_commit = false;', 'bool video_commit = false;\n    ng_dirty_panel(s);');
    // 重新绑定 Surface 并不代表 KWin 已经画出新桌面。等待该输出真正提交
    // 新图像，不能把旧画面、单色底图或一次空 commit 当成换屏后的首帧。
    p('g_pace.replaced += feedback_discard_all(&s->feedback);', `if (ng_wait_panel_buffer && !ng_panel_detached && ng_second(s) && (db || shm))
            ng_wait_panel_buffer = false;
        g_pace.replaced += feedback_discard_all(&s->feedback);`);
    p('static void surface_resource_destroy(struct wl_resource *r) {', 'static void surface_resource_destroy(struct wl_resource *r) {\n    ng_dirty_panel(wl_resource_get_user_data(r));');
    p('s->host_height = m->p2 - 2 * margin;', 's->host_height = m->p2 - 2 * margin;\n            ng_dirty_panel(s);');
    p('if (snapshot_index < written) controls[snapshot_index] |= 4;', 's->ng_panel_dirty = false;\n            if (snapshot_index < written) controls[snapshot_index] |= 4;');
    p('static struct wl_list g_outputs;', `static struct wl_list g_outputs;
static int ng_ext_w, ng_ext_h, ng_ext_mhz, ng_ext_dpi;
static struct wl_global *ng_panel_global;
static bool ng_panel_detached, ng_wait_panel_buffer;
extern void ng_forget_panel_handoffs(void);
extern void ng_trim_handoffs(void);
// 分数缩放可能把逻辑桌面向上取整，主屏 3408×2272 会提交 3408×2273。
// 容差只用于缓存管理。接管仍须逐项核对设备、inode、步长、格式和尺寸。
int ng_output_layout(int width, int height) {
    if (!ng_ext_w) return 0;
    int primary = abs(width - g_client_output_w) <= 2 && abs(height - g_client_output_h) <= 2;
    int secondary = !ng_panel_detached && abs(width - ng_ext_w) <= 2 && abs(height - ng_ext_h) <= 2;
    return primary | (secondary << 1);
}
static bool ng_second(const struct surface *s) {
    if (!ng_ext_w || !s) return false;
    while (s->parent) s = s->parent;
    return s->toplevel_id == 2;
}
static int ng_panel_scale(void) { return (ng_ext_dpi * 120 + 48) / 96; }
static void ng_advertise_panel_scale(struct surface *s) {
    if (wl_resource_get_version(s->resource) >= WL_SURFACE_PREFERRED_BUFFER_SCALE_SINCE_VERSION)
        wl_surface_send_preferred_buffer_scale(s->resource, (ng_ext_dpi + 48) / 96);
    if (s->fractional_scale) {
        s->preferred_scale = ng_panel_scale();
        wl_resource_post_event(s->fractional_scale, 0, (uint32_t)s->preferred_scale);
    }
}
static void ng_dirty_panel(struct surface *s) {
    if (!ng_second(s)) return;
    while (s->parent) s = s->parent;
    s->ng_panel_dirty = true;
}`);
    p('wl_global_create(display, &wl_output_interface, 4, NULL, bind_output);', `wl_global_create(display, &wl_output_interface, 4, NULL, bind_output);
    const char *ext = getenv("NG_KDE_PANEL");
    // 嵌套桌面启动必须为每个预留输出完成初次 configure，即使还没有 Android
    // 的显示面。停放状态只影响缓冲保留策略，不影响创建 Wayland 输出与协商。
    const char *parked = getenv("NG_PANEL_PARKED");
    ng_panel_detached = parked && !strcmp(parked, "1");
    ng_wait_panel_buffer = ng_panel_detached;
    ng_panel_global = NULL;
    ng_ext_w = 0;
    if (ext && sscanf(ext,"%dx%d@%d/%d",&ng_ext_w,&ng_ext_h,&ng_ext_mhz,&ng_ext_dpi)==4 &&
        ng_ext_w > 0 && ng_ext_h > 0 && ng_ext_mhz > 0 && ng_ext_dpi >= 96)
        ng_panel_global = wl_global_create(display, &wl_output_interface, 4, &ng_ext_w, bind_output);
    else ng_ext_w = 0;`);
    p('&output_impl, NULL, output_resource_destroy','&output_impl, data, output_resource_destroy');
    // KWin 可能先提交副屏，不能让首帧竞态交换主副屏。等待外屏期间也不要将副屏画到内屏。
    p('if (!primary_exists) g_primary_id = replacement;', 'if (ng_ext_w) g_primary_id = 1; else if (!primary_exists) g_primary_id = replacement;');
    p('if (!s->host_output || s->host_margin != margin) continue;', `if (ng_second(s)) {
            s->host_detached = true;
            if (ng_panel_detached || ng_wait_panel_buffer) continue;
            if (s->host_presented && (!s->ng_panel_dirty || ng_panel_idle)) {
                if (snapshot_index < written) controls[snapshot_index] |= 4;
                continue;
            }
        }
        if (!s->host_output || s->host_margin != margin) continue;`);
    // 绑定 fractional_scale 可以早于分配窗口 ID。首次提交时已有完整从属
    // 关系，补发正确比例，避免预留输出沿用内屏 DPI。
    p('surface_enter_output(s);\n        s->toplevel_committed = 1;', `surface_enter_output(s);
        if (ng_second(s)) ng_advertise_panel_scale(s);
        s->toplevel_committed = 1;`);
    p('static void bind_output(struct wl_client *c, void *data, uint32_t ver, uint32_t id) {', `static void ng_panel_geometry(struct wl_resource *r) {
    wl_output_send_geometry(r, g_client_output_w, 0,
        (int)lround(25.4 * ng_ext_w / ng_ext_dpi), (int)lround(25.4 * ng_ext_h / ng_ext_dpi),
        WL_OUTPUT_SUBPIXEL_UNKNOWN, "DroidDeck", "Wayland", WL_OUTPUT_TRANSFORM_NORMAL);
}
static void bind_output(struct wl_client *c, void *data, uint32_t ver, uint32_t id) {`);
    p('wl_output_send_geometry(r, 0, 0, 340, 190,', 'if (data) ng_panel_geometry(r);\n    else wl_output_send_geometry(r, 0, 0, 340, 190,');
    // 主屏刷新率变化只通知主屏。主屏尺寸改变时副屏仅移动原点，不能
    // 因为内屏重配而重新协商副屏的尺寸、比例和交换链。
    p('output_send_mode(r, mhz);', 'if (wl_resource_get_user_data(r)) continue;\n        output_send_mode(r, mhz);');
    p('g_client_output_h = h;\n    output_notify_mode();', `g_client_output_h = h;
    output_notify_mode();
    struct wl_resource *panel;
    wl_resource_for_each(panel, &g_outputs) if (wl_resource_get_user_data(panel)) {
        ng_panel_geometry(panel);
        if (wl_resource_get_version(panel) >= 2) wl_output_send_done(panel);
    }`);
    p('if (s->xdg_toplevel && s->toplevel_committed) send_toplevel_configure(s);',
      'if (!ng_second(s) && s->xdg_toplevel && s->toplevel_committed) send_toplevel_configure(s);');
    p('static void configure_host(const struct input_msg *m) {', `// 只有合成线程可修改输出参数。换屏时旧 Surface 可能尚未拆除，也可能
// 新 Surface 先到；以宿主提交的完整规格协商逻辑尺寸，避免新旧宽高串用。
static void ng_update_panel_profile(int w, int h, int dpi) {
    if (!ng_ext_w || w < 1 || h < 1 || w > 32768 || h > 32768 || dpi < 96 || dpi > 1536)
        return;
    bool resize = w != ng_ext_w || h != ng_ext_h;
    if (!resize && dpi == ng_ext_dpi) return;
    if (resize && !ng_panel_detached) ng_forget_panel_handoffs();
    ng_wait_panel_buffer = true;
    ng_ext_w = w;
    ng_ext_h = h;
    ng_ext_dpi = dpi;
    struct wl_resource *r;
    wl_resource_for_each(r, &g_outputs) if (wl_resource_get_user_data(r)) {
        ng_panel_geometry(r);
        output_send_mode(r, ng_ext_mhz);
        if (wl_resource_get_version(r) >= 2) {
            wl_output_send_scale(r, (dpi + 48) / 96);
            wl_output_send_done(r);
        }
    }
    // KWin 将 preferred_scale 暂存至下一次 xdg_surface.configure。
    // 即使物理尺寸不变也须发一组非空逻辑尺寸，且比例事件必须先到。
    struct surface *s;
    wl_list_for_each(s, &g_surfaces, link)
        if (ng_second(s)) ng_advertise_panel_scale(s);
    wl_list_for_each(s, &g_surfaces, link)
        if (ng_second(s) && s->xdg_toplevel && s->toplevel_committed) send_toplevel_configure(s);
    wl_display_flush_clients(g_display);
    droiddeck_log("display", "NG panel profile %dx%d dpi=%d scale=%d/120 parked=%d",
                  w, h, dpi, ng_panel_scale(), ng_panel_detached);
}
static void configure_host(const struct input_msg *m) {`);
    // Android 切换显示模式可能晚于 KWin 启动。仅在合成线程更新对应输出。
    p('if (m.type == INPUT_HOST_WINDOW) {', `if (m.type == 95 && m.host_id == 2) {
            // 上个桌面退出后宿主可能仍在。必须在新 KWin 枚举输出之前更新
            // global 和窗口编号，不能在热插拔时重置正在使用的 Surface。
            if (!wl_list_empty(&g_toplevels)) continue;
            g_next_toplevel_id = g_primary_id = 0;
            if (ng_panel_global) wl_global_destroy(ng_panel_global);
            ng_panel_global = NULL;
            ng_ext_w = 0;
            ng_wait_panel_buffer = ng_panel_detached = m.p3 < 0;
            if (m.p1 > 0 && m.p2 > 0 && m.p3 >= -384 && m.p3 <= 384 && abs(m.p3) >= 96) {
                ng_ext_w = m.p1;
                ng_ext_h = m.p2;
                ng_ext_dpi = abs(m.p3);
                ng_ext_mhz = 60000;
                ng_panel_global = wl_global_create(g_display, &wl_output_interface, 4, &ng_ext_w, bind_output);
            }
            continue;
        }
        if (m.type == 93 && m.host_id == 2) {
            ng_update_panel_profile(m.p1, m.p2, m.p3);
            continue;
        }
        if (m.type == 92 && m.host_id == 2) {
            // 仅物理拔屏才清理待交接缓冲。Surface 重建和应用切后台不代表拔屏。
            if (ng_ext_w && !m.p1 && !ng_panel_detached) ng_forget_panel_handoffs();
            ng_panel_detached = !m.p1;
            if (ng_panel_detached) {
                ng_wait_panel_buffer = true;
                ng_trim_handoffs();
            }
            continue;
        }
        if (m.type == 94 && m.host_id == 2) {
            // 停用完成后的回调可能晚于下一次插入，不能覆盖新屏的规格。
            if (ng_panel_detached) ng_update_panel_profile(m.p1, m.p2, m.p3);
            continue;
        }
        if (m.type == 91 && m.host_id) {
            struct wl_resource *r;
            if (ng_ext_w && m.host_id == 2 && m.p1 >= 1000 && m.p1 != ng_ext_mhz) {
                ng_ext_mhz = m.p1;
                wl_resource_for_each(r, &g_outputs) if (wl_resource_get_user_data(r)) {
                    output_send_mode(r, ng_ext_mhz);
                    if (wl_resource_get_version(r) >= 2) wl_output_send_done(r);
                }
            }
            continue;
        }
        if (m.type == INPUT_HOST_WINDOW) {`);
    p('wl_output_send_name(r, "DroidDeck-1");','wl_output_send_name(r, data ? "DroidDeck-2" : "DroidDeck-1");');
    p('wl_output_send_scale(r, output_scale(c));','wl_output_send_scale(r, data ? (ng_ext_dpi+48)/96 : output_scale(c));');
    p('static void output_send_mode(struct wl_resource *r, int mhz) {', `static void output_send_mode(struct wl_resource *r, int mhz) {
    if (wl_resource_get_user_data(r)) {
        wl_output_send_mode(r, WL_OUTPUT_MODE_CURRENT | WL_OUTPUT_MODE_PREFERRED, ng_ext_w, ng_ext_h, ng_ext_mhz);
        return;
    }`);
    p('s->entered_output = output;', 'if (ng_second(s) != (wl_resource_get_user_data(output) != NULL)) continue;\n        s->entered_output = output;');
    p('const int requested = session_scene_scale(wl_resource_get_client(s->resource));',
      'const int requested = ng_second(s) ? ng_panel_scale() : session_scene_scale(wl_resource_get_client(s->resource));');
    p('s->preferred_scale = session_scene_scale(client);','s->preferred_scale = ng_second(s) ? ng_panel_scale() : session_scene_scale(client);');
    for (const dim of ['w','h']) p('s->host_'+(dim==='w'?'width':'height')+' ?: g_client_output_'+dim,
       'ng_second(s) ? ng_ext_'+dim+' : (s->host_'+(dim==='w'?'width':'height')+' ?: g_client_output_'+dim+')');
    p('static void present_hosts(void) {',`extern void ng_select_panel(struct sc_window_output *, int);
// 只有完整的纯色底面加单个未裁剪的图像才可拆成硬件图层。
// 其他多窗口、裁剪、复杂混合仍走原合成路径，不拉伸也不省略图层。
static int ng_panel_candidate(const struct draw_list *dl, int w, int h) {
    int idx = desktop_alpha_candidate(dl, w, h);
    if (idx >= 0 || !asl2_desktop_direct || dl->n != 2) return idx;
    const struct vkp_draw *base = &dl->d[0], *d = &dl->d[1];
    if (base->dx || base->dy || base->dw != w || base->dh != h ||
        !black_fill_below(dl, 1) || d->blend || !vkp_image_is_dmabuf(d->img) ||
        d->sx != 0 || d->sy != 0 || d->sw != vkp_image_width(d->img) ||
        d->sh != vkp_image_height(d->img) || d->dx < 0 || d->dy < 0 ||
        d->dw <= 0 || d->dh <= 0 || d->dx > w - d->dw || d->dy > h - d->dh) return -1;
    return 1;
}
static void present_hosts(void) {`);
    p(`int result = sc_window_output_present(s->host_output, host_draws.d, host_draws.n,
                                              buffer_w, buffer_h);`, `int result = -1;
        int candidate = ng_second(s) && g_zero_copy && !margin
            ? ng_panel_candidate(&host_draws, buffer_w, buffer_h) : -1;
        const char *reason = "scene";
        unsigned long long missing = 0;
        if (candidate >= 0) {
            struct vkp_draw *d = &host_draws.d[candidate];
            struct surface *src = surface_for_image(d->img);
            if (!src || !src->dmabuf_buf) reason = "no-dmabuf";
            else if (!ahb_swapchain_has_ahb(src->dmabuf_buf)) {
                reason = "no-ahb";
                struct stat st;
                if (getenv("NG_PRESENT_FENCE_TRACE") && !fstat(droiddeck_dmabuf_fd(src->dmabuf_buf), &st))
                    missing = st.st_ino;
            }
            else {
                ng_select_panel(s->host_output, ng_ext_mhz);
                reason = "present";
                result = ahb_swapchain_present(src->dmabuf_buf, src, buffer_w, buffer_h, d);
                ng_select_panel(NULL, 0);
                if (!result) src->drawn = 1;
            }
        }
        if (ng_second(s) && getenv("NG_PRESENT_FENCE_TRACE")) {
            static unsigned direct, fallback;
            if (result) fallback++; else direct++;
            if (host_draws.n && (!s->host_presented || (direct + fallback) % 100 == 0 ||
                (result && (fallback < 6 || !(fallback & (fallback-1)))))) {
                struct vkp_draw *top = &host_draws.d[host_draws.n-1];
                if (result) {
                    const struct vkp_draw *base = &host_draws.d[0];
                    droiddeck_log("layer","NG panel composition: black=%d base=%dx%d blend=%d dma=%d src=%.1fx%.1f",
                        black_fill_below(&host_draws, 1),base->dw,base->dh,top->blend,
                        vkp_image_is_dmabuf(top->img), (double)top->sw, (double)top->sh);
                }
                droiddeck_log("layer","NG panel %dx%d direct=%u fallback=%u inode=%llu reason=%s layers=%d top=%dx%d at %d,%d candidate=%d",
                    buffer_w,buffer_h,direct,fallback,missing,result ? reason : "direct",
                    host_draws.n,top->dw,top->dh,top->dx,top->dy,candidate);
            }
        }
        if (result) result = sc_window_output_present(s->host_output, host_draws.d, host_draws.n,
                                              buffer_w, buffer_h);`);
    p('static void feedback_present_all(struct wl_list *list, int64_t t) {','static void feedback_present_all(struct wl_list *list, int64_t t, uint32_t refresh) {');
    p('nominal_refresh_ns(), 0, 0,','refresh, 0, 0,');
    // 构造 draw 列表时已置 drawn。副屏忙时不能向 KWin 提前报告这帧已经呈现。
    p('if (s->drawn) feedback_present_all(&s->feedback, t);',`if ((ng_panel_idle || ng_panel_busy) && ng_second(s)) continue;
            if (s->drawn && ng_second(s)) {
                const struct surface *root = s;
                while (root->parent) root = root->parent;
                if (!root->ng_panel_dirty)
                    feedback_present_all(&s->feedback, ng_panel_tick(root->host_output, t_scene,
                        1000000000000LL/ng_ext_mhz), (uint32_t)(1000000000000LL/ng_ext_mhz));
            }
            else if (s->drawn) feedback_present_all(&s->feedback, t, nominal_refresh_ns());`);
    require('./patch-panel-pacing.cjs')(p);
});
