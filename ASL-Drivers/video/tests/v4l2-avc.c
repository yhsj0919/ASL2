/* ARM64 Linux acceptance. Default: unmodified MMAP/EXPBUF contract.
 * "lease": opt into the independent decoder's per-generation export.
 * "pressure": retain 13 frames across a second trip round the capture ring.
 * "retire": close the queue while the first frame is still outstanding. */
#define _GNU_SOURCE
#include <dirent.h>
#include <stdio.h>
#include <stdlib.h>
#include <linux/dma-buf.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include "../m2m-queue.h"
#define CHECK(expr) do { if (!(expr)) { \
    fprintf(stderr,"ng-avc: %d %s failed errno=%d\n",__LINE__,#expr,errno); exit(1); \
} } while(0)

static unsigned verify_buffer(int fd, uint32_t size, int device, unsigned index,
                              uint32_t pitch, uint32_t uv, unsigned *digest)
{
    struct dma_buf_sync sync = { .flags = DMA_BUF_SYNC_READ | DMA_BUF_SYNC_START };
    unsigned char *map = mmap(NULL, size, PROT_READ, MAP_SHARED, fd, 0);
    CHECK(map != MAP_FAILED);
    void *view = NULL;
    if (device >= 0) {
        struct v4l2_buffer b = {.type=NG_CAPTURE,.index=index};
        CHECK(!ioctl(device, VIDIOC_QUERYBUF, &b));
        CHECK(b.length == size && b.memory == V4L2_MEMORY_MMAP);
        CHECK(mmap(NULL, size + 1, PROT_READ, MAP_SHARED, device, b.m.offset) == MAP_FAILED && errno == EINVAL);
        CHECK(mmap(NULL, size, PROT_READ, MAP_PRIVATE, device, b.m.offset) == MAP_FAILED && errno == EINVAL);
        view = mmap64(NULL, size, PROT_READ, MAP_SHARED, device, b.m.offset);
        CHECK(view != MAP_FAILED);
    }
    CHECK(!ioctl(fd, DMA_BUF_IOCTL_SYNC, &sync));
    if (view) CHECK(!memcmp(view, map, size));
    unsigned hash = 2166136261u, low = 255, high = 0;
    CHECK(pitch >= 1280 && uv >= pitch * 720 && size >= uv + pitch * 359 + 1280);
    for (uint32_t i = 0; i < 1280 * 1080; i += 257) {
        const unsigned char pixel = map[(i < 1280 * 720 ? 0 : uv - pitch * 720) +
                                         (i / 1280) * pitch + i % 1280];
        if (i < 1280 * 720) {
            if (pixel < low) low = pixel;
            if (pixel > high) high = pixel;
            hash = (hash ^ pixel) * 16777619u;
        }
        *digest = (*digest ^ pixel) * 16777619u;
    }
    sync.flags = DMA_BUF_SYNC_READ | DMA_BUF_SYNC_END;
    CHECK(!ioctl(fd, DMA_BUF_IOCTL_SYNC, &sync));
    if (view) CHECK(!munmap(view, size));
    CHECK(!munmap(map, size));
    CHECK(high > low + 30);
    return hash;
}

