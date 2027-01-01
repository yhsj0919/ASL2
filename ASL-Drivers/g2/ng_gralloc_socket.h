/* SPDX-License-Identifier: MIT */
#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

struct ng_gralloc_request {
   uint32_t magic, version, operation, width, height, format, stride, offset;
   uint64_t size, id, modifier;
};

struct ng_gralloc_reply {
   uint32_t magic, status;
   uint64_t id, size;
};

// GBM 尚未开始绘制，允许按 gralloc 返回的真实步长重新申请一次。
// 仅 ALLOC 请求用空闲的 id 字段声明此能力。状态 2 不携带 fd 或租约，
// size 为建议的每行字节数。固定布局的 Vulkan WSI 始终保留 id = 0。
#define NG_GRALLOC_ALLOW_STRIDE 0x4e47424dU
#define NG_GRALLOC_RETRY_STRIDE 2u

static int
ng_gralloc_connect(const char *directory)
{
   struct sockaddr_un addr = { .sun_family = AF_UNIX };
   if (!directory || directory[0] != '/' ||
       snprintf(addr.sun_path, sizeof(addr.sun_path), "%s/droiddeck-display-buffers",
                directory) >= sizeof(addr.sun_path))
      return -1;

   int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
   if (fd < 0)
      return -1;

   struct timeval timeout = { .tv_usec = 250000 };
   if (setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout)) ||
       setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout)) ||
       connect(fd, (struct sockaddr *)&addr, sizeof(addr))) {
      close(fd);
      return -1;
   }
   return fd;
}


