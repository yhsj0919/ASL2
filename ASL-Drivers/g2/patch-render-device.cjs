// linux-dmabuf 默认反馈必须标出驱动实际使用的设备。Android kbase
// 没有 /dev/dri；有 DRM 的机器继续优先使用原有节点，并尊重禁用标志。
const fs = require('node:fs');
const path = require('node:path');
const target = path.join(process.argv[2], 'waylandcomp/src/wl_dmabuf.c');
const src = fs.readFileSync(target, 'utf8').replace(/\r\n/g, '\n');
const before = '"/dev/dri/renderD129", "/dev/dri/card0"};';
const after = '"/dev/dri/renderD129", "/dev/dri/card0", "/dev/mali0"};';
if (src.includes(after)) process.exit(0);
if (src.split(before).length !== 2) throw Error('Unexpected dmabuf_render_node layout');
fs.writeFileSync(target, src.replace(before, after));
