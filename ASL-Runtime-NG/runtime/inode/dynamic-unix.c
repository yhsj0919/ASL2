/* Keep the NativeGuest socket wire name, including the user-0 key alias.
 * Only a missing name inside this space can denote a shortened socket.
 * Never unlink a second file as a side effect of removing a real entry. */
enum ng_socket_op { NG_SOCK_STAT, NG_SOCK_UNLINK, NG_SOCK_BIND, NG_SOCK_CONNECT };

#ifndef NG_SCOPED_ABI
// 图形程序的辅助进程会自行 setsid 再双 fork。它们仍由同一 NG 子收割器
// 管理，但 SID 已不同。只在原有会话匹配失败时核实内核父子关系。
static pid_t ng_unix_parent(pid_t pid) {
    char path[64], line[512];
    snprintf(path, sizeof(path), "/proc/%d/stat", pid);
    int fd = ng_host_call(SYS_openat, AT_FDCWD, path, O_RDONLY | O_CLOEXEC, 0, 0);
    if (fd < 0) return -1;
    long n = ng_host_call(SYS_read, fd, line, sizeof(line) - 1, 0, 0);
    close(fd);
    if (n <= 0) return -1;
    line[n] = 0;
    char *end = strrchr(line, ')');
    int parent;
    return end && sscanf(end, ") %*c %d", &parent) == 1 ? parent : -1;
}

static int ng_unix_descendant(pid_t child, pid_t supervisor) {
    for (int i = 0; i < 32 && child > 1; ++i) {
        child = ng_unix_parent(child);
        if (child == supervisor) return 1;
    }
    return 0;
}

static int ng_unix_is_supervisor(pid_t supervisor) {
    if (supervisor <= 1) return 0;
    // 不凭相同的 Android UID、进程名或调用者提供的 SID 推断身份。
    // 必须能证明发起方和接收方均归属此包中同一个 libngsession 进程。
    char path[64], exe[PATH_MAX];
    snprintf(path, sizeof(path), "/proc/%d/exe", supervisor);
    long n = ng_host_call(SYS_readlinkat, AT_FDCWD, path, exe, sizeof(exe), 0);
    const char *base = strrchr(g_exec_loader, '/');
    if (!base || n <= 0 || n >= (long)sizeof(exe)) return 0;
    exe[n] = 0;
    size_t dir = (size_t)(base - g_exec_loader) + 1;
    return (size_t)n > dir && !strncmp(exe, g_exec_loader, dir) &&
            !strcmp(exe + dir, "libngsession.so");
}

static int ng_unix_daemon_peer(pid_t sid, pid_t peer) {
    if (!getuid() || geteuid() != getuid() || getegid() != getgid() ||
            getsid(sid) != sid || !g_ddnatv_root_len) return 0;
    // PTY 的会话首进程就是监督器，管道入口则是其直接子进程。
    // 保留控制终端，避免转交 PTY 被系统拒绝或中断前台作业。
    pid_t supervisor = ng_unix_is_supervisor(sid) ? sid : ng_unix_parent(sid);
    if (!ng_unix_is_supervisor(supervisor) || !ng_unix_descendant(getpid(), supervisor) ||
            !ng_unix_descendant(peer, supervisor)) return 0;
    char path[64];
    // 普通单账号图形树仅转换同空间、同批次、同非特权账户。缺少身份时
    // 保留内核结果。受监督进程树的身份仍由其专用后端负责。
    snprintf(path, sizeof(path), "/proc/%d/environ", peer);
    size_t len;
    int whole;
    char *env = read_proc_file(path, &len, &whole);
    if (!env) return 0;
    char session[48], uid[32], gid[32], euid[32], egid[32];
    snprintf(session, sizeof(session), "NG_UNIX_SESSION=%d", sid);
    snprintf(uid, sizeof(uid), "NG_UID=%u", getuid());
    snprintf(gid, sizeof(gid), "NG_GID=%u", getgid());
    snprintf(euid, sizeof(euid), "NG_EUID=%u", geteuid());
    snprintf(egid, sizeof(egid), "NG_EGID=%u", getegid());
    unsigned seen = 0;
    for (char *s = env; whole && s < env + len; s += strlen(s) + 1) {
        if (!strcmp(s, session)) seen |= 1;
        if (!strcmp(s, uid)) seen |= 2;
        if (!strcmp(s, gid)) seen |= 4;
        if (!strcmp(s, euid)) seen |= 8;
        if (!strcmp(s, egid)) seen |= 16;
        if (!strncmp(s, "DDNATV_ROOT=", 12) && !strcmp(s + 12, g_ddnatv_root)) seen |= 32;
    }
    free(env);
    return seen == 63 && getsid(sid) == sid && (sid == supervisor || ng_unix_parent(sid) == supervisor)
            && ng_unix_descendant(peer, supervisor);
}
#endif

