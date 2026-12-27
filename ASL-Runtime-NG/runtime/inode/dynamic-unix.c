/* Keep the NativeGuest socket wire name, including the user-0 key alias.
 * Only a missing name inside this space can denote a shortened socket.
 * Never unlink a second file as a side effect of removing a real entry. */
enum ng_socket_op { NG_SOCK_STAT, NG_SOCK_UNLINK, NG_SOCK_BIND, NG_SOCK_CONNECT };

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
