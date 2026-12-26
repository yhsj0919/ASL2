"""Keep genuine G2 sync_file exports valid after device initialization.

Apply only to the private 079c7bf build tree. No new ioctl or device
capability. Pending submissions always use the producer's fence or wait.
"""
import sys
from pathlib import Path

path = Path(sys.argv[1]) / "src/panfrost/lib/kmod/kbase_kmod.c"
source = path.read_text()
marker = "/* NG: bounded completed exports, v1. */"
if marker in source:
    if source.count(marker) != 1 or source.count("ks_mark_complete(o);") != 3:
        raise RuntimeError("incomplete G2 sync-file update")
    sys.exit(0)


def replace(old, new, count=1):
    global source
    if source.count(old) != count:
        raise RuntimeError("unexpected G2 sync-file source: " + old[:70])
    source = source.replace(old, new)


replace("ks_set_state(o, KS_SIGNALED, -1);", "ks_mark_complete(o);", 3)
anchor = "static uint64_t ks_now(void);"
replace(anchor, """/* NG: bounded completed exports, v1. */
struct ng_sync_provider {
   struct util_sync_provider base;
   int reservation;
};

/* The driver normally exports the completion of a Vulkan payload which
 * has no sync_file by exporting an empty reservation. Prepare that one
 * page using the device's allowed heap during initialization. Never keep
 * the heap open here, nor use this reservation for a pending submission. */
static int
ng_completion_reservation(void)
{
   int heap = open("/dev/dma_heap/system-uncached", O_RDONLY | O_CLOEXEC);
   if (heap < 0)
      return -1;
   struct kbase_dma_heap_allocation_data alloc = {
      .len = 4096, .fd_flags = O_RDWR | O_CLOEXEC,
   };
   int ret = ioctl(heap, KBASE_DMA_HEAP_IOCTL_ALLOC, &alloc);
   close(heap);
   return ret ? -1 : (int)alloc.fd;
}

/* Hold the exact producer fence through the completion/export race. A
 * reset, new submission or destruction still closes it in ks_set_state. */
static void
ks_mark_complete(struct ks_obj *o)
{
   int fd = o->fd;
   o->fd = -1;
   ks_set_state(o, KS_SIGNALED, fd);
}

/* Invalid descriptors and error fences are not successful completions. */
static int
ng_fence_ready(struct pollfd *pfd)
{
   int ret;
   do { ret = poll(pfd, 1, 0); } while (ret < 0 && errno == EINTR);
   if (ret < 0)
      return -errno;
   if (pfd->revents & (POLLERR | POLLHUP | POLLNVAL))
      return -EIO;
   return (pfd->revents & POLLIN) != 0;
}

""" + anchor)
replace("""            if (o->fd < 0 || poll(&pfd, 1, 0) > 0)
               ks_mark_complete(o);""", """            int ready = o->fd < 0 ? -EINVAL : ng_fence_ready(&pfd);
            if (ready < 0)
               return ready;
            if (ready)
               ks_mark_complete(o);""")
replace("""            if (poll(&pfd, 1, 0) > 0) {
               ks_mark_complete(o);""", """            int ready = ng_fence_ready(&pfd);
            if (ready < 0)
               return ready;
            if (ready) {
               ks_mark_complete(o);""")
replace("""   if (fd < 0 || poll(&pfd, 1, 0) > 0)
      return ks_signal(p, &handle, 1);""", """   if (fd == -1)
      return ks_signal(p, &handle, 1);
   int ready = fd < 0 ? -EINVAL : ng_fence_ready(&pfd);
   if (ready < 0)
      return ks_ret(ready);""")
replace("         o->fd = dup(fd);", "         o->fd = fcntl(fd, F_DUPFD_CLOEXEC, 0);")
replace("""      ks_set_state(o, KS_SUBMITTED, copy);
      o->external = true;""", """      ks_set_state(o, ready ? KS_SIGNALED : KS_SUBMITTED, copy);
      o->external = !ready;""")
replace("   return ks_ret(ready);\n   const int copy = dup(fd);",
        "   return ks_ret(ready);\n   const int copy = fcntl(fd, F_DUPFD_CLOEXEC, 0);")
replace("if (o && o->state == KS_SUBMITTED) {\n      if (o->fd >= 0) {",
        "if (o && (o->state == KS_SUBMITTED || o->state == KS_SIGNALED)) {\n      if (o->fd >= 0) {")
replace("""         /* The GPU is still at it: hand out the fence-trigger sync file. */
         *out_fd = dup(o->fd);""",
        """         /* This signal has a native fence, possibly already complete. */
         *out_fd = fcntl(o->fd, F_DUPFD_CLOEXEC, 0);""")
replace("""      /* Submitted without a sync file: all that is left is to wait for the GPU. */
      ret = ks_wait_locked(&handle, 1, deadline, 0, NULL);""",
        """      if (o->state == KS_SUBMITTED)
         ret = ks_wait_locked(&handle, 1, deadline, 0, NULL);
      if (!ret) {
         o = ks_get(handle);
         if (!o || o->state != KS_SIGNALED)
            ret = -EINVAL;
      }
   } else if (!ret) {
      ret = -EINVAL;""")
start = source.index("   /* Vulkan permits -1 for an already signaled payload")
end = source.index("\n}\n", start)
replace(source[start:end], """   /* ks_wait_locked proved completion under ks_lock. Only Vulkan's
    * already-signaled -1 payload needs materializing for EGL here. */
   const int reservation = ((struct ng_sync_provider *)p)->reservation;
   if (reservation < 0)
      return ks_ret(-ENODEV);
   struct dma_buf_export_sync_file sync = { .flags = DMA_BUF_SYNC_READ };
   if (ioctl(reservation, DMA_BUF_IOCTL_EXPORT_SYNC_FILE, &sync))
      return ks_ret(-errno);
   *out_fd = sync.fd;
   return 0;""")
replace("ks_finalize(struct util_sync_provider *p)\n{\n   free(p);",
        """ks_finalize(struct util_sync_provider *p)
{
   int fd = ((struct ng_sync_provider *)p)->reservation;
   if (fd >= 0)
      close(fd);
   free(p);""")
replace("""   struct util_sync_provider *p = calloc(1, sizeof(*p));
   if (!p)
      return NULL;""", """   struct ng_sync_provider *provider = calloc(1, sizeof(*provider));
   if (!provider)
      return NULL;
   provider->reservation = ng_completion_reservation();
   struct util_sync_provider *p = &provider->base;""")
path.write_text(source)
