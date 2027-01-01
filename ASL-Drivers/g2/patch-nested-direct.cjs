// 玄戒原版嵌套桌面。KWin 可以用一个不透明黑底加一张透明输出，
// 也可以只给单个 XR24 输出。按实际图层和 AHB 格式决定，不能按程序名
// 删除叠在上面的面板、指针或阴影。多层交给原合成路径。
const fs = require('node:fs');
const path = require('node:path');
const dir = path.join(process.argv[2], 'waylandcomp/src');
function patch(file, before, after) {
    const target = path.join(dir, file);
    const source = fs.readFileSync(target, 'utf8').replace(/\r\n/g, '\n');
    if (source.includes(after)) return;
    if (source.split(before).length !== 2) throw Error('nested direct anchor: ' + file + ' ' + before);
    fs.writeFileSync(target, source.replace(before, () => after));
}

// 直出时新缓冲到达就能提交，两次提交可能落在同一预测刷新时间。
// HUD 按成功提交的新内容计数，用单调时钟记录场景间隔，避免重复的
// 预测值被 hud_frame_shown 丢弃。显示反馈、实际显屏计时和栅栏不变。
patch('compositor.c', '            hud_frame_shown(t);',
      '            hud_frame_shown(t_scene);');

// gralloc 会为满足 GPU 布局把逻辑图像扩成整行、整块，例如
// 1200x2670 的嵌套桌面可能导入为 1216x2672。只有 display_buffers_match
// 已核过设备号、inode、格式和布局的显示租约，才可剔除分配尾部的填充。
// 主屏使用 vkp_map_draw 的源矩形，副屏使用 adopt 保留的 wl_buffer 尺寸。
// 任意 viewport 裁剪、偏移、多平面和未匹配的缓冲都不走这条例外。
patch('compositor.c', 'static int desktop_alpha_candidate(const struct draw_list *dl, int w, int h) {',
    `static struct surface *surface_for_image(const struct vkp_image *img);
static int ng_full_buffer_draw(const struct vkp_draw *d) {
    if (!d->img || !vkp_image_is_dmabuf(d->img) || d->sx != 0 || d->sy != 0) return 0;
    const int iw = vkp_image_width(d->img), ih = vkp_image_height(d->img);
    struct surface *s = surface_for_image(d->img);
    const struct dmabuf_buffer *b = s ? s->dmabuf_buf : NULL;
    if (!b || b->img != d->img || b->width <= 0 || b->height <= 0 ||
        d->sw != b->width || d->sh != b->height) return 0;
    if (iw == b->width && ih == b->height) return 1;
    if (iw < b->width || ih < b->height || b->n_planes != 1 || b->offset[0] ||
        (b->modifier != MOD_LINEAR && b->modifier != MOD_INVALID)) return 0;
    AHardwareBuffer *ahb = ahb_swapchain_display_buffer(b);
    if (!ahb) return 0;
    AHardwareBuffer_Desc desc;
    AHardwareBuffer_describe(ahb, &desc);
    return desc.width == (uint32_t)iw && desc.height == (uint32_t)ih && desc.layers == 1 &&
           (desc.format == AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM || desc.format == 5u) &&
           desc.stride >= desc.width && (uint64_t)desc.stride * 4 == b->stride[0];
}

static int desktop_alpha_candidate(const struct draw_list *dl, int w, int h) {`);

