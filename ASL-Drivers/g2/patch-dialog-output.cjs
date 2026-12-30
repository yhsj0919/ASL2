// 独立 X11 弹窗有自己的 SurfaceView，和父场景合成的窗口不同。
// 在输出缓冲保留原生 blend.frag 的阴影和客户区 alpha，不能把边距
// 报给 xdg_toplevel，否则每次重新配置都会把内容放大一圈。
const fs = require('node:fs');
const path = require('node:path');
const dir = path.join(process.argv[2], 'waylandcomp/src');
const changes = new Map();
function patch(file, edits) {
    const target = path.join(dir, file);
    const original = fs.readFileSync(target, 'utf8').replace(/\r\n/g, '\n');
    let source = original;
    for (const [before, after] of edits) {
        if (source.includes(after)) continue;
        if (source.split(before).length !== 2)
            throw Error(file + ': missing or ambiguous dialog output anchor: ' + before);
        source = source.replace(before, () => after);
    }
    if (source !== original) changes.set(target, source);
}

patch('compositor.c', [
    ['static int natural_toplevel(const struct surface *s);',
     'static int natural_toplevel(const struct surface *s);\nstatic bool x11_has_host_root(const struct surface *dialog);'],
    ['        if (s->role == ROLE_TOPLEVEL) blend |= VKP_BLEND_DIALOG;',
`        if (s->role == ROLE_TOPLEVEL) {
            blend |= VKP_BLEND_DIALOG;
            if (!g_desktop && s->startup_dialog && !s->parent && !x11_has_host_root(s))
                blend |= VKP_BLEND_SOLO;
        }`],
    ['bool droiddeck_wayland_host_needs_controls(uint32_t id) {',
`uint8_t droiddeck_wayland_host_flags(uint32_t id) { return host_flags(id); }
bool droiddeck_wayland_host_needs_controls(uint32_t id) {`],
    ['    int host_width, host_height;',
     '    int host_width, host_height; // client area, excluding host_margin\n    int host_margin;'],
    ['static void present_hosts(void) {',
`/* The dialog shader expands 13 * 3.5 pixels beyond the client rect.
 * controls bit 8 requests an RGBA SurfaceView with 48 buffer pixels on
 * each edge. Never add the guard band to a desktop or a Wayland host. */
static int ng_dialog_margin(const struct surface *s, bool dialog) {
    return !g_desktop && dialog && (s->startup_dialog || s->asl2_x11_window ||
            (s->parent && s->parent->asl2_x11_window)) ? 48 : 0;
}

static void present_hosts(void) {`],
    ['        size_t snapshot_index = written;',
`        const int margin = ng_dialog_margin(s, dialog);
        size_t snapshot_index = written;`],
    [' | (dialog ? 2 : 0);', ' | (dialog ? 2 : 0) | (margin ? 8 : 0);'],
    [`        if (!s->host_output) continue;
        struct draw_list host_draws = {0};`,
`        /* During a role change wait for the new holder, not the old opaque one. */
        if (!s->host_output || s->host_margin != margin) continue;
        struct draw_list host_draws = {0};`],
    [`        int result = sc_window_output_present(s->host_output, host_draws.d, host_draws.n,
                                              s->host_width, s->host_height);`,
`        /* First fit within the client area. Translate every draw (including
         * subsurfaces) in buffer pixels once, independent of the fit scale.
         * host_input inverts this same transform using the full holder. */
        const int buffer_w = s->host_width + 2 * margin;
        const int buffer_h = s->host_height + 2 * margin;
        if (margin) {
            x += margin;
            y += margin;
            for (int i = 0; i < host_draws.n; i++) {
                host_draws.d[i].dx += margin;
                host_draws.d[i].dy += margin;
                host_draws.d[i].blend |= VKP_BLEND_OUTPUT_ALPHA;
            }
        }
        int result = sc_window_output_present(s->host_output, host_draws.d, host_draws.n,
                                              buffer_w, buffer_h);`],
    [`            s->host_draw_width = s->host_width;
            s->host_draw_height = s->host_height;`,
`            s->host_draw_width = buffer_w;
            s->host_draw_height = buffer_h;`],
    [`        if (s->host_output && (s->host_width != m->p1 || s->host_height != m->p2)) {
            s->host_width = m->p1;
            s->host_height = m->p2;`,
`        const int margin = ng_dialog_margin(s, independent_dialog(s));
        if (s->host_output && m->p1 > 2 * margin && m->p2 > 2 * margin &&
            (s->host_margin != margin || s->host_width != m->p1 - 2 * margin ||
             s->host_height != m->p2 - 2 * margin)) {
            s->host_margin = margin;
            s->host_width = m->p1 - 2 * margin;
            s->host_height = m->p2 - 2 * margin;`],
]);

// 在同一次快照内读到装饰、角色、首帧和输出边距，避免窗口切换时
// 连续多次 JNI 查询读到不同帧。保留已有单项查询接口。
patch('waylandcomp_jni.c', [
    ['extern bool droiddeck_wayland_host_needs_controls(uint32_t id);',
`extern uint8_t droiddeck_wayland_host_flags(uint32_t id);
extern bool droiddeck_wayland_host_needs_controls(uint32_t id);`],
    ['extern uint8_t droiddeck_wayland_host_flags(uint32_t id);',
`extern void vkp_dialog_background(uint32_t color);
JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeDialogBackground(JNIEnv *env, jclass clazz, jint color) {
    (void)env; (void)clazz;
    vkp_dialog_background((uint32_t)color);
}
extern uint8_t droiddeck_wayland_host_flags(uint32_t id);`],
    ['JNIEXPORT jboolean JNICALL\nJava_com_droiddeck_launcher_wayland_WaylandCompositor_nativeHostNeedsControls(',
`JNIEXPORT jint JNICALL
Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeHostFlags(JNIEnv *env, jclass clazz, jlong id) {
    (void)env; (void)clazz;
    return (jint)droiddeck_wayland_host_flags((uint32_t)id);
}

JNIEXPORT jboolean JNICALL
Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeHostNeedsControls(`],
]);

