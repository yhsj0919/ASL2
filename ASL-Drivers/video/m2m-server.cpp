// Compiled after the archived codec server in a disposable translation unit.
// The V4L2 interface shares its Decoder, never its general-purpose socket.
// One opening owns one state machine. Only compressed bytes are accepted.
#include "m2m-protocol.h"
#include <sys/mman.h>
#include <mutex>
#include <algorithm>
#include <array>
#include <sys/poll.h>

namespace ng_m2m {
struct Device {
    SurfaceFailures failure;
    Decoder decoder{failure};
    uint32_t width=1280, height=720, stride=1280, rows=720;
    uint32_t inputSize=NG_M2M_MAX_PACKET, slots[2]{}, active[2]{};
    uint32_t sequence=0, submitted=0, cursor=0, held=0, blocked=0;
    struct Slot {
        int fd=-1;
        bool queued=false;
        bool valid=false;
        uint32_t sequence=0;
    };
    std::array<Slot,NG_M2M_MAX_SLOTS> capture{};
    int input=-1;
    uint8_t *mapping=nullptr;
    ng_m2m_io completed{};
    bool configured=false, draining=false, eos=false, leases=false, fixed=false;
    uint32_t returned=0, deferred=0, leaseExports=0, fallbackExports=0;

    ~Device() { clear(); }

    uint32_t size() const { return stride*rows*3/2; }

    // QBUF acknowledges the last client reference, not GPU completion.
    // An AImage must not be put back into a running codec until every
    // reader on its actual DMA-BUF (not the staging FD) has finished.
    static int writable(int fd, int wait=0) {
        pollfd guard{fd,POLLOUT,0};
        int n;
        do { n=poll(&guard,1,wait); } while (n<0 && errno==EINTR);
        if (n<0 || (guard.revents&(POLLERR|POLLNVAL|POLLHUP))) return -1;
        return n && (guard.revents&POLLOUT) ? 1 : 0;
    }

    int reclaim(unsigned j, int wait=0) {
        const int fd=decoder.raw_fd(j);
        if (fd<0) return 1;
        const int ready=writable(fd,wait);
        if (ready==1) {
            decoder.release_raw(j);
            ++returned;
        } else if (!ready) {
            ++deferred;
        }
        return ready;
    }

    void clear() {
        if (configured) {
            if (leases) {
                // Stop the producer before destroying any residual images
                // on disconnect. Decoder::release() stops/deletes MediaCodec
                // before closing its captures. No such slot is recycled.
                unsigned retired=0, staged=0;
                for (unsigned j=0;j<slots[1];++j) {
                    if (decoder.ng_staging_fd(j)>=0) ++staged;
                    if (decoder.raw_fd(j)>=0 && (!capture[j].queued || reclaim(j,10)!=1)) ++retired;
                }
                LOG("NG M2M leases raw=%u fallback=%u returned=%u deferred=%u retired=%u staging=%u",
                    leaseExports,fallbackExports,returned,deferred,retired,staged);
            }
            LOG("NG M2M stop %ux%u submitted=%u delivered=%u eos=%d waits=%u",
                width,height,submitted,sequence,eos,blocked);
            decoder.release();
        }
        configured=false;
        if (mapping) munmap(mapping,inputSize);
        mapping=nullptr;
        if (input>=0) close(input);
        input=-1;
        for (auto &s : capture) {
            if (s.fd>=0) close(s.fd);
            s={};
        }
        sequence=submitted=cursor=held=blocked=0;
        returned=deferred=leaseExports=fallbackExports=0;
        leases=fixed=false;
        active[0]=active[1]=0;
        draining=eos=false;
        completed={};
    }

    int configure() {
        if (configured) return 0;
        if (!slots[1] || !slots[0]) return EINVAL;
        input=memfd_create("ng-avc-input",MFD_CLOEXEC);
        if (input<0 || ftruncate(input,inputSize)) { clear(); return EIO; }
        void *p=mmap(nullptr,inputSize,PROT_WRITE|PROT_READ,MAP_SHARED,input,0);
        if (p==MAP_FAILED) { clear(); return ENOMEM; }
        mapping=static_cast<uint8_t *>(p);
        vdec_config config{VDEC_CONFIG_SURFACE,VENC_H264,width,height,stride,rows,1,inputSize};
        if (!decoder.configure(config,input)) { decoder.release(); clear(); return EIO; }
        configured=true;
        LOG("NG M2M ready %ux%u stride=%u rows=%u slots=%u",width,height,stride,rows,slots[1]);
        return 0;
    }

