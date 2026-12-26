const fs=require('node:fs');
const path=require('node:path');
const p=path.join(process.argv[2],'waylandcomp/src/ahb_swapchain.c');
let s=fs.readFileSync(p,'utf8').replaceAll('\r','');
if(s.includes('NG display release signaled')) process.exit(0);
const insert=`
    if (!ab->video_lease) {
        struct sync_file_info info = {0};
        if (ioctl(fd, SYNC_IOC_FILE_INFO, &info) != 0 || info.status != 1) {
            droiddeck_log("layer", "NG display release error token=%llu status=%d; retaining",
                           (unsigned long long)ab->id, info.status);
            ab->on_layer = 1;
            close(ab->fence_fd);
            ab->fence_fd = -1;
            return 0;
        }
        droiddeck_log("layer", "NG display release signaled token=%llu fd=%d",
                       (unsigned long long)ab->id, fd);
    }`;
const hook='    ab->fence_src = NULL;\n    if (ab->video_lease) {';
if(!s.includes(hook))throw Error('release callback missing');
s='#include <linux/sync_file.h>\n'+s.replace(hook,'    ab->fence_src = NULL;'+insert+'\n    if (ab->video_lease) {')
    .replace('if (ab->video_lease && fd < -1)','if (fd < -1)')
    .replace('video lease: display retirement unconfirmed','NG display retirement unconfirmed');
const begin=s.indexOf('    if (fd >= 0) {\n        struct droiddeck_dma_buf_sync_file imp');
const end=s.indexOf('    send_deferred_release(ab);',begin);
if(begin<0||end<=begin)throw Error('release import block missing');
s=s.slice(0,begin)+`    if (fd >= 0) {
        ab->fence_fd = fd;
        ab->fence_src = wl_event_loop_add_fd(g_loop, fd, WL_EVENT_READABLE,
                                           on_fence_readable, ab);
        if (ab->fence_src) return;
        droiddeck_log("layer", "NG release watcher unavailable; retaining token=%llu",
                       (unsigned long long)id);
        close(fd);
        ab->fence_fd = -1;
        ab->on_layer = 1;
        return;
    }
    droiddeck_log("layer", "NG display already released token=%llu", (unsigned long long)id);
`+s.slice(end);
fs.writeFileSync(p,s);