patch('compositor.c', `    if (!asl2_desktop_direct || dl->n != 2 || !black_fill_below(dl, 1)) return -1;
    const struct vkp_draw *base = &dl->d[0], *top = &dl->d[1];
    if (base->dx || base->dy || base->dw != w || base->dh != h ||
        top->blend != VKP_BLEND_ALPHA || top->dx || top->dy || top->dw != w || top->dh != h ||
        !vkp_image_is_dmabuf(top->img) || top->sx != 0 || top->sy != 0 ||
        top->sw != vkp_image_width(top->img) || top->sh != vkp_image_height(top->img))
        return -1;
    return 1;`, `    if (!asl2_desktop_direct || dl->n < 1 || dl->n > 2) return -1;
    if (dl->n == 2) {
        const struct vkp_draw *base = &dl->d[0];
        if (base->dx || base->dy || base->dw != w || base->dh != h ||
            !black_fill_below(dl, 1)) return -1;
    }
    const struct vkp_draw *top = &dl->d[dl->n - 1];
    // A nested compositor can commit just a cursor over black before the
    // first desktop frame. Preserve its actual rectangle via vkp_map_draw.
    // Only the validated black base can be replaced by the host black layer.
    const int over_black = dl->n == 2 && top->blend == VKP_BLEND_ALPHA &&
                           top->dx >= 0 && top->dy >= 0 && top->dw > 0 && top->dh > 0 &&
                           top->dw <= w && top->dh <= h &&
                           top->dx <= w - top->dw && top->dy <= h - top->dh;
    if ((top->blend && top->blend != VKP_BLEND_ALPHA) ||
        (!over_black && (top->dx || top->dy || top->dw != w || top->dh != h)) ||
        !ng_full_buffer_draw(top))
        return -1;
    return dl->n - 1;`);
patch('compositor.c', '    if (li < 0 && g_zero_copy && !pass_on && !hdr_route && !bfi && !cardboard &&',
      '    if ((li < 0 || (asl2_desktop_direct && dl.n > 1)) && g_zero_copy && !pass_on && !hdr_route && !bfi && !cardboard &&');
patch('compositor.c', '(format != AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM && (desktop_alpha || format != 5u))',
      '(format != AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM && format != 5u)');

// 玄戒 120 Hz 嵌套桌面：KWin 的提交会跨过宿主刷新边界。若每拍只取最新
// 缓冲，先到的图会被下一张覆盖，父表面上的两份反馈却可能同时返回。
// 仅在上一帧已走支持背压的直出层时，将新图提前交给 SurfaceControl。
// 一拍最多多接一张，避免无上限排队。保持原有帧率限制、释放节奏和栅栏。
patch('compositor.c', 'static int g_tick_spare;', `static int g_tick_spare;
static int64_t ng_second_scene_tick;`);
patch('compositor.c', '    if (g_rendered_tick_ns == g_tick_vsync_ns) g_tick_spare = 0;', `    if (g_rendered_tick_ns == g_tick_vsync_ns) {
        g_tick_spare = 0;
        ng_second_scene_tick = g_tick_vsync_ns;
    }`);
patch('compositor.c', `static int tick_takes_scene(void) {
    return g_rendered_tick_ns != g_tick_vsync_ns || (g_tick_spare && g_scene_queues);
}`, `static int ng_desktop_queue_ready(void) {
    return asl2_desktop_direct && g_zero_copy && g_scene_queues && g_hud_new &&
           g_tick_vsync_ns && g_render_on_commit && !g_fps_limit && !g_release_unpaced &&
           !g_resize_deadline_ns && !atomic_load(&g_stream_on) && !vkp_framegen_active() &&
           !g_bfi_running;
}

static int tick_takes_scene(void) {
    return g_rendered_tick_ns != g_tick_vsync_ns || (g_tick_spare && g_scene_queues) ||
           (ng_second_scene_tick != g_tick_vsync_ns && ng_desktop_queue_ready());
}`);
// 只扩展提交时的唤醒和复核，不启用不限帧模式，也不在 vsync 等下一次提交。
patch('compositor.c', '           (commit_renders_on() || video_commit_renders_on());',
      '           (commit_renders_on() || video_commit_renders_on() || ng_desktop_queue_ready());');
patch('compositor.c', '        !(commit_renders_on() || video_commit_renders_on())) return;',
      '        !(commit_renders_on() || video_commit_renders_on() || ng_desktop_queue_ready())) return;');

