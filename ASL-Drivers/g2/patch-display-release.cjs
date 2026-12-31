const fs = require("node:fs");
const path = require("node:path");
const src = path.join(process.argv[2], "waylandcomp/src");
const marker = "ng_release_signaled_display";
function patch(file, anchor, replacement, applied = marker) {
    const p = path.join(src, file);
    const s = fs.readFileSync(p, "utf8").replaceAll("\r", "");
    if (s.includes(applied)) return;
    if (s.split(anchor).length !== 2) throw Error("unexpected release hook in " + file);
    fs.writeFileSync(p, s.replace(anchor, replacement));
}

const declaration = "int ng_release_signaled_display(struct surface *s, struct wl_resource *buffer, int64_t since_ns)";
const release = "void droiddeck_release_buffer(";
patch("ahb_swapchain.h", release, declaration + ";\n" + release);
patch("compositor.c", release, declaration + ` {
    // The display paced this buffer already. Preserve any explicit FPS cap,
    // older queued releases, quarantine, and ownership by a second surface.
    if (g_fps_limit != 0 || !s || s->releases_pending ||
        buffer_release_blocked(buffer) || buffer_shown_elsewhere(buffer, NULL))
        return 0;
    send_buffer_release(buffer);
    perf_note_release(since_ns);
    return 1;
}

` + release);
const anchor = '        droiddeck_log("layer", "NG display release signaled token=%llu fd=%d",\n                       (unsigned long long)ab->id, fd);';
patch("ahb_swapchain.c", anchor, `        // Only reachable after SYNC_IOC_FILE_INFO returned status == 1.
        int immediate = ab->display && ab->release_pending && ab->resource &&
                        !vkp_completion_unknown() &&
                        ng_release_signaled_display(ab->surface, ab->resource, ab->deferred_ns);
        if (immediate) ab->release_pending = 0;
        droiddeck_log("layer", "NG display release signaled token=%llu fd=%d immediate=%d",
                       (unsigned long long)ab->id, fd, immediate);`);

// 玄戒投屏时，SC 对绝大多数已释放的帧直接回传 -1。旧版仅对
// 有 FD 且已验证信号的帧免二次排队，导致 KWin 在动画期间不断
// 申请整屏缓冲。两种已确认完成的路径共用检查。未知完成状态
// (-2)、仍在等待的 FD、视频租约以及显式限帧仍沿用原处理。
// 单独标记，兼容已应用上一版补丁的增量编译目录。
const callback = "static int on_fence_readable(int fd, uint32_t mask, void *data) {";
patch("ahb_swapchain.c", callback, `static int ng_return_completed_display(struct ahb_buf *ab) {
    if (!ab->display || ab->video_lease || !ab->release_pending || !ab->resource ||
        vkp_completion_unknown() ||
        !ng_release_signaled_display(ab->surface, ab->resource, ab->deferred_ns))
        return 0;
    ab->release_pending = 0;
    return 1;
}

` + callback, "static int ng_return_completed_display(");
patch("ahb_swapchain.c", `        int immediate = ab->display && ab->release_pending && ab->resource &&
                        !vkp_completion_unknown() &&
                        ng_release_signaled_display(ab->surface, ab->resource, ab->deferred_ns);
        if (immediate) ab->release_pending = 0;`,
      "        int immediate = ng_return_completed_display(ab);",
      "int immediate = ng_return_completed_display(ab);");
patch("ahb_swapchain.c",
      '    droiddeck_log("layer", "NG display already released token=%llu", (unsigned long long)id);',
      `    int immediate = fd == -1 && ng_return_completed_display(ab);
    droiddeck_log("layer", "NG display already released token=%llu immediate=%d",
                   (unsigned long long)id, immediate);`, "fd == -1 && ng_return_completed_display(ab)");