    int allocate(unsigned index) {
        Slot &s=capture[index];
        if (s.fd>=0) return 0;
        s.fd=Decoder::ng_allocate(size());
        if (s.fd<0) return errno;
        int owned=fcntl(s.fd,F_DUPFD_CLOEXEC,0);
        if (owned<0) { close(s.fd); s.fd=-1; return EMFILE; }
        decoder.capture({VDEC_CAPTURE,index,size()},owned);
        return 0;
    }

    int dequeue(ng_m2m_io &r) {
        if (!r.capture) {
            if (!completed.bytes) return EAGAIN;
            r.index=completed.index;
            r.bytes=completed.bytes;
            r.pts=completed.pts;
            r.size=inputSize;
            completed={};
            return 0;
        }
        if (eos) return EPIPE;
        if (leases) {
            // Sweep the whole queue. Round-robin selection alone would
            // hold an image until its slot comes around again.
            for (unsigned j=0;j<slots[1];++j)
                if (capture[j].queued && reclaim(j)<0) return EIO;
        }
        for (unsigned i=0;i<slots[1];++i) {
            unsigned j=(cursor+i)%slots[1];
            Slot &s=capture[j];
            if (!s.queued || decoder.raw_fd(j)>=0) continue;
            if (!leases) {
                if (int e=allocate(j)) return e;
            }
            // QBUF transfers ownership back. A reservation fence from a prior
            // GPU reader must also permit writing before reusing this buffer.
            const int staging=leases ? decoder.ng_staging_fd(j) : s.fd;
            const int ready=staging<0 ? 1 : writable(staging);
            if (ready<0) return EIO;
            if (!ready) { ++blocked; continue; }
            auto event=decoder.receive(j,false,nullptr,!leases,draining?5000:0);
            if (event.status>0) return EAGAIN;
            if (event.status<0) return EIO;
            eos=(event.flags&VDEC_EVENT_EOS)!=0;
            if (!eos && !(event.flags&VDEC_EVENT_FRAME)) return EAGAIN;
            s.queued=false;
            ++held;
            cursor=(j+1)%slots[1];
            r.index=j;
            r.pts=event.pts_us;
            r.flags=eos ? NG_M2M_LAST : 0;
            r.size=size();
            r.sequence=sequence;
            if (event.flags&VDEC_EVENT_FRAME) {
                s.valid=true;
                s.sequence=sequence;
                r.bytes=size();
                ++sequence;
            }
            return 0;
        }
        return EAGAIN;
    }

