/* Linux userspace V4L2 frontend. Only operates on an already opened
 * instance of our decoder. Other descriptors always go to the kernel. */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/videodev2.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>
#include "m2m-protocol.h"

#define NG_PATH "/run/ng-display/v4l2/" NG_M2M_NAME
#define NG_OUT V4L2_BUF_TYPE_VIDEO_OUTPUT
#define NG_CAP V4L2_BUF_TYPE_VIDEO_CAPTURE
/* Opaque page-aligned offsets for the single-planar capture queue. */
#define NG_SLOT_STRIDE 0x02000000U
const char ng_device_name_v1[] = NG_M2M_NAME;
static int fail(int e) { errno=e; return -1; }

/* Only the session's device opener calls this method. */
int ng_device_open_v1(const char *name,int flags) {
    if (strcmp(name,NG_M2M_NAME)) return -2;
    if ((flags&O_ACCMODE)!=O_RDWR || flags&(O_PATH|O_CREAT|O_TRUNC|O_DIRECTORY)) return fail(EINVAL);
    struct sockaddr_un addr={.sun_family=AF_UNIX,.sun_path=NG_PATH};
    int sock=socket(AF_UNIX,SOCK_SEQPACKET|SOCK_CLOEXEC,0);
    if (sock<0) return -1;
    struct timeval timeout={.tv_sec=5};
    if (setsockopt(sock,SOL_SOCKET,SO_SNDTIMEO,&timeout,sizeof(timeout)) ||
        setsockopt(sock,SOL_SOCKET,SO_RCVTIMEO,&timeout,sizeof(timeout)) ||
        connect(sock,(struct sockaddr*)&addr,sizeof(addr)) ||
        (!(flags&O_CLOEXEC) && fcntl(sock,F_SETFD,0)<0)) {
        int e=errno; close(sock); return fail(e);
    }
    return sock;
}

static int send_packet(int fd, const void *p, size_t n) {
    ssize_t sent;
    do { sent=send(fd,p,n,MSG_NOSIGNAL); } while(sent<0 && errno==EINTR);
    if (sent<0) return -1;
    return (size_t)sent==n ? 0 : fail(EIO);
}

/* Wire messages are bounded scalars. USERPTR is copied by the sending
 * kernel, never dereferenced by the host. Only the capture queue exports. */
static int transact(int fd,struct ng_m2m_io *request, const void *data, int *shared) {
    if (send_packet(fd,request,sizeof(*request))) return -1;
    if (data) {
        for (size_t pos=0;pos<request->bytes;pos+=NG_M2M_CHUNK) {
            size_t left=request->bytes-pos;
            if (send_packet(fd,(const unsigned char*)data+pos,left>NG_M2M_CHUNK?NG_M2M_CHUNK:left)) return -1;
        }
    }
    struct ng_m2m_io answer={0};
    struct iovec iov={&answer,sizeof(answer)};
    union { struct cmsghdr align; unsigned char bytes[CMSG_SPACE(sizeof(int))]; } ctl={0};
    struct msghdr msg={.msg_iov=&iov,.msg_iovlen=1,.msg_control=ctl.bytes,.msg_controllen=sizeof(ctl.bytes)};
    ssize_t n;
    do { n=recvmsg(fd,&msg,MSG_CMSG_CLOEXEC); } while(n<0 && errno==EINTR);
    if (n<0) return -1;
    int received=-1;
    int valid=n==sizeof(answer) && !(msg.msg_flags&(MSG_TRUNC|MSG_CTRUNC)) &&
        answer.magic==NG_M2M_MAGIC && answer.op==request->op && answer.error<=4095;
    for (struct cmsghdr *c=CMSG_FIRSTHDR(&msg);c;c=CMSG_NXTHDR(&msg,c)) {
        if (c->cmsg_level!=SOL_SOCKET || c->cmsg_type!=SCM_RIGHTS || c->cmsg_len<CMSG_LEN(0)) {
            valid=0; continue;
        }
        size_t count=(c->cmsg_len-CMSG_LEN(0))/sizeof(int);
        for (size_t i=0;i<count;i++) {
            int f; memcpy(&f,(char*)CMSG_DATA(c)+i*sizeof(f),sizeof(f));
            if (received<0) received=f;
            else {close(f); valid=0;}
        }
    }
    if ((received>=0)!=(shared!=NULL && !answer.error)) valid=0;
    if (!valid || answer.error) {
        if (received>=0) close(received);
        return fail(valid ? (int)answer.error : EPROTO);
    }
    if (shared) *shared=received;
    *request=answer;
    return 0;
}