// 输出是否透明和输入纹理是否有 alpha 含义不同。独立输出的同一批
// draw 共享目标属性，让 clear、Vulkan 混合、SurfaceControl 三者一致。
patch('vk_present.h', [
    ['    VKP_BLEND_MENU = 2,', '    VKP_BLEND_MENU = 2,\n    VKP_BLEND_SOLO = 16, // No root underneath the initial X11 dialog.'],
    ['    VKP_BLEND_DIALOG = 4,',
     '    VKP_BLEND_DIALOG = 4,\n    VKP_BLEND_OUTPUT_ALPHA = 8, // All draws of a transparent detached target.'],
    ['const char *vkp_gpu_name(void);',
`static inline int vkp_output_alpha(const struct vkp_draw *draws, int count) {
    return count > 0 && draws && (draws[0].blend & VKP_BLEND_OUTPUT_ALPHA);
}

const char *vkp_gpu_name(void);`],
]);
patch('vk_present.c', [
    ['static int g_req_detached;',
`static int g_req_detached;
static uint32_t g_dialog_background = 0xfff2f2f2;
void vkp_dialog_background(uint32_t color) {
    __atomic_store_n(&g_dialog_background, color, __ATOMIC_RELAXED);
}
/* SurfaceView punches a hole through its parent. Without a window underneath,
 * clear to the pane color for both the startup scene and the detached output. */
static void dialog_clear(VkClearColorValue *clear, const struct vkp_draw *draws, int n, int detached) {
    if (n > 0 && draws && (draws[0].blend & VKP_BLEND_SOLO)) {
        const uint32_t color = __atomic_load_n(&g_dialog_background, __ATOMIC_RELAXED);
        for (int i = 0; i < 3; ++i) clear->float32[i] = ((color >> (16 - 8*i)) & 255) / 255.0f;
    } else if (detached && vkp_output_alpha(draws, n)) {
        clear->float32[3] = 0.0f;
    }
}`],
    ...['target', 'g_scene.img'].map(target => {
        const clear = `        g_vk.CmdClearColorImage(cmd, ${target}, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &black, 1, &range);`;
        return [clear, `        dialog_clear(&black, draws, n, ${target === 'target' ? '0' : 'detached'});\n` + clear];
    }),
]);
patch('sc_layer.c', [
    ['    return present_slot(layer, slot, rect, NULL, 0);',
     '    return present_slot(layer, slot, rect, NULL, vkp_output_alpha(draws, count));'],
]);

// 同一种格式的普通窗口仍走原有 RGB 写掩码。每个格式按需创建一个
// RGBA 管线，共享原有 shader、render pass 和 framebuffer 缓存。
patch('blend_pass.c', [
    ['VkPipeline pipe; } g_out[NFMT];', 'VkPipeline pipe, alpha_pipe; } g_out[NFMT];'],
    ['static VkPipeline make_pipe(VkRenderPass rp) {', 'static VkPipeline make_pipe(VkRenderPass rp, int write_alpha) {'],
    ['    VkPipelineColorBlendStateCreateInfo cb =',
`    if (write_alpha) ba.colorWriteMask |= VK_COLOR_COMPONENT_A_BIT;
    VkPipelineColorBlendStateCreateInfo cb =`],
    ['        if (g_out[i].pipe) g_vk.DestroyPipeline(g_dev, g_out[i].pipe, NULL);',
`        if (g_out[i].alpha_pipe) g_vk.DestroyPipeline(g_dev, g_out[i].alpha_pipe, NULL);
        if (g_out[i].pipe) g_vk.DestroyPipeline(g_dev, g_out[i].pipe, NULL);`],
    ['rp ? make_pipe(rp) : VK_NULL_HANDLE', 'rp ? make_pipe(rp, 0) : VK_NULL_HANDLE'],
    [`    int slot = out_slot(dst_fmt);
    if (slot < 0) return -1;`,
`    int slot = out_slot(dst_fmt);
    if (slot < 0) return -1;
    const int write_alpha = (style & VKP_BLEND_OUTPUT_ALPHA) != 0;
    if (write_alpha && !g_out[slot].alpha_pipe) {
        g_out[slot].alpha_pipe = make_pipe(g_out[slot].rp, 1);
        if (!g_out[slot].alpha_pipe) return -1;
    }`],
    ['    pc.effects[3] = floating && !client_alpha;',
`    /* XRGB child surfaces have undefined alpha; force them opaque in RGBA. */
    pc.effects[3] = (floating || write_alpha) && !client_alpha;`],
    ['    g_vk.CmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, g_out[slot].pipe);',
`    g_vk.CmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS,
                         write_alpha ? g_out[slot].alpha_pipe : g_out[slot].pipe);`],
]);
for (const [file, source] of changes) fs.writeFileSync(file, source);