/* A pathname socket cannot hold user xattrs. Its filesystem inode is
 * distinct from the listening fd's sockfs inode. Keep one small, private
 * record per live pathname, including ctime to reject recycled inodes.
 * A missing record must never confer ownership on the caller. */
static void ng_socket_record_name(const struct stat *st,char key[96]) {
    snprintf(key,96,"socket-%jx-%jx-%jx-%jx",(uintmax_t)st->st_dev,
             (uintmax_t)st->st_ino,(uintmax_t)st->st_ctim.tv_sec,(uintmax_t)st->st_ctim.tv_nsec);
}

static int ng_socket_store(void) {
    char buf[PATH_MAX];
    const char *path=rewrite_path("/var/lib/ng-inode",buf,sizeof(buf));
    return ng_store_open(AT_FDCWD,path,O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC);
}

static void ng_socket_identity(struct stat *st) {
    int saved=errno;
    present_owner_as_root(&st->st_uid,&st->st_gid);
    int store=ng_socket_store();
    if(store>=0){
        char key[96],value[32],tail;
        ng_socket_record_name(st,key);
        long n=ng_host_call(SYS_readlinkat,store,key,value,sizeof(value)-1,0);
        if(n>0 && n<(long)sizeof(value)-1){
            value[n]=0;
            unsigned uid,gid;
            if(sscanf(value,"%u:%u%c",&uid,&gid,&tail)==2){
                st->st_uid=uid;
                st->st_gid=gid;
            }
        }
        close(store);
    }
    errno=saved;
}

static int ng_socket_unlink(int dir,const char *name,const struct stat *st) {
    if(ng_host_call(SYS_unlinkat,dir,name,0,0,0))return -1;
    if(st->st_nlink==1){
        int saved=errno,store=ng_socket_store();
        if(store>=0){
            char key[96];
            ng_socket_record_name(st,key);
            ng_host_call(SYS_unlinkat,store,key,0,0,0);
            close(store);
        }
        errno=saved;
    }
    return 1;
}

static int ng_socket_guest_name(int dir,const char *path,char guest[PATH_MAX]) {
    if(!path || !*path || !g_ddnatv_root_len || ng_status_origin)return 0;
    if(*path=='/'){
        if(strlen(path)+g_ddnatv_root_len<sizeof(((struct sockaddr_un *)0)->sun_path))return 0;
        const char *sub=get_rootfs_subpath(path);
        if(sub)path=sub;
        if(!*path || strlen(path)>=PATH_MAX)return 0;
        strcpy(guest,path);
    }else{
        char proc[64],base[PATH_MAX];
        if(dir==AT_FDCWD)strcpy(proc,"/proc/self/cwd");
        else snprintf(proc,sizeof(proc),"/proc/self/fd/%d",dir);
        ssize_t len=ng_host_call(SYS_readlinkat,AT_FDCWD,proc,base,sizeof(base)-1,0);
        if(len<=0 || len>=(ssize_t)sizeof(base)-1)return 0;
        base[len]=0;
        const char *sub=get_rootfs_subpath(base);
        if(!sub){
            /* procfs and the launcher can use different Android user-0
             * spellings for the same space. Compare canonical keys. */
            char key[PATH_MAX],root[PATH_MAX];
            const char *dir_key=unix_socket_key_path(base,key,sizeof(key));
            const char *root_key=unix_socket_key_path(g_ddnatv_root,root,sizeof(root));
            size_t n=strlen(root_key);
            if(!is_path_prefix(dir_key,root_key,n))return 0;
            memmove(base,dir_key+n,strlen(dir_key+n)+1);
            sub=base;
        }
        if(snprintf(guest,PATH_MAX,"%s/%s",sub,path)>=PATH_MAX)return 0;
    }
    return 1;
}

