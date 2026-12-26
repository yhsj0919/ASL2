const fs = require("node:fs");
const path = require("node:path");
const src = path.join(process.argv[2], "waylandcomp/src");
const marker = "ng_release_signaled_display";
function patch(file, anchor, replacement) {
    const p = path.join(src, file);
    const s = fs.readFileSync(p, "utf8").replaceAll("\r", "");
    if (s.includes(marker)) return;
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
