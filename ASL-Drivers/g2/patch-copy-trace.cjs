const fs = require('node:fs');
const path = require('node:path');
const target = path.join(process.argv[2], 'waylandcomp/src/compositor.c');
let source = fs.readFileSync(target, 'utf8');
const original = '    if (rendered && copy) g_perf.copy_scenes++;';
const replacement = `    if (rendered && copy) {
        g_perf.copy_scenes++;
        if (getenv("NG_PRESENT_FENCE_TRACE"))
            droiddeck_log("perf", "copy scene at %lld: output %dx%d scene %dx%d draws=%d reason=%s",
                          (long long)t_scene, g_configured_w, g_configured_h, w, h, dl.n,
                          hdr_copy ? hdr_copy : "compositor pass");
    }`;
if (!source.includes(replacement)) {
    if (!source.includes(original)) throw Error('Composition counter anchor missing');
    source = source.replace(original, replacement);
}

const composedFallback = `    } else {
        rendered = render_composed_after_layer(w, h, &dl) == 0;
        copy = 1;
        hdr_copy = ov_blocks`;
const emptyScene = `    } else if (dl.n == 0 && hdr_route == 0 && !cursor_on && !cardboard &&
               !framegen && !bfi && !fx_on && !g_video_unimported && !g_hdr_unimported) {
        /* There are no client buffers to sample. Queue (or retain) the black
         * base before hiding any previously presented display layer. */
        rendered = vkp_base_black(w, h) == 0;
        if (rendered) sc_layer_hide();
    } else {
        rendered = render_composed_after_layer(w, h, &dl) == 0;
        copy = 1;
        hdr_copy = ov_blocks`;
if (!source.includes(emptyScene)) {
    if (!source.includes(composedFallback)) throw Error('Empty-scene render anchor missing');
    source = source.replace(composedFallback, emptyScene);
}
fs.writeFileSync(target, source);