/* Walk the *original* parent, including guest ACLs. The short name in
 * /tmp must never allow a caller to bypass an inaccessible directory. */
static int ng_socket_parent(int root,char *relative,int writing,struct stat *parent) {
    int dir=fcntl(root,F_DUPFD_CLOEXEC,3);
    if(dir<0)return -1;
    char *entry;
    while((entry=strsep(&relative,"/")) && relative){
        if(!*entry || !strcmp(entry,"."))continue;
        if(!strcmp(entry,"..")){errno=EXDEV;return ng_finish(dir,-1);}
        int next=ng_store_open(dir,entry,O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC);
        ng_finish(dir,next);
        if(next<0)return -1;
        dir=next;
        if(ng_host_call(SYS_fstat,dir,parent,0,0,0) || ng_dir_meta(dir,parent) ||
           ng_dir_permit(dir,parent,X_OK))return ng_finish(dir,-1);
    }
    if(!entry || !valid_name(entry))return ng_finish(dir,-1);
    if(writing && ng_dir_permit(dir,parent,W_OK|X_OK))return ng_finish(dir,-1);
    return dir;
}

/* 0: regular lookup or original bind/connect, 1: stat or unlink handled,
 * -1: denied. Never create, remove or probe a listener by connecting to it. */
static int ng_dynamic_socket(int dir,const char *path,enum ng_socket_op op,struct stat *out) {
    char guest[PATH_MAX],full[PATH_MAX],key[PATH_MAX];
    if(op==NG_SOCK_UNLINK){
        const char *direct=ng_host(dir,path,full);
        struct stat st;
        if(direct && !ng_host_call(SYS_newfstatat,dir,direct,&st,AT_SYMLINK_NOFOLLOW,0)
                && S_ISSOCK(st.st_mode))
            return ng_socket_unlink(dir,direct,&st);
    }
    if(!ng_socket_guest_name(dir,path,guest))return 0;
    const char *host=ng_host(AT_FDCWD,guest,full);
    if(!host || strlen(unix_socket_key_path(host,key,sizeof(key)))<
               sizeof(((struct sockaddr_un *)0)->sun_path))return 0;
    struct stat original;
    if(!ng_host_call(SYS_newfstatat,AT_FDCWD,host,&original,AT_SYMLINK_NOFOLLOW,0)){
        if(op==NG_SOCK_STAT || op==NG_SOCK_UNLINK)return 0;
        errno=op==NG_SOCK_BIND?EADDRINUSE:ECONNREFUSED;
        return -1;
    }
    if(errno!=ENOENT)return op==NG_SOCK_STAT || op==NG_SOCK_UNLINK ? 0 : -1;
    char alias[sizeof(((struct sockaddr_un *)0)->sun_path)];
    static const char prefix[]="/tmp/.ctx_sock_";
    if(g_ddnatv_root_len+sizeof(prefix)+16>sizeof(alias)){
        if(op==NG_SOCK_STAT || op==NG_SOCK_UNLINK)return 0;
        errno=ENAMETOOLONG;return -1;
    }
    const char *mapped=rewrite_unix_socket_path(guest,alias,sizeof(alias));
    const char *sub=mapped?get_rootfs_subpath(mapped):NULL;
    if(!sub || strncmp(sub,prefix,sizeof(prefix)-1) ||
       strlen(sub+sizeof(prefix)-1)!=16 || strspn(sub+sizeof(prefix)-1,"0123456789abcdef")!=16)
        return 0;
    /* Do not start a directory walk on every failed stat in a large tree. */
    if((op==NG_SOCK_STAT || op==NG_SOCK_UNLINK) &&
       (ng_host_call(SYS_newfstatat,AT_FDCWD,alias,&original,AT_SYMLINK_NOFOLLOW,0) ||
        !S_ISSOCK(original.st_mode)))return 0;
#ifdef NG_SCOPED_ABI
    if(ng_fs_hidden())return -1;
#endif
    int root=ng_store_open(AT_FDCWD,g_ddnatv_root,O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC);
    if(root<0)return -1;
    int parent=-1,tmp=-1,ret=-1;
    struct stat owner,st;
    if(ng_host_call(SYS_fstat,root,&owner,0,0,0))goto done;
#ifdef NG_SCOPED_ABI
    if(!ng_space_boundary.valid || owner.st_dev!=ng_space_boundary.dev ||
       owner.st_ino!=ng_space_boundary.ino){errno=EACCES;goto done;}
#endif
    char relative[PATH_MAX];
    strcpy(relative,host+g_ddnatv_root_len+1);
    int writing=op==NG_SOCK_UNLINK || op==NG_SOCK_BIND;
    parent=ng_socket_parent(root,relative,writing,&owner);
    if(parent<0)goto done;
    const char *leaf=strrchr(host,'/')+1;
    if(!ng_host_call(SYS_newfstatat,parent,leaf,&st,AT_SYMLINK_NOFOLLOW,0)){
        errno=EEXIST;goto done;
    }
    if(errno!=ENOENT)goto done;
    tmp=ng_store_open(root,"tmp",O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC);
    if(tmp<0)goto done;
    if(writing){
        struct statfs fs;
        if(ng_host_call(SYS_fstatfs,parent,&fs,0,0,0))goto done;
        if(fs.f_flags&1){errno=EROFS;goto done;}
    }
    const char *name=sub+5;
    if(ng_host_call(SYS_newfstatat,tmp,name,&st,AT_SYMLINK_NOFOLLOW,0)){
        if(errno==ENOENT && op==NG_SOCK_BIND)ret=0;
        goto done;
    }
    if(op==NG_SOCK_BIND){errno=EADDRINUSE;goto done;}
    if(!S_ISSOCK(st.st_mode) || st.st_nlink!=1 ||
       st.st_uid!=ng_host_call(SYS_geteuid,0,0,0,0,0)){errno=ENOENT;goto done;}
    if(op==NG_SOCK_CONNECT){ret=0;goto done;}
    if(st.st_dev!=original.st_dev || st.st_ino!=original.st_ino){errno=ESTALE;goto done;}
    if(op==NG_SOCK_STAT){
        ng_socket_identity(&st);
        *out=st;ret=1;goto done;
    }
    ret=ng_socket_unlink(tmp,name,&st);
done:
    if(tmp>=0)ng_finish(tmp,ret);
    if(parent>=0)ng_finish(parent,ret);
    return ng_finish(root,ret);
}