int main(int argc, char **argv)
{
    int found = 0;
    struct ng_capture s = {.fd=-1};
    static unsigned char packet[NG_M2M_MAX_PACKET];
    FILE *in;
    alarm(70);
    enum { KEEP = 13 };
    struct ng_frame_export held[KEEP];
    unsigned hashes[KEEP], count = 0;
    const int pressure = argc == 3 && !strcmp(argv[2],"pressure");
    const int retire = argc == 3 && !strcmp(argv[2],"retire");
    const int leases = pressure || retire || (argc == 3 && !strcmp(argv[2],"lease"));
    CHECK(argc == 2 || leases);
    unsigned digest = 2166136261u;
    in = fopen(argv[1], "rb");
    CHECK(in);
    DIR *dir = opendir("/dev");
    CHECK(dir);
    struct dirent *ent;
    while ((ent=readdir(dir))) found |= !strcmp(ent->d_name, NG_M2M_NAME);
    closedir(dir);
    CHECK(found);
    struct stat endpoint;
    CHECK(!lstat("/dev/" NG_M2M_NAME, &endpoint) && S_ISSOCK(endpoint.st_mode));
    CHECK(!access("/dev/" NG_M2M_NAME, R_OK | W_OK));
    CHECK(!ng_capture_open(&s, 1280, 720, leases ? 16 : 8));
    if (leases) {
        CHECK(!ng_enable_frame_leases(s.fd));
        CHECK(ng_export_capture(s.fd, 0) == -1 && errno == EBUSY);
    } else {
        int probe=ng_export_capture(s.fd,0);
        CHECK(probe >= 0 && !close(probe));
        CHECK(ng_enable_frame_leases(s.fd) == -1 && errno == EBUSY);
    }
    struct v4l2_format bad = {.type=NG_CAPTURE, .fmt.pix.pixelformat=V4L2_PIX_FMT_MJPEG};
    CHECK(ioctl(s.fd, VIDIOC_TRY_FMT, &bad) == -1 && errno == EINVAL);
    CHECK(ng_export_capture(s.fd, s.count) == -1 && errno == EINVAL);
    CHECK(ng_queue_capture(s.fd, 0) == -1 && errno == EBUSY);
    fprintf(stderr,"ng-avc: allocated=%u pitch=%u bytes=%u invalid=denied busy=denied\n",
            s.count, s.pitch, s.frame_size);
    unsigned submitted = 0, received = 0, first = 0, last = 0, drain = 0, done = 0;
    uint32_t n = 0;
    while (!done) {
        int progress = 0;
        if (submitted < 450) {
            if (!n) {
                CHECK(fread(&n, 4, 1, in) == 1 && n && n <= sizeof(packet));
                CHECK(fread(packet, n, 1, in) == 1);
            }
            if (!ng_submit_access_unit(s.fd, packet, n, submitted * 1000000ULL / 30)) {
                submitted++; n=0; progress=1;
            } else CHECK(errno == EAGAIN);
        } else if (!drain) {
            if (!ng_capture_drain(s.fd)) drain=1;
            else CHECK(errno == EAGAIN);
        }
        struct v4l2_buffer r;
        if (!ng_receive_capture(s.fd, &r)) {
            CHECK(r.index < s.count);
            int park=0;
            for (unsigned i=0; i<count; ++i) CHECK(r.index!=held[i].index);
            done = !!(r.flags & V4L2_BUF_FLAG_LAST);
            if (r.bytesused) {
                int64_t pts = r.timestamp.tv_sec * 1000000 + r.timestamp.tv_usec;
                CHECK(pts == (int64_t)received * 1000000 / 30);
                CHECK(r.sequence == received && r.bytesused == s.frame_size);
                struct ng_frame_export lease = {0};
                int fd;
                if (leases) {
                    struct v4l2_buffer stale = r;
                    ++stale.sequence;
                    if (!received) CHECK(ng_export_frame(s.fd,&stale,&lease)==-1 && errno==ESTALE && lease.fd==-1);
                    CHECK(!ng_export_frame(s.fd,&r,&lease));
                    fd = lease.fd;
                } else {
                    fd = ng_export_capture(s.fd, r.index);
                }
                CHECK(fd >= 0 && (fcntl(fd, F_GETFD) & FD_CLOEXEC));
                int compare = !leases && (received == 0 || received == 449);
                unsigned hash = verify_buffer(fd, leases ? lease.size : r.bytesused, compare ? s.fd : -1, r.index,
                                              leases ? lease.stride : s.pitch, leases ? lease.uv_offset : s.y_size, &digest);
                park = (pressure && received < KEEP) || (retire && !received);
                if (park) {
                    CHECK(count < KEEP);
                    held[count] = lease;
                    hashes[count++] = hash;
                } else CHECK(!close(fd));
                if (!received) first=hash;
                last=hash;
                received++;
            }
            if (!done && !park) {
                CHECK(!ng_queue_capture(s.fd, r.index));
                if (leases && received==1) {
                    struct ng_frame_export stale;
                    CHECK(ng_export_frame(s.fd,&r,&stale)==-1 && errno==ESTALE && stale.fd==-1);
                }
            }
            if (pressure && received == 30) {
                CHECK(count == KEEP);
                for (unsigned i=0; i<count; ++i) {
                    unsigned check=0;
                    const struct ng_frame_export *f=&held[i];
                    CHECK(verify_buffer(f->fd,f->size,-1,f->index,f->stride,f->uv_offset,&check)==hashes[i]);
                    CHECK(!close(f->fd));
                    CHECK(!ng_queue_capture(s.fd,f->index));
                }
                fprintf(stderr,"ng-avc: retained=%u unchanged=ok released=ok\n",count);
                count=0;
            }
            progress=1;
        } else CHECK(errno == EAGAIN);
        if (!progress) usleep(1000);
    }
    CHECK(fgetc(in) == EOF && feof(in));
    fclose(in);
    ng_capture_close(&s);
    if (retire) {
        CHECK(count==1 && !close(held[0].fd));
        fprintf(stderr,"ng-avc: outstanding=1 streamoff=ok\n");
    } else CHECK(count==0);
    CHECK(submitted == 450 && received == submitted && first != last && drain);
    fprintf(stderr,"ng-avc: submitted=%u received=%u pts=ok dma_sync=ok %s first=%08x last=%08x yuv=%08x eos=ok\n",
            submitted,received,leases?"lease=ok stale=denied":"mmap=ok",first,last,digest);
    return 0;
}