static int io(int fd, unsigned long cmd, void *arg) {
    if (!arg) return fail(EFAULT);
    struct ng_m2m_io q={.magic=NG_M2M_MAGIC};
    struct v4l2_format *fmt=arg;
    struct v4l2_buffer *b=arg;
    struct v4l2_requestbuffers *req=arg;
    struct v4l2_exportbuffer *exp=arg;
    struct ng_frame_export *frame=arg;
    struct v4l2_fmtdesc *desc=arg;
    int *out=NULL;
    const void *bytes=NULL;
    uint32_t type=NG_OUT;
    switch(cmd) {
    case NG_VIDIOC_FRAME_MODE:
        if (*(const uint32_t *)arg != 1) return fail(EINVAL);
        q.op=NG_FRAME_MODE; type=NG_CAP; break;
    case NG_VIDIOC_FRAME_EXPORT:
        q.op=NG_FRAME_EXPORT; type=NG_CAP;
        q.index=frame->index; q.sequence=frame->sequence;
        frame->fd=-1; out=&frame->fd; break;
    case VIDIOC_QUERYCAP:
        q.op=NG_CAPS; break;
    case VIDIOC_ENUM_FMT:
        q.op=NG_FORMATS; q.index=desc->index; type=desc->type; break;
    case VIDIOC_TRY_FMT: case VIDIOC_S_FMT: case VIDIOC_G_FMT:
        q.op=cmd==VIDIOC_S_FMT ? NG_SET : cmd==VIDIOC_G_FMT ? NG_GET : NG_TRY;
        type=fmt->type;
        if (q.op!=NG_GET) {
            if (fmt->fmt.pix.pixelformat!=(type==NG_CAP?V4L2_PIX_FMT_NV12:V4L2_PIX_FMT_H264))
                return fail(EINVAL);
            q.width=fmt->fmt.pix.width; q.height=fmt->fmt.pix.height; q.size=fmt->fmt.pix.sizeimage;
        }
        break;
    case VIDIOC_REQBUFS:
        if (req->memory!=(req->type==NG_CAP?V4L2_MEMORY_MMAP:V4L2_MEMORY_USERPTR)) return fail(EINVAL);
        q.op=NG_ALLOC; type=req->type; q.count=req->count; break;
    case VIDIOC_QUERYBUF: case VIDIOC_QBUF: case VIDIOC_DQBUF:
        q.op=cmd==VIDIOC_QUERYBUF ? NG_BUFFER : cmd==VIDIOC_QBUF ? NG_QUEUE : NG_DEQUEUE;
        type=b->type; q.index=b->index;
        if (q.op!=NG_BUFFER && b->memory!=(type==NG_CAP?V4L2_MEMORY_MMAP:V4L2_MEMORY_USERPTR))
            return fail(EINVAL);
        if (q.op==NG_QUEUE && type==NG_OUT) {
            if (!b->bytesused || b->bytesused>b->length || b->bytesused>NG_M2M_MAX_PACKET ||
                !b->m.userptr || b->timestamp.tv_sec<0 || b->timestamp.tv_sec>INT64_MAX/1000000-1 ||
                b->timestamp.tv_usec<0 || b->timestamp.tv_usec>=1000000) return fail(EINVAL);
            bytes=(const void*)b->m.userptr;
            q.bytes=b->bytesused;
            q.pts=b->timestamp.tv_sec*1000000+b->timestamp.tv_usec;
        }
        break;
    case VIDIOC_EXPBUF:
        if (exp->type!=NG_CAP || exp->plane || (exp->flags&~(O_CLOEXEC|O_RDWR)) ||
            (exp->flags&O_ACCMODE)!=O_RDWR) return fail(EINVAL);
        q.op=NG_EXPORT; type=exp->type; q.index=exp->index; out=&exp->fd; break;
    case VIDIOC_STREAMON: case VIDIOC_STREAMOFF:
        q.op=cmd==VIDIOC_STREAMON ? NG_START : NG_STOP;
        type=*(uint32_t*)arg; break;
    case VIDIOC_DECODER_CMD:
        if (((struct v4l2_decoder_cmd*)arg)->cmd!=V4L2_DEC_CMD_STOP ||
            ((struct v4l2_decoder_cmd*)arg)->flags) return fail(EINVAL);
        q.op=NG_DRAIN; break;
    default: return fail(ENOTTY);
    }
    if (type!=NG_OUT && type!=NG_CAP) return fail(EINVAL);
    q.capture=type==NG_CAP;
    if (transact(fd,&q,bytes,out)) return -1;
    switch(cmd) {
    case NG_VIDIOC_FRAME_EXPORT:
        frame->stride=q.stride; frame->uv_offset=q.bytes; frame->size=q.size;
        break;
    case VIDIOC_QUERYCAP: {
        struct v4l2_capability *cap=arg;
        *cap=(struct v4l2_capability){
            .driver=NG_M2M_DRIVER,.card="Android AVC decoder",.bus_info="platform:ng-video",
            .version=1U<<16,.device_caps=V4L2_CAP_VIDEO_M2M|V4L2_CAP_STREAMING
        };
        cap->capabilities=cap->device_caps|V4L2_CAP_DEVICE_CAPS;
        break;
    }
    case VIDIOC_ENUM_FMT:
        desc->flags=type==NG_CAP ? 0 : V4L2_FMT_FLAG_COMPRESSED;
        desc->pixelformat=type==NG_CAP ? V4L2_PIX_FMT_NV12 : V4L2_PIX_FMT_H264;
        snprintf((char*)desc->description,sizeof(desc->description),"%s",type==NG_CAP?"NV12":"H.264 Annex B");
        break;
    case VIDIOC_TRY_FMT: case VIDIOC_S_FMT: case VIDIOC_G_FMT:
        fmt->fmt.pix=(struct v4l2_pix_format){
            .width=q.width,.height=q.height,.field=V4L2_FIELD_NONE,
            .pixelformat=type==NG_CAP ? V4L2_PIX_FMT_NV12 : V4L2_PIX_FMT_H264,
            .bytesperline=q.stride,.sizeimage=q.size,.colorspace=V4L2_COLORSPACE_REC709
        };
        break;
    case VIDIOC_REQBUFS:
        req->count=q.count;
        req->capabilities=type==NG_CAP?V4L2_BUF_CAP_SUPPORTS_MMAP:V4L2_BUF_CAP_SUPPORTS_USERPTR;
        break;
    case VIDIOC_EXPBUF:
        if (!(exp->flags&O_CLOEXEC) && fcntl(exp->fd,F_SETFD,0)<0) {
            int e=errno;close(exp->fd);exp->fd=-1;return fail(e);
        }
        break;
    case VIDIOC_QUERYBUF: case VIDIOC_QBUF: case VIDIOC_DQBUF:
        b->index=q.index;
        b->flags=V4L2_BUF_FLAG_TIMESTAMP_COPY;
        if (q.flags&NG_M2M_LAST) b->flags|=V4L2_BUF_FLAG_LAST;
        if (q.flags&NG_M2M_QUEUED) b->flags|=V4L2_BUF_FLAG_QUEUED;
        if (q.flags&NG_M2M_READY) b->flags|=V4L2_BUF_FLAG_DONE;
        if (cmd!=VIDIOC_QBUF) {
            b->memory=type==NG_CAP?V4L2_MEMORY_MMAP:V4L2_MEMORY_USERPTR;
            b->length=q.size; b->bytesused=q.bytes; b->sequence=q.sequence;
            b->timestamp.tv_sec=q.pts/1000000; b->timestamp.tv_usec=q.pts%1000000;
            b->field=V4L2_FIELD_NONE;
            if (type==NG_CAP) b->m.offset=(q.index+1)*NG_SLOT_STRIDE;
        }
        break;
    }
    return 0;
}