const marker = '    int over = li >= 0 ? dl.n - 1 - li : 0;';
// 嵌套输出可能转发其他客户端的缓冲。按 DMA-BUF 身份关联分配和匹配，
// 不拿相同分辨率或进程号当成同一块内存的证据。只在诊断开关下打印。
patch('display_buffers.c', '        e->dev = st.st_dev; e->ino = st.st_ino;', `        e->dev = st.st_dev; e->ino = st.st_ino;
        if (getenv("NG_GBM_BUFFER_TRACE"))
            droiddeck_log("layer", "NG allocation pid=%d %ux%u fmt=%x inode=%llu",
                          (int)p->pid, q->width, q->height, q->format, (unsigned long long)e->ino);`);
const lookup = '    wl_list_for_each(e, &g_entries, link) {';
const drop = 'static void entry_free(struct entry *e) {';
patch('display_buffers.c', drop, drop + `
    if (getenv("NG_GBM_BUFFER_TRACE"))
        droiddeck_log("layer", "NG drop pid=%d %ux%u inode=%llu",
                      e->peer ? (int)e->peer->pid : -1, e->width, e->height, (unsigned long long)e->ino);`);
patch('display_buffers.c', lookup, `    if (getenv("NG_GBM_BUFFER_TRACE"))
        droiddeck_log("layer", "NG lookup %dx%d fmt=%x inode=%llu",
                      b->width, b->height, b->format, (unsigned long long)st.st_ino);
` + lookup);
// WSI 的 roundtrip 只确认内层 wl_buffer。启动桌面时测得内层关闭申请
// 通道约 1.2 s 后外层才首次看到同一 inode。暂存无人接收的 AHB 引用，
// 等真实 FD 到达后仍走完整的匹配、adopt 和显示栅栏，不延后客户释放事件。
patch('display_buffers.c', '    struct peer *peer;\n    struct wl_list link;', `    struct peer *peer;
    struct wl_list link;
    struct wl_event_source *handoff;
    struct wl_list handoff_link;
    uint64_t bytes;
    bool adopted;`);
const registry = 'static struct wl_list g_entries, g_peers;';
patch('display_buffers.c', registry, registry + `
extern int asl2_desktop_direct;
static struct wl_list handoffs;
static uint64_t handoff_bytes;
static unsigned handoff_count;`);
patch('display_buffers.c', '        r.size = (uint64_t)lseek(fd, 0, SEEK_END);',
      '        r.size = (uint64_t)lseek(fd, 0, SEEK_END);\n        e->bytes = r.size;');
patch('display_buffers.c', '    wl_list_init(&g_entries);', '    wl_list_init(&g_entries);\n    wl_list_init(&handoffs);');
patch('display_buffers.c', '    e->peer->count--;', `    if (e->peer) e->peer->count--;
    if (e->handoff) {
        wl_event_source_remove(e->handoff);
        wl_list_remove(&e->handoff_link);
        handoff_bytes -= e->bytes;
        handoff_count--;
    }`);
const gone = `static void peer_gone(struct peer *p) {
    struct entry *e, *tmp;
    wl_list_for_each_safe(e, tmp, &g_entries, link)
        if (e->peer == p) entry_free(e);`;
// 250% 分数缩放时，内层应用可能按 3 倍整数缩放申请 4089×2727 的五张图。
// 160 MiB 只能保留其中三张，另外两张在 KWin 首次转交前丢失了 AHB 对应关系。
// 仅为最后五个待转交引用放宽总量，单张、超时和显示端释放条件保持不变。
const oldLimit = 'while (handoff_count > 16 || handoff_bytes > HANDOFF_BYTES) {';
const limit = `while (handoff_count > 16 || handoff_bytes > 256ULL * 1024 * 1024 ||
           (handoff_count > 5 && handoff_bytes > HANDOFF_BYTES)) {`;
// 本地增量构建也可能复用已经应用过上一版补丁的临时源码。
if (fs.readFileSync(path.join(dir, 'display_buffers.c'), 'utf8').includes(oldLimit))
    patch('display_buffers.c', oldLimit, limit);
