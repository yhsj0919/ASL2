/* SPDX-License-Identifier: MIT */
#include "ng_gralloc_socket.h"
#include <fcntl.h>
#define NG_WSI_DEBUG(...) do { if (getenv("NG_WSI_DEBUG")) fprintf(stderr, __VA_ARGS__); } while (0)

_Thread_local int ng_gralloc_peer = -1;
_Thread_local uint32_t ng_gralloc_format;
_Thread_local bool ng_gralloc_imported;

static int
ng_gralloc_allocate(uint32_t width, uint32_t height, uint32_t stride, uint64_t size)
{
   struct ng_gralloc_request request = {
      .magic = 0x42444444, .version = 1, .operation = 1,
      .width = width, .height = height, .format = ng_gralloc_format,
      .stride = stride, .size = size,
   };

   if (send(ng_gralloc_peer, &request, sizeof(request), MSG_NOSIGNAL) != sizeof(request))
      return -1;

   struct ng_gralloc_reply reply = {0};
   union { struct cmsghdr align; unsigned char bytes[CMSG_SPACE(sizeof(int))]; } control;
   struct iovec iov = { &reply, sizeof(reply) };
   struct msghdr message = {
      .msg_iov = &iov, .msg_iovlen = 1,
      .msg_control = control.bytes, .msg_controllen = sizeof(control.bytes),
   };
   ssize_t received = recvmsg(ng_gralloc_peer, &message, MSG_CMSG_CLOEXEC);
   if (received < 0)
      return -1;
   int fd = -1;
   unsigned descriptors = 0;
   for (struct cmsghdr *c = CMSG_FIRSTHDR(&message); c; c = CMSG_NXTHDR(&message, c)) {
      if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS ||
          c->cmsg_len < CMSG_LEN(0))
         continue;
      size_t count = (c->cmsg_len - CMSG_LEN(0)) / sizeof(int);
      for (size_t i = 0; i < count; i++) {
         int next;
         memcpy(&next, CMSG_DATA(c) + i * sizeof(next), sizeof(next));
         if (descriptors++ == 0)
            fd = next;
         else
            close(next);
      }
   }

   if (received != sizeof(reply) || (message.msg_flags & (MSG_TRUNC | MSG_CTRUNC)) ||
       reply.magic != request.magic || reply.status || reply.size < size || descriptors != 1) {
      if (fd >= 0)
         close(fd);
      return -1;
   }
   return fd;
}

static VkResult
ng_gralloc_try_import(const struct wsi_swapchain *chain,
                      const struct wsi_image_info *info, struct wsi_image *image,
                      const VkMemoryAllocateInfo *normal,
                      const VkMemoryDedicatedAllocateInfo *dedicated,
                      const struct wsi_memory_allocate_info *wsi_info)
{
   NG_WSI_DEBUG("NG WSI peer=%d format=%x explicit=%d tiling=%d errno=%d\n", ng_gralloc_peer, ng_gralloc_format, info->explicit_sync, info->create.tiling, errno);
   if (ng_gralloc_peer < 0 || !ng_gralloc_format || info->explicit_sync ||
       info->create.tiling != VK_IMAGE_TILING_DRM_FORMAT_MODIFIER_EXT)
      { NG_WSI_DEBUG("NG WSI fallback line=%d errno=%d\n", __LINE__, errno); return VK_ERROR_FEATURE_NOT_PRESENT; }

   const struct wsi_device *wsi = chain->wsi;
   VkImageDrmFormatModifierPropertiesEXT properties = {
      .sType = VK_STRUCTURE_TYPE_IMAGE_DRM_FORMAT_MODIFIER_PROPERTIES_EXT,
   };
   if (wsi->GetImageDrmFormatModifierPropertiesEXT(chain->device, image->image,
                                                  &properties) != VK_SUCCESS ||
       properties.drmFormatModifier != DRM_FORMAT_MOD_LINEAR)
      { NG_WSI_DEBUG("NG WSI fallback line=%d errno=%d\n", __LINE__, errno); return VK_ERROR_FEATURE_NOT_PRESENT; }
   const VkImageSubresource plane = { .aspectMask = VK_IMAGE_ASPECT_MEMORY_PLANE_0_BIT_EXT };
   VkSubresourceLayout layout;
   wsi->GetImageSubresourceLayout(chain->device, image->image, &plane, &layout);
   const VkExtent3D extent = info->create.extent;
   if (layout.offset || layout.rowPitch > UINT32_MAX ||
       layout.rowPitch < (uint64_t)extent.width * 4)
      { NG_WSI_DEBUG("NG WSI fallback line=%d errno=%d\n", __LINE__, errno); return VK_ERROR_FEATURE_NOT_PRESENT; }
   int fd = ng_gralloc_allocate(extent.width, extent.height, layout.rowPitch,
                                MAX2(normal->allocationSize, layout.rowPitch * extent.height));
   if (fd < 0)
      { NG_WSI_DEBUG("NG WSI fallback line=%d errno=%d\n", __LINE__, errno); return VK_ERROR_FEATURE_NOT_PRESENT; }
   VK_FROM_HANDLE(vk_device, device, chain->device);
   VkMemoryFdPropertiesKHR fd_properties = {
      .sType = VK_STRUCTURE_TYPE_MEMORY_FD_PROPERTIES_KHR,
   };
   if (!device->dispatch_table.GetMemoryFdPropertiesKHR ||
       device->dispatch_table.GetMemoryFdPropertiesKHR(chain->device,
          VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT, fd, &fd_properties) != VK_SUCCESS ||
       !(fd_properties.memoryTypeBits & (1u << normal->memoryTypeIndex))) {
      close(fd);
      { NG_WSI_DEBUG("NG WSI fallback line=%d errno=%d\n", __LINE__, errno); return VK_ERROR_FEATURE_NOT_PRESENT; }
   }
   const VkImportMemoryFdInfoKHR import = {
      .sType = VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR,
      .pNext = wsi_info, .handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT,
      .fd = fd,
   };
   VkMemoryDedicatedAllocateInfo dedicated_import = *dedicated;
   dedicated_import.pNext = &import;
   VkMemoryAllocateInfo allocate = *normal;
   allocate.pNext = &dedicated_import;
   int export_fd = fcntl(fd, F_DUPFD_CLOEXEC, 0);
   if (export_fd < 0) {
      close(fd);
      { NG_WSI_DEBUG("NG WSI fallback line=%d errno=%d\n", __LINE__, errno); return VK_ERROR_FEATURE_NOT_PRESENT; }
   }
   VkResult result = wsi->AllocateMemory(chain->device, &allocate, &chain->alloc, &image->memory);
   if (result != VK_SUCCESS) {
      close(fd);
      close(export_fd);
      return result;
   }
   NG_WSI_DEBUG("NG WSI imported fd=%d\n", export_fd);
   image->dma_buf_fd = export_fd;
   ng_gralloc_imported = true;
   return VK_SUCCESS;
}