    int operate(const ng_m2m_io &q, ng_m2m_io &r, int &fd) {
        unsigned c=q.capture;
        if (c>1) return EINVAL;
        r.capture=c;
        r.index=q.index;
        switch(q.op) {
        case NG_CAPS:
            return 0;
        case NG_FORMATS:
            return q.index ? EINVAL : 0;
        case NG_TRY: case NG_SET: case NG_GET: {
            const uint32_t w=q.op==NG_GET ? width : q.width;
            const uint32_t h=q.op==NG_GET ? height : q.height;
            if (w<16 || h<16 || w>4096 || h>2304 || (w|h)&1) return EINVAL;
            const uint32_t pitch=(w+63)&~63U, lines=(h+15)&~15U;
            r.width=w; r.height=h; r.stride=c?pitch:0;
            r.size=c ? pitch*lines*3/2 :
                (q.op==NG_GET || !q.size ? inputSize : std::clamp(q.size,65536U,NG_M2M_MAX_PACKET));
            if (q.op==NG_SET) {
                if (slots[0]||slots[1]||configured) return EBUSY;
                if (c && (width!=w || height!=h)) return EINVAL;
                width=w; height=h; stride=pitch; rows=lines;
                if (!c) inputSize=r.size;
            }
            return 0;
        }
        case NG_ALLOC:
            if (active[c]) return EBUSY;
            if (configured && q.count) return EBUSY;
            if (!q.count) clear();
            slots[c]=std::min(q.count,c ? std::min(NG_M2M_MAX_SLOTS,(128U<<20)/size()) : 1U);
            r.count=slots[c];
            return 0;
        case NG_BUFFER:
            if (q.index>=slots[c]) return EINVAL;
            r.size=c ? size() : inputSize;
            r.flags=c ? (capture[q.index].queued ? NG_M2M_QUEUED : 0U) :
                        (completed.bytes ? NG_M2M_READY : 0U);
            return 0;
        case NG_EXPORT:
            if (!c || q.index>=slots[1]) return EINVAL;
            if (leases) return EBUSY;
            if (int e=configure()) return e;
            if (int e=allocate(q.index)) return e;
            fixed=true;
            fd=capture[q.index].fd;
            return 0;
        case NG_FRAME_MODE:
            if (!c || !active[0] || !active[1]) return EINVAL;
            if (fixed || submitted || draining) return EBUSY;
            if (!decoder.ng_enable_slots(slots[1])) return EOPNOTSUPP;
            leases=true;
            return 0;
        case NG_FRAME_EXPORT: {
            if (!leases || !c || q.index>=slots[1]) return EINVAL;
            const auto &s=capture[q.index];
            if (!s.valid || s.queued || s.sequence!=q.sequence) return ESTALE;
            fd=decoder.raw_fd(q.index);
            if (fd>=0) {
                const auto layout=decoder.raw_layout(q.index);
                if (layout.status || layout.stride<width ||
                    layout.uv_offset<uint64_t(layout.stride)*height ||
                    uint64_t(layout.uv_offset)+uint64_t(layout.stride)*(height/2-1)+width>layout.size)
                    return EIO;
                r.stride=layout.stride;
                r.bytes=layout.uv_offset;
                r.size=layout.size;
                ++leaseExports;
            } else {
                // The codec may need a padded or non-linear output. Never
                // describe a converted frame with the producer's layout.
                fd=decoder.ng_staging_fd(q.index);
                if (fd<0) return EIO;
                r.stride=stride;
                r.bytes=stride*rows;
                r.size=size();
                ++fallbackExports;
            }
            return 0;
        }
        case NG_START:
            if (!slots[c]) return EINVAL;
            if (int e=configure()) return e;
            active[c]=1;
            return 0;
        case NG_STOP:
            if (active[c]) clear();
            return 0;
        case NG_DRAIN:
            if (!configured || !active[0]) return EINVAL;
            if (!draining) {
                int status=decoder.drain();
                if (status) return status>0 ? EAGAIN : EIO;
                draining=true;
            }
            return 0;
        case NG_QUEUE:
            if (q.index>=slots[c]) return EINVAL;
            if (c) {
                if (capture[q.index].queued) return EBUSY;
                if (leases && reclaim(q.index)<0) return EIO;
                capture[q.index].valid=false;
                capture[q.index].queued=true;
                if (held) --held;
                r.flags=NG_M2M_QUEUED;
                return 0;
            }
            if (!active[0] || !active[1] || draining || !configured ||
                q.bytes<1 || q.bytes>inputSize || q.pts<0) return EINVAL;
            if (completed.bytes) return EAGAIN;
            if (int status=decoder.submit({VDEC_SUBMIT,0,q.bytes,0,q.pts}))
                return status>0 ? EAGAIN : EIO;
            ++submitted;
            completed=q;
            r.flags=NG_M2M_READY;
            return 0;
        case NG_DEQUEUE:
            if (!active[c]) return EINVAL;
            return dequeue(r);
        default:
            return ENOTTY;
        }
    }

    static bool readPacket(int sock,void *buf,size_t len) {
        ssize_t n;
        do { n=recv(sock,buf,len,MSG_TRUNC); } while (n<0 && errno==EINTR);
        return n==static_cast<ssize_t>(len);
    }

