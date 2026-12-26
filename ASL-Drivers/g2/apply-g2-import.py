"""Second step for the G2 tree. Retry with the original private blit on import failure."""
from pathlib import Path
import sys
w = Path(sys.argv[1]) / 'src/vulkan/wsi'
d = w/'wsi_common_drm.c'
c = w/'wsi_common_wayland.c'
s = d.read_text()
if 'wsi->force_drm_buffer_blit' not in s or 'ng_require_import' in s:
    sys.exit(0)
assert '#include "ng_gralloc_drm.inc"' in s
s = s.replace('#include "ng_gralloc_drm.inc"', '''#include "ng_gralloc_drm.inc"
_Thread_local bool ng_require_import;''').replace('|| wsi->force_drm_buffer_blit)', '|| (wsi->force_drm_buffer_blit && !ng_require_import))')
idx = s.index('   if (result != VK_SUCCESS)',s.index('result = ng_gralloc_try_import('))
s = s[:idx]+'''   if (ng_require_import && result != VK_SUCCESS)
      return VK_ERROR_FORMAT_NOT_SUPPORTED;
'''+s[idx:]
t = c.read_text()

t = t.replace('extern _Thread_local int ng_gralloc_peer;', '''extern _Thread_local int ng_gralloc_peer;
extern _Thread_local bool ng_require_import;
static _Thread_local bool ng_retry_blit;''')
start = t.index('wsi_wl_surface_create_swapchain(VkIcdSurfaceBase')
a,b=t[:start],t[start:]
b=b.replace('   VkResult result;', '''   VkResult result;
   bool direct = false;
   const bool prev = ng_require_import;''',1)
idx=b.index('   result = wsi_swapchain_init(')
b=b[:idx]+'''   direct = !ng_retry_blit && buffer_type == WSI_WL_BUFFER_NATIVE &&
            wsi_device->force_drm_buffer_blit && num_drm_modifiers &&
            getenv("NG_WAYLAND_GRALLOC_DIR") &&
            !wsi_wl_use_explicit_sync(wsi_wl_surface->display, wsi_device);
   uint64_t linear = 0;
   if (direct) {
      direct = false;
      for (uint32_t m = 0; m < num_drm_modifiers; m++)
         if (drm_modifiers[m] == 0) direct = true;
      if (direct) {
         /* Android reports a synthetic main device. Require a successful
          * DMA-BUF import for every image before accepting this candidate. */
         drm_image_params.same_gpu = true;
         num_drm_modifiers = 1;
         drm_modifiers = &linear;
      }
   }
   ng_require_import = direct;
'''+b[idx:]
b=b.replace('pCreateInfo, image_params, pAllocator);','pCreateInfo, image_params, pAllocator);\n   ng_require_import = prev;',1)
b=b.replace('      result = wsi_wl_image_init(chain,','      ng_require_import = direct;\n      result = wsi_wl_image_init(chain,',1)
idx=b.index('      if (result != VK_SUCCESS)',b.index('result = wsi_wl_image_init(chain,'))
b=b[:idx]+'      ng_require_import = prev;\n'+b[idx:]
idx=b.index('   assert(result != VK_SUCCESS);',b.index('fail_free_wl_images:'))
b=b[:idx]+'''   if (direct && result == VK_ERROR_FORMAT_NOT_SUPPORTED) {
      VkSwapchainCreateInfoKHR retry = *pCreateInfo;
      retry.oldSwapchain = VK_NULL_HANDLE;
      ng_retry_blit = true;
      result = wsi_wl_surface_create_swapchain(icd_surface, device, wsi_device,
                                              &retry, pAllocator, swapchain_out);
      ng_retry_blit = false;
      return result;
   }
'''+b[idx:]
assert b.count('ng_require_import = prev;') == 2
d.write_text(s)
c.write_text(a+b)

