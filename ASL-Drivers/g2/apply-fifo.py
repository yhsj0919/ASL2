"""Optional fifth FIFO image for NG display-buffer sessions."""
from pathlib import Path
import sys
p = Path(sys.argv[1]) / 'src/vulkan/wsi/wsi_common_wayland.c'
s = p.read_text()
if 'NG_WSI_FIFO_IMAGES' in s:
    sys.exit(0)
a = '   size_t size = sizeof(*chain) + MAX2(WSI_WL_BUMPED_NUM_IMAGES, pCreateInfo->minImageCount)'
b = '   chain->base.image_count = num_images;'
assert s.count(a) == s.count(b) == 1
s = s.replace(a, '''   const char *depth = getenv("NG_WSI_FIFO_IMAGES");
   const bool ng_fifo5 = depth && strcmp(depth, "5") == 0 &&
                         getenv("NG_WAYLAND_GRALLOC_DIR");
   const uint32_t capacity = MAX2(WSI_WL_BUMPED_NUM_IMAGES, ng_fifo5 ? 5u : 0u);
   size_t size = sizeof(*chain) + MAX2(capacity, pCreateInfo->minImageCount)''')
s = s.replace(b, '''   if (ng_fifo5 && buffer_type == WSI_WL_BUFFER_NATIVE &&
       present_mode == VK_PRESENT_MODE_FIFO_KHR && num_images == 4)
      num_images = 5;
''' + b)
p.write_text(s)

