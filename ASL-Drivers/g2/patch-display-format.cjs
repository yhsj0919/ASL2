const fs = require('node:fs');
const path = require('node:path');
const target = path.join(process.argv[2], 'waylandcomp/src/display_buffers.c');
const source = fs.readFileSync(target, 'utf8');
const old = 'case DRM_ARGB8888: case DRM_XRGB8888: return modifier == MOD_QCOM_COMPRESSED ? AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM : 0;';
const replacement = 'case DRM_ARGB8888: case DRM_XRGB8888: return modifier == MOD_QCOM_COMPRESSED ? AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM : (modifier == 0 ? 5u : 0u); /* Android BGRA8888 */';
if (source.includes(replacement)) process.exit(0);
const current = source.includes(old) ? old : replacement.replace("(modifier == 0 ? 5u : 0u)", "5u");
if (!source.includes(current)) throw Error('BGRA display buffer format anchor missing');
fs.writeFileSync(target, source.replace(current, replacement));