#ifndef NG_SCOPED_ABI
/* Qt 等客户端会先在私有目录 bind，再 chmod、rename 发布监听地址。
 * 两次操作都可能更新 ctime，旧的属主记录也必须同时换键。只移动同一个
 * 内核 inode 的现有记录，不给缺少记录的套接字补写调用者的身份。 */
static int ng_socket_rekey(int store,int fd,const struct stat *before) {
    struct stat now;
    if(ng_host_call(SYS_fstat,fd,&now,0,0,0))return -1;
    if(now.st_dev!=before->st_dev || now.st_ino!=before->st_ino ||
       !S_ISSOCK(now.st_mode)){errno=ESTALE;return -1;}
    char old[96],key[96];
    ng_socket_record_name(before,old);
    ng_socket_record_name(&now,key);
    if(!strcmp(old,key))return 0;
    int nested=store<0;
    if(nested && (store=ng_socket_store())<0)return -1;
    int rc=ng_host_call(SYS_renameat2,store,old,store,key,RENAME_NOREPLACE);
    if(rc && errno==ENOENT && !before->st_uid && !before->st_gid)rc=0;
    return nested?ng_finish(store,rc):rc;
}

/* 一般路径沿用原目录 FD。仅在原名不存在且已核对原目录权限时，才允许
 * 访问 bind/connect 共用的长路径别名。返回 1 交给普通文件处理。 */
