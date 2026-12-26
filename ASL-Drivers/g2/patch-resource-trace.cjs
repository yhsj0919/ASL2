const fs = require("node:fs");
const path = require("node:path");

function patch(name, edits) {
    const file = path.join(process.argv[2], "waylandcomp", "src", name);
    let source = fs.readFileSync(file, "utf8");
    for (const [before, after] of edits) {
        if (source.includes(after)) continue;
        if (!source.includes(before)) throw new Error(`Missing resource trace anchor in ${name}: ${before}`);
        source = source.replace(before, after);
    }
    fs.writeFileSync(file, source);
}

patch("ahb_swapchain.c", [
    ["    struct wl_client *client;\n    struct wl_resource *resource;",
     "    struct wl_client *client;\n    pid_t owner_pid;\n    struct wl_resource *resource;"],
    ["static void buf_free(struct ahb_buf *ab) {",
`static void trace_client_buffer(const struct ahb_buf *ab, const char *phase) {
    if (!getenv("NG_PRESENT_FENCE_TRACE")) return;
    struct stat st = {0};
    int fd = droiddeck_dmabuf_fd(ab->b);
    if (fd >= 0) fstat(fd, &st);
    droiddeck_log("resource", "%s pid=%d token=%llu dmabuf=%d inode=%llu fence=%d on_layer=%d",
                  phase, (int)ab->owner_pid, (unsigned long long)ab->id, fd,
                  (unsigned long long)st.st_ino, ab->fence_fd, ab->on_layer);
}

static void buf_free(struct ahb_buf *ab) {`],
    ["    AHardwareBuffer_release(ab->ahb);", "    trace_client_buffer(ab, \"free\");\n    AHardwareBuffer_release(ab->ahb);"],
    ["    ab->release_pending = 0;\n    maybe_free(ab);",
     "    ab->release_pending = 0;\n    trace_client_buffer(ab, \"resource-destroy\");\n    maybe_free(ab);"],
    ["    ab->client = c;\n    ab->resource = buffer;",
     "    ab->client = c;\n    wl_client_get_credentials(c, &ab->owner_pid, NULL, NULL);\n    ab->resource = buffer;"],
    ["    *droiddeck_dmabuf_ahb_slot(b) = ab;", "    *droiddeck_dmabuf_ahb_slot(b) = ab;\n    trace_client_buffer(ab, \"adopt\");"],
]);

patch("sc_layer.c", [
    ["#include <sys/ioctl.h>", "#include <sys/ioctl.h>\n#include <sys/stat.h>\n#include <dirent.h>"],
    ["    return g_blank;\n}",
`    if (getenv("NG_PRESENT_FENCE_TRACE")) {
        const struct droiddeck_native_handle *handle = api.getNativeHandle(g_blank);
        if (handle) for (int i = 0; i < handle->numFds; ++i) {
            struct stat st = {0};
            if (fstat(handle->data[i], &st) == 0)
                droiddeck_log("resource", "blank-cache fd=%d inode=%llu",
                              handle->data[i], (unsigned long long)st.st_ino);
        }
    }
    return g_blank;
}`],
    ["        s->release_fd = fd;\n        s->busy = 0;",
`        s->release_fd = fd;
        if (fd >= 0 && getenv("NG_PRESENT_FENCE_TRACE"))
            droiddeck_log("resource", "pool-release layer=%s slot=%d fence=%d",
                          ctx->layer->name, ctx->prev_slot, fd);
        s->busy = 0;`],
    ["void sc_layer_window_gone(void) {",
`static void trace_detached_fences(void) {
    if (!getenv("NG_PRESENT_FENCE_TRACE")) return;
    DIR *dir = opendir("/proc/self/fd");
    if (!dir) return;
    struct dirent *entry;
    while ((entry = readdir(dir))) {
        char *end;
        long fd = strtol(entry->d_name, &end, 10);
        if (*end || fd < 0 || fd > INT32_MAX) continue;
        char link[64], name[64];
        snprintf(link, sizeof(link), "/proc/self/fd/%ld", fd);
        ssize_t length = readlink(link, name, sizeof(name) - 1);
        if (length < 0) continue;
        name[length] = 0;
        if (strcmp(name, "anon_inode:sync_file")) continue;
        struct sync_file_info info = {0};
        if (ioctl((int)fd, SYNC_IOC_FILE_INFO, &info) != 0) continue;
        droiddeck_log("resource", "detached-fence fd=%ld name=%.32s status=%d points=%u",
                      fd, info.name, info.status, info.num_fences);
        struct sync_fence_info points[16] = {0};
        if (!info.num_fences || info.num_fences > 16) continue;
        info.sync_fence_info = (uintptr_t)points;
        if (ioctl((int)fd, SYNC_IOC_FILE_INFO, &info) != 0) continue;
        for (uint32_t i = 0; i < info.num_fences && i < 16; ++i)
            droiddeck_log("resource", "detached-fence-point fd=%ld driver=%.32s object=%.32s status=%d",
                          fd, points[i].driver_name, points[i].obj_name, points[i].status);
    }
    closedir(dir);
}

void sc_layer_window_gone(void) {`],
    ["        g_blank = NULL;\n    }\n}",
     "        g_blank = NULL;\n    }\n    trace_detached_fences();\n}"],
]);
