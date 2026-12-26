const fs=require('node:fs');
const path=require('node:path');
const p=path.join(process.argv[2],'waylandcomp/src/sc_layer.c');
let s=fs.readFileSync(p,'utf8').replaceAll('\r','');
if(!s.includes('NG_PRESENT_FENCE_TRACE')){
    const anchor='getenv("ASL_VIDEO_DIRECT_TRACE") ? token : NULL;';
    if(!s.includes(anchor))throw Error('present trace hook missing');
    s=s.replace('void *video_token = color && color->dataspace == DROIDDECK_ADATASPACE_BT709_SRGB_LIMITED &&\n                        '+anchor,
      'void *video_token = (getenv("NG_PRESENT_FENCE_TRACE") ||\n                        (color && color->dataspace == DROIDDECK_ADATASPACE_BT709_SRGB_LIMITED &&\n                         getenv("ASL_VIDEO_DIRECT_TRACE"))) ? token : NULL;');
    if(!s.includes('NG_PRESENT_FENCE_TRACE'))throw Error('present trace patch did not apply');
    fs.writeFileSync(p,s);
}
