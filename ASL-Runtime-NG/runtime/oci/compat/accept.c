#define _GNU_SOURCE
#include <sys/socket.h>


/* The per-job listener owns the keys and sealed memfds. Fork inherits the
 * actual shared mappings. Closing the final mapping releases removed data. */
#include <sys/shm.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <errno.h>
#include <unistd.h>
#include <stdatomic.h>

#define NG_JOB_SHM 0x4e475348
static struct { _Atomic(void *) addr; size_t size; } attached[64];

int shmget(key_t key, size_t size, int flags) {
    return prctl(NG_JOB_SHM,0UL,(unsigned long)key,size,(unsigned long)flags);
}
void *shmat(int id,const void *addr,int flags) {
    if(flags & ~SHM_RDONLY) { errno=EINVAL;return (void *)-1; }
    int fd=prctl(NG_JOB_SHM,1UL,(unsigned long)id,0UL,0UL);
    if(fd<0) return MAP_FAILED;
    struct stat st;
    if(fstat(fd,&st)) {int e=errno; close(fd);errno=e;return MAP_FAILED;}
    int prot=PROT_READ|((flags&SHM_RDONLY)?0:PROT_WRITE);
    void *p=mmap((void *)addr,st.st_size,prot,MAP_SHARED|(addr?MAP_FIXED_NOREPLACE:0),fd,0);
    int e=errno;close(fd);
    if(p==MAP_FAILED) {errno=e;return p;}
    for(int i=0;i<64;i++) {
        void *empty=NULL;
        if(!atomic_compare_exchange_strong(&attached[i].addr,&empty,MAP_FAILED)) continue;
        attached[i].size=st.st_size;
        atomic_store(&attached[i].addr,p);
        return p;
    }
    munmap(p,st.st_size);errno=EMFILE;return MAP_FAILED;
}
int shmdt(const void *addr) {
    if(addr && addr!=MAP_FAILED) for(int i=0;i<64;i++) {
        void *old=(void *)addr;
        if(!atomic_compare_exchange_strong(&attached[i].addr,&old,MAP_FAILED)) continue;
        int r=munmap(old,attached[i].size);
        atomic_store(&attached[i].addr,r?old:NULL);
        return r;
    }
    errno=EINVAL;return -1;
}
int shmctl(int id,int cmd,struct shmid_ds *info) {
    if(cmd==IPC_STAT) {
        if(!info) {errno=EFAULT;return -1;}
        int size=prctl(NG_JOB_SHM,3UL,(unsigned long)id,0UL,0UL);
        if(size<0) return -1;
        *info=(struct shmid_ds){0};
        info->shm_segsz=(size_t)size;
        info->shm_perm.uid=info->shm_perm.cuid=geteuid();
        info->shm_perm.gid=info->shm_perm.cgid=getegid();
        return 0;
    }
    if(cmd==IPC_RMID) return prctl(NG_JOB_SHM,2UL,(unsigned long)id,0UL,0UL);
    errno=ENOTSUP;return -1;
}
/* Android ARM64 exposes accept4. Zero flags preserve Linux accept semantics. */
int accept(int fd, struct sockaddr *address, socklen_t *length) {
    return accept4(fd, address, length, 0);
}