static int ng_socket_location(int dir,const char *path,int publish,char full[PATH_MAX],
                              const char **name,struct stat *st) {
    *name=ng_host(dir,path,full);
    if(!*name)return 1;
    if(!ng_host_call(SYS_newfstatat,dir,*name,st,AT_SYMLINK_NOFOLLOW,0)){
        if(!S_ISSOCK(st->st_mode))return publish?0:1;
        ng_socket_identity(st);
        return 0;
    }
    if(errno!=ENOENT)return 1;
    char guest[PATH_MAX],key[PATH_MAX];
    if(!ng_socket_guest_name(dir,path,guest))return publish?0:1;
    char host[PATH_MAX];
    const char *abs=ng_host(AT_FDCWD,guest,host);
    size_t limit=sizeof(((struct sockaddr_un *)0)->sun_path);
    if(!abs || strlen(unix_socket_key_path(abs,key,sizeof(key)))<limit)return publish?0:1;
    // sun_path 限制只适用于传给 bind/connect 的名字。不能限制文件系统
    // 的 rename，尤其不能截断相对路径在深层目录中展开的绝对名。
    if(strlen(guest)>=limit)return publish?0:1;
    int found=ng_dynamic_socket(dir,path,NG_SOCK_STAT,st);
    if(found<0)return -1;
    if(!found){
        if(!publish)return 1;
        if(*path!='/')return 0;
        if(ng_dynamic_socket(dir,path,NG_SOCK_BIND,NULL)<0)return -1;
    }
    *name=rewrite_unix_socket_path(guest,full,limit);
    return 0;
}

static int ng_socket_pin(int dir,const char *name,const struct stat *st) {
    int fd=ng_store_open(dir,name,O_PATH|O_NOFOLLOW|O_CLOEXEC);
    if(fd<0)return -1;
    struct stat now;
    if(ng_host_call(SYS_fstat,fd,&now,0,0,0))return ng_finish(fd,-1);
    if(!S_ISSOCK(now.st_mode) || st->st_dev!=now.st_dev || st->st_ino!=now.st_ino ||
       now.st_nlink!=1){errno=ESTALE;return ng_finish(fd,-1);}
    return fd;
}

/* 只有拼上宿主根目录才超过 sun_path 的套接字会被映射成短名。
 * bind/stat/unlink 已共享此映射，但 O_PATH 原先仍直接查找长名，导致
 * 调用者拿不到可跨 exec 传递的节点（例如 EIS 在 unlink 前固定套接字）。
 * 先验证客体原目录、别名类型与属主，打开后复核 inode。禁止用连接探测，
 * 不放宽普通读写、路径搜索、O_DIRECTORY 或描述符继承的约束。 */
static int ng_socket_pathfd(int dir,const char *path,int flags) {
    int saved=errno;
    char guest[PATH_MAX];
    if(!ng_socket_guest_name(dir,path,guest)){errno=saved;return -2;}
    struct stat st;
    int match=ng_dynamic_socket(dir,path,NG_SOCK_STAT,&st);
    if(match<0)return -1;
    if(!match){errno=saved;return -2;}
    if(flags&O_DIRECTORY){errno=ENOTDIR;return -1;}
    char alias[sizeof(((struct sockaddr_un *)0)->sun_path)];
    const char *name=rewrite_unix_socket_path(guest,alias,sizeof(alias));
    if(!name || name!=alias){errno=ESTALE;return -1;}
    int fd=ng_socket_pin(AT_FDCWD,name,&st);
    if(fd<0)return -1;
    if(!(flags&O_CLOEXEC) && ng_host_call(SYS_fcntl,fd,F_SETFD,0,0,0))
        return ng_finish(fd,-1);
    errno=saved;
    return fd;
}

static int ng_socket_mode(int dir,const char *path,mode_t mode) {
    if(ng_status_origin)return 1;
    NG_WRITE();
    char full[PATH_MAX],pin[64];
    const char *name;
    struct stat st;
    int rc=ng_socket_location(dir,path,0,full,&name,&st);
    if(rc)return rc;
    if(geteuid() && geteuid()!=st.st_uid){errno=EPERM;return -1;}
    int fd=ng_socket_pin(dir,name,&st);
    if(fd<0)return -1;
    snprintf(pin,sizeof(pin),"/proc/self/fd/%d",fd);
    rc=ng_host_call(SYS_fchmodat,AT_FDCWD,pin,mode&0777,0,0);
    if(!rc)rc=ng_socket_rekey(tx.root,fd,&st);
    return ng_finish(fd,rc);
}