patch('display_buffers.c', gone, `static int expire_handoff(void *data) {
    entry_free(data);
    return 0;
}

// Only a disconnected allocator can enter this queue. A wl_buffer or display
// consumer has a separate reference. Expiry cannot signal a release fence.
#define HANDOFF_BYTES (160ULL * 1024 * 1024)
static bool begin_handoff(struct entry *e) {
    if (!asl2_desktop_direct || !g_zero_copy || e->adopted || !g_loop ||
        e->modifier != MOD_LINEAR || (e->format != 1 && e->format != 5) ||
        !e->bytes || e->bytes > HANDOFF_BYTES) return false;
    struct wl_event_source *timer = wl_event_loop_add_timer(g_loop, expire_handoff, e);
    if (!timer) return false;
    if (wl_event_source_timer_update(timer, 2500) != 0) {
        wl_event_source_remove(timer);
        return false;
    }
    e->peer->count--;
    e->peer = NULL;
    e->handoff = timer;
    wl_list_insert(handoffs.prev, &e->handoff_link);
    handoff_count++;
    handoff_bytes += e->bytes;
    return true;
}

static void peer_gone(struct peer *p) {
    struct entry *e, *tmp;
    wl_list_for_each_safe(e, tmp, &g_entries, link)
        if (e->peer == p && !begin_handoff(e)) entry_free(e);
    // Evict outside the walk above. A pending entry could be its next item.
    ${limit}
        e = wl_container_of(handoffs.next, e, handoff_link);
        entry_free(e);
    }`);
patch('display_buffers.c', '            ahb_swapchain_adopt(c, buffer, b, e->ahb, e->modifier);',
      `            if (ahb_swapchain_adopt(c, buffer, b, e->ahb, e->modifier) == 0) {
                e->adopted = true;
                if (e->handoff) entry_free(e);
            }`);
const shutdown = '    wl_list_for_each_safe(peer, next, &g_peers, link) peer_gone(peer);';
patch('display_buffers.c', shutdown, `    g_loop = NULL;
` + shutdown + `
    struct entry *e, *tmp;
    wl_list_for_each_safe(e, tmp, &g_entries, link) entry_free(e);`);
patch('compositor.c', marker, `    if (asl2_desktop_direct && getenv("NG_PRESENT_FENCE_TRACE")) {
        static int prev_n = -1, prev_li = -2, prev_cursor = -1;
        if (prev_n != dl.n || prev_li != li || prev_cursor != cursor_on) {
            prev_n = dl.n; prev_li = li; prev_cursor = cursor_on;
            droiddeck_log("layer", "NG nested scene %dx%d count=%d direct=%d cursor=%d",
                          w, h, dl.n, li, cursor_on);
            for (int i = 0; i < dl.n && i < 6; ++i) {
                const struct vkp_draw *d = &dl.d[i];
                struct surface *ss = surface_for_image(d->img);
                droiddeck_log("layer", "NG nested layer %d at %d,%d %dx%d blend=%d black=%d ahb=%u",
                              i, d->dx, d->dy, d->dw, d->dh, d->blend, black_fill_below(&dl, i + 1),
                              ss && ss->dmabuf_buf ? ahb_swapchain_ahb_format(ss->dmabuf_buf) : 0);
            }
        }
    }
` + marker);

// 旧代码在 acquire 导出失败后只等 100 ms 就交给屏幕，没有核对 poll 结果。
// 无信号或错误不允许直出。回退合成也必须先确认生产者就绪。
const wait = '        do { r = poll(&p, 1, 100); } while (r < 0 && errno == EINTR);';
patch('ahb_swapchain.c', wait, wait + '\n        if (r != 1 || p.revents != POLLIN) return -1;');
patch('compositor.c',
      '                if (errno == ENOTTY || errno == EINVAL || errno == ENOSYS) continue;',
      `                if (errno == ENOTTY || errno == EINVAL || errno == ENOSYS) {
                    struct pollfd pollin = {.fd = buffer->fd[plane], .events = POLLIN};
                    int ready;
                    do { ready = poll(&pollin, 1, 100); } while (ready < 0 && errno == EINTR);
                    if (ready == 1 && pollin.revents == POLLIN) continue;
                }`);

