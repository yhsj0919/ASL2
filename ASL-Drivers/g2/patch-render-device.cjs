// linux-dmabuf 默认反馈必须标出驱动实际使用的设备。Android 上可能只有
// kbase 或 KGSL，也可能能 stat 到无权打开的 DRM 节点。以可用 fd 核实设备号。
const fs = require('node:fs');
const path = require('node:path');
const target = path.join(process.argv[2], 'waylandcomp/src/wl_dmabuf.c');
const src = fs.readFileSync(target, 'utf8').replace(/\r\n/g, '\n');
const before = `static dev_t dmabuf_render_node(void) {
    static const char *nodes[] = {"/dev/dri/renderD128", "/dev/dri/renderD129", "/dev/dri/card0"};
    struct stat st;
    if (g_no_render_node) return 0;
    for (size_t i = 0; i < sizeof(nodes) / sizeof(nodes[0]); i++)
        if (!stat(nodes[i], &st) && S_ISCHR(st.st_mode)) return st.st_rdev;
    return 0;
}`;
// 增量构建可能保留上一版只补了 Mali 节点的派生文件。
const legacy = before.replace('"/dev/dri/card0"', '"/dev/dri/card0", "/dev/mali0"');
// 高通手机可能同时有 msm_drm 显示节点和 KGSL 计算节点。Turnip KGSL
// 导出的设备号取自后者，不能让一个恰好可打开的显示节点覆盖该反馈。
const after = `static dev_t dmabuf_render_node(void) {
    static const char *nodes[] = {"/dev/kgsl-3d0", "/dev/dri/renderD128", "/dev/dri/renderD129",
                                  "/dev/dri/card0", "/dev/mali0"};
    if (g_no_render_node) return 0;
    for (size_t i = 0; i < sizeof(nodes) / sizeof(nodes[0]); i++) {
        struct stat node, opened;
        if (lstat(nodes[i], &node) || !S_ISCHR(node.st_mode) || !node.st_rdev) continue;
        int fd = open(nodes[i], O_RDWR | O_CLOEXEC | O_NOFOLLOW);
        if (fd < 0) continue;
        int match = !fstat(fd, &opened) && S_ISCHR(opened.st_mode) && opened.st_rdev == node.st_rdev;
        close(fd);
        if (match) return node.st_rdev;
    }
    return 0;
}`;
if (src.includes(after)) process.exit(0);
const anchor = src.includes(legacy) ? legacy : before;
if (src.split(anchor).length !== 2) throw Error('Unexpected dmabuf_render_node layout');
fs.writeFileSync(target, src.replace(anchor, after));