    void serve(int sock) {
        for (;;) {
            ng_m2m_io q{},r{};
            if (!readPacket(sock,&q,sizeof(q)) || q.magic!=NG_M2M_MAGIC) break;
            if (q.op==NG_QUEUE && !q.capture) {
                if (!configured || !mapping || !q.bytes || q.bytes>inputSize) break;
                for (size_t off=0;off<q.bytes;off+=NG_M2M_CHUNK) {
                    size_t length=std::min<size_t>(q.bytes-off,NG_M2M_CHUNK);
                    if (!readPacket(sock,mapping+off,length)) return;
                }
            }
            r.magic=NG_M2M_MAGIC;
            r.op=q.op;
            int fd=-1;
            r.error=operate(q,r,fd);
            if (r.error && r.error!=EAGAIN && r.error!=EPIPE && q.op!=NG_FORMATS)
                LOG("NG M2M op=%u error=%u",q.op,r.error);
            iovec bytes{&r,sizeof(r)};
            msghdr msg{};
            msg.msg_iov=&bytes;
            msg.msg_iovlen=1;
            alignas(cmsghdr) unsigned char control[CMSG_SPACE(sizeof(int))]{};
            if (fd>=0 && !r.error) {
                msg.msg_control=control;
                msg.msg_controllen=sizeof(control);
                cmsghdr *c=CMSG_FIRSTHDR(&msg);
                c->cmsg_level=SOL_SOCKET; c->cmsg_type=SCM_RIGHTS;
                c->cmsg_len=CMSG_LEN(sizeof(int));
                memcpy(CMSG_DATA(c),&fd,sizeof(fd));
            }
            ssize_t n;
            do { n=sendmsg(sock,&msg,MSG_NOSIGNAL); } while(n<0 && errno==EINTR);
            if (n!=sizeof(r)) break;
        }
    }
};

struct Client {
    int socket=-1;
    std::thread worker;
    std::atomic<bool> done{false};
    void closeAndJoin() {
        if (socket<0) return;
        shutdown(socket,SHUT_RDWR);
        if (worker.joinable()) worker.join();
        close(socket);
        socket=-1;
    }
};

struct Listener {
    int fd=-1;
    std::thread worker;
    std::array<Client,4> clients;
    void serve() {
        for (;;) {
            int sock=accept4(fd,nullptr,nullptr,SOCK_CLOEXEC);
            if (sock<0) { if(errno==EINTR) continue; return; }
            ucred cred{};
            socklen_t len=sizeof(cred);
            if (getsockopt(sock,SOL_SOCKET,SO_PEERCRED,&cred,&len) ||
                len!=sizeof(cred) || cred.uid!=getuid()) { close(sock); continue; }
            for (auto &client:clients) {
                if (client.done.load()) client.closeAndJoin();
                if (client.socket>=0) continue;
                client.socket=sock;
                client.done.store(false);
                timeval timeout{5,0};
                setsockopt(sock,SOL_SOCKET,SO_SNDTIMEO,&timeout,sizeof(timeout));
                LOG("NG M2M opened by pid=%d",cred.pid);
                client.worker=std::thread([sock,&client]{
                    { Device device; device.serve(sock); }
                    shutdown(sock,SHUT_RDWR);
                    client.done.store(true);
                });
                sock=-1;
                break;
            }
            if (sock>=0) close(sock);
        }
    }
    void stop() {
        if (fd<0) return;
        shutdown(fd,SHUT_RDWR);
        if (worker.joinable()) worker.join();
        close(fd);
        fd=-1;
        for (auto &client:clients) client.closeAndJoin();
    }
};
static Listener listener;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_asl_codec_VideoCodecBridge_nativeStartDecoder(JNIEnv *env,jobject,jstring path) {
    using namespace ng_m2m;
    if (listener.fd>=0 || g_listener.load()<0) return JNI_FALSE;
    sockaddr_un addr{};
    addr.sun_family=AF_UNIX;
    const char *name=env->GetStringUTFChars(path,nullptr);
    if (!name) return JNI_FALSE;
    const size_t n=strlen(name);
    bool valid=n>0 && n<sizeof(addr.sun_path) && *name=='/';
    if (valid) memcpy(addr.sun_path,name,n+1);
    env->ReleaseStringUTFChars(path,name);
    if (!valid) return JNI_FALSE;
    int s=socket(AF_UNIX,SOCK_SEQPACKET|SOCK_CLOEXEC,0);
    if (s<0) return JNI_FALSE;
    if (bind(s,reinterpret_cast<sockaddr *>(&addr),offsetof(sockaddr_un,sun_path)+n+1) || listen(s,4)) {
        close(s);
        return JNI_FALSE;
    }
    listener.fd=s;
    listener.worker=std::thread([]{listener.serve();});
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_asl_codec_VideoCodecBridge_nativeStopDecoder(JNIEnv *,jobject) {
    ng_m2m::listener.stop();
}