// 断开重连或从叠层回到单层时，同一个 wl_buffer 可能还等上一代显示
// 回调。不能用同一 token 再提交，否则旧一代的 release 会提前归还新一代。
const presented = 'int sc_layer_present_ahb(AHardwareBuffer *ahb, int w, int h, int acquire_fd, void *token,';
patch('sc_layer.h', presented, 'int ng_layer_still_current(void *token);\n' + presented);
patch('sc_layer.c', presented, `int ng_layer_still_current(void *token) {
    struct layer *l = layer_of(SC_LAYER_GAME);
    return l->shown && !l->recreate_pending && l->cur_token == token;
}

` + presented);
const check = '    if (!ab || (ab->video_acquire_fd >= 0 && !ab->video_lease)) return -1;';
// 一拍可提交两张时，KWin 的动画会比释放定时器快。已排队时新回执
// 必须继续走原队列，若每张再加一拍，等待会从毫秒累积到数秒。
// 只给嵌套桌面无显式限帧、无同步持有者的定时等待设置一拍上限。
// 同拍到期的条目仍按队列顺序逐一检查隔离、重挂和持有关系。
// 未完成的显示栅栏不进入这个队列，不能按定时器猜测已完成。
patch('compositor.c', '        int64_t latest = now + interval * (int64_t)(s->releases_pending + 1);',
    `        extern int asl2_desktop_direct;
        int coalesce = asl2_desktop_direct && !limit && !holder;
        int64_t latest = now + interval * (coalesce ? 1 : (int64_t)s->releases_pending + 1);`);
// 刷新周期缩短或退出显式限帧时，不能把本帧排到未到期的旧帧前面。
const deadline = '        int64_t latest = now + interval * (coalesce ? 1 : (int64_t)s->releases_pending + 1);';
patch('compositor.c', deadline, deadline + `
        if (coalesce && s->releases_pending && latest < s->next_release_ns)
            latest = s->next_release_ns;`);

// 玄戒投屏时，连续启动动画曾让整个嵌套桌面落后鼠标超过 1 秒。
// 每次 vsync 的提交预算不限制跨帧积压。用主图层未完成事务限制在途量，
// 保留三帧流水线；只推迟后续绘制，不提前释放已提交的缓冲或替代释放栅栏。
patch('sc_layer.h', 'int ng_layer_still_current(void *token);',
      'unsigned ng_desktop_pending(void);\nint ng_layer_still_current(void *token);');
patch('sc_layer.c', 'int sc_layer_queues(void) {', `unsigned ng_desktop_pending(void) {
    pthread_mutex_lock(&g_lock);
    unsigned n = layer_of(SC_LAYER_GAME)->pending_callbacks;
    pthread_mutex_unlock(&g_lock);
    return n;
}

int sc_layer_queues(void) {`);
patch('compositor.c', 'static void render_scene(void) {\n    bool retaining_resize = false;', `static void render_scene(void) {
    if (asl2_desktop_direct && g_scene_queues && !g_resize_deadline_ns &&
        ng_desktop_pending() >= 3) {
        // Keep the latest dirty scene for vsync. In timer-only mode rearm
        // the fallback so a final update cannot be stranded after input stops.
        if (!g_last_vsync_ns || now_ns() - g_last_vsync_ns >= 100000000LL)
            schedule_render();
        return;
    }
    bool retaining_resize = false;`);
patch('ahb_swapchain.c', check, check + `
    if (ab->display && (ab->fence_src || (ab->on_layer &&
        !ng_layer_still_current((void *)(uintptr_t)ab->id)))) return -1;`);