/* 调用者已经持有 NG_WRITE 并检查了源、目的目录及 sticky 权限。 */
static int ng_socket_move(int store,int src,const char *from,int dst,const char *to,unsigned flags) {
    if(ng_status_origin || (flags & ~RENAME_NOREPLACE))return 1;
    char left[PATH_MAX],right[PATH_MAX];
    const char *a,*b;
    struct stat st,old={0};
    int rc=ng_socket_location(src,from,0,left,&a,&st);
    if(rc)return rc;
    rc=ng_socket_location(dst,to,1,right,&b,&old);
    if(rc)return rc;
    char ref[32];
    int managed=S_ISLNK(old.st_mode) && ng_reference(dst,to,ref);
    int fd=ng_socket_pin(src,a,&st);
    if(fd<0)return -1;
    rc=ng_host_call(SYS_renameat2,src,a,dst,b,flags);
    if(!rc){
        rc=ng_socket_rekey(store,fd,&st);
        if(managed && ng_guest_remove(ref))rc=-1;
        if(S_ISSOCK(old.st_mode) && old.st_nlink==1 &&
           (old.st_ino!=st.st_ino || old.st_dev!=st.st_dev)){
            char key[96];
            ng_socket_record_name(&old,key);
            ng_host_call(SYS_unlinkat,store,key,0,0,0);
        }
    }
    return ng_finish(fd,rc);
}
#endif

/* Serialize publication with sticky-directory checks and explicit removal
 * across guest processes. Abstract names and external binds stay untouched. */
static int ng_socket_bind(int (*bind_fn)(int,const struct sockaddr *,socklen_t),
                          int fd,const char *guest,const struct sockaddr_un *wire) {
    if(!bind_fn){errno=ENOSYS;return -1;}
#ifdef NG_SCOPED_ABI
    /* In a supervised tree the syscall broker owns the bind and checks
     * the caller's namespace. Do not start a second inode transaction
     * using the preload process's view of the broker's private paths. */
    if(guest[0]=='/' && ng_dynamic_socket(AT_FDCWD,guest,NG_SOCK_BIND,NULL)<0)
        return -1;
    return bind_fn(fd,(const struct sockaddr *)wire,sizeof(*wire));
#else
    char full[PATH_MAX],relative[PATH_MAX];
    const char *path=guest;
    if(*path!='/')path=ng_socket_guest_name(AT_FDCWD,guest,relative)?relative:NULL;
    if(!path || !ng_host(AT_FDCWD,path,full) || ng_status_origin)
        return bind_fn(fd,(const struct sockaddr *)wire,sizeof(*wire));
    NG_WRITE();
    if(ng_search(AT_FDCWD,guest,1))return -1;
    if(ng_dynamic_socket(AT_FDCWD,path,NG_SOCK_BIND,NULL)<0)return -1;
    if(bind_fn(fd,(const struct sockaddr *)wire,sizeof(*wire)))return -1;
    if(!geteuid() && !getegid())return 0;
    struct stat st;
    if(ng_host_call(SYS_newfstatat,AT_FDCWD,wire->sun_path,&st,AT_SYMLINK_NOFOLLOW,0))return -1;
    if(!S_ISSOCK(st.st_mode) || st.st_nlink!=1){errno=ESTALE;return -1;}
    char key[96],value[32];
    ng_socket_record_name(&st,key);
    snprintf(value,sizeof(value),"%u:%u",geteuid(),getegid());
    if(!ng_host_call(SYS_symlinkat,value,tx.root,key,0,0))return 0;
    int saved=errno;
    /* Never remove a replacement if publication failed. */
    struct stat now;
    if(!ng_host_call(SYS_newfstatat,AT_FDCWD,wire->sun_path,&now,AT_SYMLINK_NOFOLLOW,0)
       && st.st_dev==now.st_dev && st.st_ino==now.st_ino)
        ng_host_call(SYS_unlinkat,AT_FDCWD,wire->sun_path,0,0,0);
    errno=saved;
    return -1;
#endif
}