static int is_device(int fd) {
    int saved=errno;
    struct sockaddr_un addr={0};
    socklen_t len=sizeof(addr);
    if (getpeername(fd,(struct sockaddr*)&addr,&len) || addr.sun_family!=AF_UNIX ||
        !addr.sun_path[0] || len>sizeof(addr)) { errno=saved;return 0; }
    const char suffix[]="/v4l2/" NG_M2M_NAME;
    size_t n=strnlen(addr.sun_path,sizeof(addr.sun_path));
    errno=saved;
    return n>=sizeof(suffix)-1 && !memcmp(addr.sun_path+n-sizeof(suffix)+1,suffix,sizeof(suffix)-1);
}

static pthread_mutex_t wire_lock=PTHREAD_MUTEX_INITIALIZER;
int ng_device_ioctl_v1(int fd,unsigned long cmd,unsigned long arg) {
    if (_IOC_TYPE(cmd)!='V' || !is_device(fd)) return -2;
    int saved=errno;
    pthread_mutex_lock(&wire_lock);
    int result=io(fd,cmd,(void*)arg);
    saved=result<0 ? errno : saved;
    pthread_mutex_unlock(&wire_lock);
    errno=saved;
    return result;
}

/* Resolve the offset returned by QUERYBUF on the very same open file.
 * The caller owns the returned DMA-BUF and must close it after mmap. */
int ng_device_map_fd_v1(int fd,off_t offset,size_t size,int prot,int flags) {
    if (offset<=0 || offset>NG_M2M_MAX_SLOTS*NG_SLOT_STRIDE ||
        offset%NG_SLOT_STRIDE || !is_device(fd)) return -2;
    if (!(flags&MAP_SHARED) || (flags&MAP_ANONYMOUS) || !size) return fail(EINVAL);
    if (prot & ~(PROT_READ | PROT_WRITE)) return fail(EACCES);
    struct v4l2_buffer b={.type=NG_CAP,.index=(uint32_t)(offset/NG_SLOT_STRIDE-1)};
    struct v4l2_exportbuffer exp={.type=NG_CAP,.index=b.index,.flags=O_RDWR|O_CLOEXEC,.fd=-1};
    int saved=errno;
    pthread_mutex_lock(&wire_lock);
    int result=io(fd,VIDIOC_QUERYBUF,&b);
    if (!result && (b.length!=size || b.m.offset!=offset)) result=fail(EINVAL);
    if (!result) result=io(fd,VIDIOC_EXPBUF,&exp);
    if (result<0) saved=errno;
    pthread_mutex_unlock(&wire_lock);
    errno=saved;
    return result<0 ? -1 : exp.fd;
}
