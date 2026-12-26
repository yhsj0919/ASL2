#!/usr/bin/env python3
"""Apply the NG display-buffer allocation to a disposable PanVK WSI tree."""
from pathlib import Path
import re
import shutil
import sys

tool = Path(__file__).resolve().parent
wsi = Path(sys.argv[1]).resolve() / "src/vulkan/wsi"
drm = wsi / "wsi_common_drm.c"
wayland = wsi / "wsi_common_wayland.c"
source = drm.read_text()
client = wayland.read_text()
if "ng_gralloc_drm.inc" in source:
    raise SystemExit("Use a clean source tree")
# Both pinned trees have a forward declaration and one implementation.
anchor = re.search(r"static VkResult\s+wsi_create_native_image_mem\([^;{}]+\)\s*\{", source)
if not anchor:
    raise SystemExit("Native image allocation function missing")
start = anchor.start()
end = source.index("\n#define WSI_PRIME_LINEAR_STRIDE_ALIGN", start)
body = source[start:end]
old_start = body.index("   result = wsi->AllocateMemory(chain->device, &memory_info,")
old_end = body.index("\n   if (info->drm_mod_list", old_start)
block = """   result = ng_gralloc_try_import(chain, info, image, &memory_info,
                                  &memory_dedicated_info, &memory_wsi_info);
   if (result != VK_SUCCESS) {
      result = wsi->AllocateMemory(chain->device, &memory_info,
                                   &chain->alloc, &image->memory);
      if (result != VK_SUCCESS)
         return result;

      result = wsi_init_image_dmabuf_fd(chain, image, false);
      if (result != VK_SUCCESS)
         return result;
   }
"""
source = source[:start] + '#include "ng_gralloc_drm.inc"\n\n' + body[:old_start] + block + body[old_end:] + source[end:]
anchor = re.search(r"static VkResult\s+wsi_wl_image_init\([^{}]+\)\s*\{", client)
if not anchor:
    raise SystemExit("Wayland image initialization missing")
start = anchor.start()
end = client.index("\nstatic void\nwsi_wl_swapchain_images_free", start)
body = client[start:end]
init = """   const char *directory = getenv("NG_WAYLAND_GRALLOC_DIR");
   const int previous_peer = ng_gralloc_peer;
   const uint32_t previous_format = ng_gralloc_format;
   const bool previous_imported = ng_gralloc_imported;
   int allocation_peer = -1;
   if (chain->buffer_type == WSI_WL_BUFFER_NATIVE &&
       (chain->drm_format == DRM_FORMAT_ABGR8888 ||
        chain->drm_format == DRM_FORMAT_XBGR8888 ||
        chain->drm_format == DRM_FORMAT_ARGB8888 ||
        chain->drm_format == DRM_FORMAT_XRGB8888))
      allocation_peer = ng_gralloc_connect(directory);
   ng_gralloc_peer = allocation_peer;
   ng_gralloc_format = chain->drm_format;
   ng_gralloc_imported = false;
   result = wsi_create_image(&chain->base, &chain->base.image_info,
                             &image->base);
   const bool imported = ng_gralloc_imported;
   ng_gralloc_peer = previous_peer;
   ng_gralloc_format = previous_format;
   ng_gralloc_imported = previous_imported;
   if (result != VK_SUCCESS) {
      if (allocation_peer >= 0)
         close(allocation_peer);
      return result;
   }
"""
old_start = body.index("   result = wsi_create_image(")
old_end = body.index("\n   switch", old_start)
body = body[:old_start] + init + body[old_end:]
old = "   return VK_SUCCESS;\n\nfail_image:"
if old not in body:
    raise SystemExit("Wayland success and cleanup anchor missing")
body = body.replace(old, """   /* Keep the display-buffer lease alive until the compositor has adopted
    * the DMA-BUF inode in create_immed. After that the wl_buffer owns a
    * separate AHardwareBuffer reference and the host gates its release. */
   if (imported && wl_display_roundtrip_queue(display->wl_display, display->queue) < 0)
      goto fail_image;
   if (allocation_peer >= 0)
      close(allocation_peer);
   return VK_SUCCESS;

fail_image:
   if (allocation_peer >= 0)
      close(allocation_peer);
   if (image->wayland_buffer.buffer)
      loader_wayland_buffer_destroy(&image->wayland_buffer);""")
decl = """#include "ng_gralloc_socket.h"

extern _Thread_local int ng_gralloc_peer;
extern _Thread_local uint32_t ng_gralloc_format;
extern _Thread_local bool ng_gralloc_imported;

"""
client = client[:start] + decl + body + client[end:]
for name in ("ng_gralloc_socket.h", "ng_gralloc_drm.inc"):
    shutil.copyfile(tool / name, wsi / name)
drm.write_text(source)
wayland.write_text(client)



# The Manet tree has no force_drm_buffer_blit guard.
import subprocess
subprocess.run([sys.executable, tool / "apply-g2-import.py", sys.argv[1]], check=True)
subprocess.run([sys.executable, tool / "apply-fifo.py", sys.argv[1]], check=True)
