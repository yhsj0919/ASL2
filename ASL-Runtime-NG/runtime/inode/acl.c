// Linux POSIX ACL xattr v2, little-endian ARM64.
static const char acl_key[]="user.ng.acl.v1";
struct ng_entry { uint16_t tag, bits; uint32_t id; };
struct ng_acl { uint32_t version; struct ng_entry entries[500]; };

static int ng_validate_acl(const struct ng_acl *acl, size_t size, mode_t *mode) {
    if (size<28 || size>sizeof(*acl) || (size-4)%8 || acl->version!=2) return -1;
    unsigned seen=0;
    int last=0;
    *mode &= 07000;
    for (size_t i=0;i<(size-4)/8;i++) {
        struct ng_entry e=acl->entries[i];
        if (!e.tag || e.tag>32 || (e.tag&(e.tag-1)) || e.tag<last || e.bits>7) return -1;
        if (e.tag==2 || e.tag==8) {
            if (e.id==UINT32_MAX || (last==e.tag && acl->entries[i-1].id>=e.id)) return -1;
        } else if (last==e.tag || e.id!=UINT32_MAX) return -1;
        last=e.tag;
        seen |= e.tag;
        if (e.tag==1) *mode |= e.bits<<6;
        if (e.tag==4 || e.tag==16) *mode=(*mode & ~070)|(e.bits<<3);
        if (e.tag==32) *mode |= e.bits;
    }
    return (seen & 37)==37 && (!(seen & 10) || (seen & 16)) ? 0 : -1;
}

/* Both live and prevalidated ACLs are evaluated against the caller's
 * current credentials. A cached successful access is never sufficient. */
static int ng_acl_permit(const struct stat *st,int mode,const struct ng_acl *acl,int n) {
    if (!acl || !geteuid() || !mode || geteuid()==st->st_uid ||
        acl->entries[(n-4)/8-2].tag!=16) return ng_permit(st,mode);
    int matched=0, granted=0;
    int mask=(st->st_mode>>3)&7;
    for (int i=0;i<(n-4)/8;i++) {
        struct ng_entry e=acl->entries[i];
        if (e.tag==2 && e.id==geteuid()) {
            granted=(e.bits & mask & mode)==mode;
            matched=1;
            break;
        }
        if (e.tag!=4 && e.tag!=8) continue;
        gid_t gid=e.tag==4 ? st->st_gid : e.id;
        if (getegid()==gid || ng_groups(0,NULL,gid,1)==1) {
            matched=1;
            granted |= (e.bits & mask & mode)==mode;
        }
    }
    if (matched ? granted : ((int)st->st_mode & 7 & mode)==mode) return 0;
    errno=EACCES;
    return -1;
}

static int ng_fd_permit(int fd,const char *pin,const struct stat *st,int mode) {
    if (!geteuid() || !mode || geteuid()==st->st_uid) return ng_permit(st,mode);
    struct ng_acl acl;
    ssize_t n=ng_attr_read(fd,pin,acl_key,&acl,sizeof(acl));
    if (n<0 && (errno==ENODATA || errno==ENOTSUP)) return ng_permit(st,mode);
    if (n<0) return -1;
    mode_t m=0;
    if (ng_validate_acl(&acl,n,&m)) { errno=EIO; return -1; }
    return ng_acl_permit(st,mode,&acl,n);
}

static const char default_key[]="user.ng.default.v1";

static int ng_parent_acl(int dir,const char *host,struct ng_acl *acl) {
    if (!host) return 0;
    char parent[PATH_MAX];
    if (strlen(host)>=sizeof(parent)) { errno=ENAMETOOLONG; return -1; }
    strcpy(parent,host);
    char *end=strrchr(parent,'/');
    if (!end) strcpy(parent,".");
    else if(end==parent) return 0;
    else *end=0;
    int fd=ng_store_open(dir,parent,O_DIRECTORY|O_CLOEXEC);
    if (fd<0) return 0;
    int n=fgetxattr(fd,default_key,acl,sizeof(*acl));
    if (n<0 && (errno==ENODATA || errno==ENOTSUP)) n=0;
    return ng_finish(fd,n);
}

static int ng_inherit(int fd,struct ng_acl *acl,int n,mode_t mode,int directory) {
    mode_t allowed=0;
    if (ng_validate_acl(acl,n,&allowed)) { errno=EINVAL; return -1; }
    if (directory && fsetxattr(fd,default_key,acl,n,0)) return -1;
    int mask=0;
    for (int i=0;i<(n-4)/8;i++) mask |= acl->entries[i].tag==16;
    for (int i=0;i<(n-4)/8;i++) {
        struct ng_entry *e=&acl->entries[i];
        if (e->tag==1) e->bits &= mode>>6;
        if (e->tag==16 || (e->tag==4 && !mask)) e->bits &= mode>>3;
        if (e->tag==32) e->bits &= mode;
    }
    mode &= allowed;
    if (fsetxattr(fd,acl_key,acl,n,0)) return -1;
    return fsetxattr(fd,mode_key,&mode,sizeof(mode),0);
}
