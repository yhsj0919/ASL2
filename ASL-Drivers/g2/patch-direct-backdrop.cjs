// 2026-12-29 玄戒，原生屏 3408×2272，GTK 分数缩放。即使所有帧都直出，
// layer_geometry 也会为了取得屏幕尺寸提前创建整套 Vulkan 交换链，仅用来清黑。
// 复用已有的 SurfaceControl 纯色底层，图像、坐标和消费端释放栅栏保持原路径。
// 只改暂存源码。若上游改为延迟创建，删除本补丁并复测直出和回退合成。
const fs = require('node:fs')
const path = require('node:path')
const dir = path.join(process.argv[2], 'waylandcomp/src')

function patch(name) {
  const file = path.join(dir, name)
  const original = fs.readFileSync(file, 'utf8').replace(/\r\n/g, '\n')
  let src = original
  function replaceOnce(before, after) {
    if (src.includes(after)) return
    const at = src.indexOf(before)
    if (at < 0 || at !== src.lastIndexOf(before)) {
      throw new Error('Unexpected direct backdrop source in ' + name + ': ' + before.split('\n')[0])
    }
    src = src.replace(before, () => after)
  }
  return { replaceOnce, save() { if (src !== original) fs.writeFileSync(file, src) } }
}

const vk = patch('vk_present.c')
const { replaceOnce } = vk
const base = 'int vkp_base_black(int scene_w, int scene_h) {'
replaceOnce(base, `/* NG: never discard a live swapchain. A later composite can allocate it
 * normally in acquire_image(), after render_impl hides the black layer. */
static int ng_direct_backdrop(void) {
    return !g_swapchain && g_window && sc_layer_available() &&
           !vkp_framegen_active() && !vkp_cardboard_active() && !vkp_effects_active();
}

${base}`)

const keep = `    check_surface_changed();
    if (g_base_black && g_swapchain && g_window && g_dev_state == 1) {`
replaceOnce(keep, `    /* The same opaque 16x16 tile covers the output, including letterboxes.
     * If layer creation fails, retain the normal Vulkan fallback below. */
    if (ng_direct_backdrop() && vkp_update_map(scene_w, scene_h) == 0 &&
        !g_swapchain && sc_layer_base_black((int)g_extent.width, (int)g_extent.height) == 0) {
        g_perf.base_kept++;
        return 0;
    }
${keep}`)

const measure = `    if (vkp_quest_layer_presentation()) {
        int w = ANativeWindow_getWidth(g_window), h = ANativeWindow_getHeight(g_window);
        if (w <= 0 || h <= 0) return -1;
        g_extent = (VkExtent2D){(uint32_t)w, (uint32_t)h};
        update_map(scene_w, scene_h);
        return g_map.valid ? 0 : -1;
    }`
replaceOnce(measure, `    /* Geometry for direct scanout needs the real output extent only.
     * Query again after a resize. Keep the prior Quest failure contract. */
    const int quest = vkp_quest_layer_presentation();
    if (quest || ng_direct_backdrop()) {
        int w = ANativeWindow_getWidth(g_window), h = ANativeWindow_getHeight(g_window);
        if (w > 0 && h > 0) {
            g_extent = (VkExtent2D){(uint32_t)w, (uint32_t)h};
            update_map(scene_w, scene_h);
            return g_map.valid ? 0 : -1;
        }
        if (quest) return -1;
    }`)

// 首次从直出回到 Vulkan 合成后，render_impl 每帧都会要求隐藏底层。
// 已经隐藏时无需继续提交空事务。窗口销毁仍必须解绑并释放 SurfaceControl。
const sc = patch('sc_layer.c')
sc.replaceOnce(`static void base_hide(int retire) {
    if (!g_base_sc) return;`, `static void base_hide(int retire) {
    if (!g_base_sc || (!retire && !g_base_shown)) return;`)

// 2026-12-29，关窗后偶尔一直留着两个无父图层和 4 KiB 黑底。
// surfaceDestroyed 先停止 Choreographer，所以不能指望再有一次 vsync。
// 沿用刷新率变更的空消息唤醒通道，合成线程自行处理最新一代窗口请求。
// 管道已满时已有事件可读，pending 标记避免丢失唤醒。既不伪造帧时间，
// 也不在 UI 线程直接释放客户端缓冲。若上游自带解绑唤醒，移除此段。
const comp = patch('compositor.c')
comp.replaceOnce('static atomic_int g_output_refresh_pending;',
  'static atomic_int g_output_refresh_pending;\nstatic atomic_int ng_detach_pending;')
comp.replaceOnce('    if (vsync) on_vsync(vsync_ns);',
  `    /* No more Choreographer callbacks are guaranteed after surfaceDestroyed. */
    if (atomic_exchange(&ng_detach_pending, 0) && vkp_apply_window_request())
        g_dirty = 1;
    if (vsync) on_vsync(vsync_ns);`)
const tick = 'void droiddeck_wayland_vsync(int64_t frame_time_ns) {'
comp.replaceOnce(tick, `void ng_wayland_wake_detach(void) {
    if (g_input_pipe[1] < 0) return;
    atomic_store(&ng_detach_pending, 1);
    struct input_msg m = { 10, 0, 0, 0, 0 };
    ssize_t n;
    do { n = write(g_input_pipe[1], &m, sizeof(m)); } while (n < 0 && errno == EINTR);
    (void)n;
}

${tick}`)
const jni = patch('waylandcomp_jni.c')
const detach = `        vk_present_set_window(ANativeWindow_fromSurface(env, surface));
    } else {
        vk_present_set_window(NULL);`
jni.replaceOnce(detach, `${detach}
        extern void ng_wayland_wake_detach(void);
        ng_wayland_wake_detach();`)
vk.save()
sc.save()
comp.save()
jni.save()
