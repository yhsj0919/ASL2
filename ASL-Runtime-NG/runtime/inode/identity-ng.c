#include <limits.h>

#ifndef NG_SCOPED_ABI
static char *ng_terminal_groups;
#endif

// Supplementary groups are part of the guest identity, independent of Android.
static int ng_groups(int capacity, gid_t *out, gid_t wanted, int lookup) {
#ifdef NG_SCOPED_ABI
    const char *p = getenv("NG_GROUPS");
#else
    const char *p = ng_terminal_groups;
#endif
    if (capacity < 0) { errno = EINVAL; return -1; }
#ifdef NG_SCOPED_ABI
    /* The scoped mapping carries no supplementary permissions. */
    const struct ng_tree_reply *v = ng_current_view();
    if (!v || v->user_scope) return 0;
#endif
    int count = 0;
    while (p && *p) {
        if (*p < '0' || *p > '9') { errno = EINVAL; return -1; }
        char *end;
        unsigned long value = strtoul(p, &end, 10);
        if (value >= UINT32_MAX || (*end && (*end != ',' || !end[1]))) {
            errno = EINVAL;
            return -1;
        }
        if (lookup && value == wanted) return 1;
        if (capacity) {
            if (!out) { errno = EFAULT; return -1; }
            if (count >= capacity) { errno = EINVAL; return -1; }
            out[count] = value;
        }
        ++count;
        p = *end ? end + 1 : end;
    }
    return lookup ? 0 : count;
}

static int ng_setgroups(size_t size, const gid_t *list) {
    if (geteuid()) { errno = EPERM; return -1; }
    if (size > 65536 || (size && !list)) { errno = EINVAL; return -1; }
    char *value = calloc(size + 1, 12);
    if (!value) return -1;
    char *p = value;
    for (size_t i = 0; i < size; ++i) {
        if (list[i] == (gid_t)-1) { free(value); errno = EINVAL; return -1; }
        p += snprintf(p, 12, "%s%u", i ? "," : "", list[i]);
    }
    int result = setenv("NG_GROUPS", value, 1);
#ifndef NG_SCOPED_ABI
    if (!result) {
        free(ng_terminal_groups);
        ng_terminal_groups = value;
        return 0;
    }
#endif
    free(value);
    return result;
}

static int ng_stdio_flags(const char *mode) {
    int flags;
    switch (mode[0]) {
    case 'r': flags = O_RDONLY; break;
    case 'w': flags = O_WRONLY | O_CREAT | O_TRUNC; break;
    case 'a': flags = O_WRONLY | O_CREAT | O_APPEND; break;
    default: errno = EINVAL; return -1;
    }
    if (strchr(mode, '+')) flags = (flags & ~O_ACCMODE) | O_RDWR;
    if (strchr(mode, 'x')) flags |= O_EXCL;
    if (strchr(mode, 'e')) flags |= O_CLOEXEC;
    return flags;
}

#ifndef NG_SCOPED_ABI
/* Terminal guest credentials. Never issue host credential-changing syscalls. */
struct ng_ids { unsigned real, effective, saved; };
static struct ng_ids ng_user, ng_group;

static int ng_change_ids(struct ng_ids *ids, unsigned r, unsigned e, unsigned s) {
    struct ng_ids next = *ids;
    unsigned values[] = {r,e,s};
    for (int i=0;i<3;i++) {
        unsigned v=values[i];
        if (v!=UINT_MAX && ng_user.effective && v!=ids->real &&
            v!=ids->effective && v!=ids->saved) { errno=EPERM; return -1; }
    }
    if (r!=UINT_MAX) next.real=r;
    if (e!=UINT_MAX) next.effective=e;
    if (s!=UINT_MAX) next.saved=s;
    *ids=next;
    return 0;
}

static int ng_change_pair(struct ng_ids *ids,unsigned r,unsigned e) {
    if (ng_user.effective && r!=UINT_MAX && r!=ids->real && r!=ids->effective) {
        errno=EPERM; return -1;
    }
    unsigned saved=(r!=UINT_MAX || (e!=UINT_MAX && e!=ids->real))?
            (e==UINT_MAX?ids->effective:e):UINT_MAX;
    return ng_change_ids(ids,r,e,saved);
}
static int ng_change_all(struct ng_ids *ids,unsigned id) {
    if (id==UINT_MAX) {errno=EINVAL;return -1;}
    if (!ng_user.effective) return ng_change_ids(ids,id,id,id);
    if (id!=ids->real && id!=ids->saved) {errno=EPERM;return -1;}
    return ng_change_ids(ids,UINT_MAX,id,UINT_MAX);
}
#endif

#ifndef NG_SCOPED_ABI
#include <sys/auxv.h>
/* The app's own guest filesystem is not a kernel security boundary.
 * Only a guest administrator-installed sudo may request a saved guest UID.
 * Do not trust argv[0], environment hints, or a user-supplied path. */
static int ng_main_inode(const struct stat *file) {
    uintptr_t ph=getauxval(AT_PHDR);
    if(!ph) return 0;
    int fd=call_orig_syscall(SYS_openat,AT_FDCWD,(long)"/proc/self/maps",O_RDONLY|O_CLOEXEC,0,0,0);
    if(fd<0)return 0;
    char buf[4096],row[192];
    size_t used=0;
    int found=0;
    ssize_t n;
    while(!found && (n=call_orig_syscall(SYS_read,fd,(long)buf,sizeof(buf),0,0,0))>0) {
        for(ssize_t i=0;i<n;i++){
            if(buf[i]!='\n'){if(used<sizeof(row)-1)row[used++]=buf[i];continue;}
            row[used]=0; used=0;
            unsigned long lo,hi,ino;
            unsigned maj,min;
            if(sscanf(row,"%lx-%lx %*s %*s %x:%x %lu",&lo,&hi,&maj,&min,&ino)==5 &&
               ph>=lo && ph<hi && ino==file->st_ino && makedev(maj,min)==file->st_dev){
                found=1;break;
            }
        }
    }
    call_orig_syscall(SYS_close,fd,0,0,0,0,0);
    return found;
}
#endif
