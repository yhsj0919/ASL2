/* Linux/arm64 Go binaries with PT_INTERP issue path syscalls directly.
 * Run the original ELF via the guest linker and the existing NG listener.
 * No byte in the guest executable is rewritten. Ordinary glibc programs
 * keep the preload path, without a listener or helper process. */
/* A managed entry is an inode reference, not an ELF at the raw host
 * pathname. Resolve its libraries through the same guest file view. */
static int ng_managed_elf(const char *path) {
    char guest[PATH_MAX], reference[32];
    const char *name=guest_path_of_host_dir(path,guest,sizeof(guest));
    int saved=errno;
    int managed=ng_reference(AT_FDCWD,name?name:path,reference);
    errno=saved;
    return managed;
}

// MUSL-04: 受保护的程序可能禁止监督器读取其内存。改用同 ABI 的进程内
// 模块执行文件和身份检查，不修改进程保护。模块路径取自 APK 的启动器，
// 不接受客体 LD_*。这里只选择执行方式，身份仍由 ng_main_inode 校验。
#ifndef NG_SCOPED_ABI
static int ng_musl_inprocess(orig_execve_f_type execute,const char *loader,
        const char *target,char *const argv[],char *const envp[]) {
    if(in_exec_rehearsal()){errno=0;return 0;}
    const char *slash=strrchr(g_exec_loader,'/');
    char module[PATH_MAX],paths[PATH_MAX*3];
    if(!slash || snprintf(module,sizeof(module),"%.*s/libng-musl.so",
                (int)(slash-g_exec_loader),g_exec_loader)>=(int)sizeof(module) ||
       snprintf(paths,sizeof(paths),"%s/lib:%s/usr/lib:%s/usr/lib/sudo",
                g_ddnatv_root,g_ddnatv_root,g_ddnatv_root)>=(int)sizeof(paths)) {
        errno=EINVAL;return -1;
    }
    char *args[520]={(char*)loader,"--library-path",paths,"--preload",module,
        "--argv0",(char*)"/usr/bin/sudo",(char*)target};
    size_t n=8;
    for(size_t i=1;argv && argv[0] && argv[i];++i){
        if(n>=519){errno=E2BIG;return -1;}
        args[n++]=argv[i];
    }
    char **env=prepare_ddnatv_env(envp,target,NULL);
    if(!env){errno=ENOMEM;return -1;}
    size_t count=0;
    while(env[count])count++;
    char **safe=calloc(count+1,sizeof(*safe));
    if(!safe){free_modified_env(env,envp);return -1;}
    size_t out=0;
    for(size_t i=0;i<count;i++)if(strncmp(env[i],"LD_",3))safe[out++]=env[i];
    int result=run_execve(execute,loader,args,safe);
    int saved=errno;
    free(safe);free_modified_env(env,envp);
    errno=saved;return result;
}
#endif

// MUSL-01: 只按 ARM64 PT_INTERP 选择监督路径。glibc 动态程序仍走原加载器。
static int ng_dynamic_musl(const char *path) {
    int saved=errno, fd=open(path,O_RDONLY|O_CLOEXEC), result=0;
    if(fd>=0) {
        struct ddnatv_phdr segments[64];
        uint16_t arch=0;
        int n=read_elf_phdrs(fd,&arch,segments,64);
        result=arch==EM_AARCH64 && ng_musl_interpreter(fd,segments,n);
        close(fd);
    }
    errno=saved;
    return result;
}

/* NG-DIRECT：按 ELF 自描述识别运行时，不匹配进程名。Bun 与 Go 一样，
 * 直接用系统调用读文件。静态 Type 2 AppImage 从 /proc/self/exe 读取
 * 末尾的文件系统，必须让监督器记录原程序，否则读到的会是启动器。
 * 普通动态 ELF 仍使用进程内兼容。受限图形会话已有独立监督器。 */
static int ng_direct_runtime(const char *path, int is_static) {
    int saved=errno, fd=open(path,O_RDONLY|O_CLOEXEC), result=0;
    if(fd>=0) {
        struct ddnatv_phdr segments[64];
        uint16_t arch=0;
        int count=read_elf_phdrs(fd,&arch,segments,64);
        result=count>0 && arch==EM_AARCH64 && elf_is_go(fd,segments,count);
#ifndef NG_SCOPED_ABI
        if(!result && count>0 && arch==EM_AARCH64) {
            if(is_static){
                unsigned char id[3];
                result=pread(fd,id,sizeof(id),8)==sizeof(id) && !memcmp(id,"AI\002",3);
            } else {
                for(int i=0;i<count;i++) {
                    struct { uint32_t namesz, descsz, type; char name[4]; } note;
                    if(segments[i].type!=PT_NOTE || segments[i].filesz<sizeof(note) ||
                       pread(fd,&note,sizeof(note),segments[i].offset)!=sizeof(note))continue;
                    if(note.namesz==4 && note.type==1 && !memcmp(note.name,"Bun",4) &&
                       note.descsz && note.descsz<=segments[i].filesz-sizeof(note)){
                        result=1;
                        break;
                    }
                }
            }
        }
#endif
        close(fd);
    }
    errno=saved;
    return result;
}

/* A display session already owns the task's notification listener. Keep
 * ordinary Linux ELFs on its normal ld.so + preload path. The name in the
 * guest is a token; only the dynamic linker needs the pinned data inode. */
static int ng_pin_dynamic_program(const char *target, char pin[64], struct stat *st) {
    char guest[PATH_MAX], ref[32];
    const char *path=guest_path_of_host_dir(target,guest,sizeof(guest));
    if(!path || !ng_follow(AT_FDCWD,path,ref))return -2;
    if(ng_search(AT_FDCWD,path,0))return -1;
    int fd=ng_pin_object(ref,pin,st);
    if(fd<0)return -1;
    if(ng_fd_permit(fd,pin,st,X_OK))return ng_finish(fd,-1);
    return fd;
}

/* NG-ELF-NAME：原版 ld.so 只能按传入名和 DT_SONAME 识别已加载的对象。
 * 对无 SONAME 的库，预加载对象编号不能满足程序的 DT_NEEDED。按本次
 * exec 已校验过的名字临时建链接，不向客体安装文件、不改 ELF。目录位于
 * 当前空间的私有对象仓库，按进程和主程序 pin 分开。只传给这一次 ld.so。
 * 这里的目标总是同仓库 objects 下的十六位编号，不接受客体指定路径。 */
struct ng_elf_names {
    int pin, dir;
    char location[PATH_MAX];
};

static int ng_names_path(struct ng_elf_names *names) {
    long pid=ng_host_call(SYS_getpid,0,0,0,0,0);
    if(pid<=0 || !g_ddnatv_root_len ||
       snprintf(names->location,sizeof(names->location),"%s/var/lib/ng-inode/.ld-%ld-%d",
                g_ddnatv_root,pid,names->pin)>=(int)sizeof(names->location)){
        errno=EINVAL;return -1;
    }
    return 0;
}

static int ng_names_open(const char *path) {
    return ng_host_call(SYS_openat,AT_FDCWD,path,
                        O_RDONLY|O_CLOEXEC|O_NOFOLLOW|O_DIRECTORY,0,0);
}

static void ng_names_clear(struct ng_elf_names *names) {
    int saved=errno;
    if(names->dir>=0){
        union { struct dirent align; unsigned char data[4096]; } entries;
        for(;;){
            long len=ng_host_call(SYS_getdents64,names->dir,entries.data,sizeof(entries.data),0,0);
            if(len<=0)break;
            for(long i=0;i<len;){
                struct dirent *e=(struct dirent *)(entries.data+i);
                if(!e->d_reclen || e->d_reclen>len-i)break;
                i+=e->d_reclen;
                char target[48];
                long n=ng_host_call(SYS_readlinkat,names->dir,e->d_name,target,sizeof(target)-1,0);
                if(n!=27 || memcmp(target,"../objects/",11))continue;
                target[n]=0;
                if(strspn(target+11,"0123456789abcdef")==16)
                    ng_host_call(SYS_unlinkat,names->dir,e->d_name,0,0,0);
            }
        }
        ng_host_call(SYS_close,names->dir,0,0,0,0);
        ng_host_call(SYS_unlinkat,AT_FDCWD,names->location,AT_REMOVEDIR,0,0);
        names->dir=-1;
    }
    errno=saved;
}

/* 在依赖的构造器或 ld.so 本身出错时，可能来不及执行 NG 构造器。
 * 下次建立名称视图时只清理已退出进程的私有目录。PID 仍存在、无权
 * 查询或名称不完整都保留。对象和真实客体目录永远不参与清理。 */
static void ng_names_reap(void) {
    char parent[PATH_MAX];
    if(snprintf(parent,sizeof(parent),"%s/var/lib/ng-inode",g_ddnatv_root)>=(int)sizeof(parent))return;
    int fd=ng_names_open(parent);
    if(fd<0)return;
    union { struct dirent align; unsigned char data[2048]; } entries;
    for(;;){
        long len=ng_host_call(SYS_getdents64,fd,entries.data,sizeof(entries.data),0,0);
        if(len<=0)break;
        for(long i=0;i<len;){
            struct dirent *e=(struct dirent *)(entries.data+i);
            if(!e->d_reclen || e->d_reclen>len-i)break;
            i+=e->d_reclen;
            int owner,pin;
            char extra;
            if(sscanf(e->d_name,".ld-%9d-%9d%c",&owner,&pin,&extra)!=2 || owner<=0 || pin<3)continue;
            if(ng_host_call(SYS_kill,owner,0,0,0,0)!=-1 || errno!=ESRCH)continue;
            struct ng_elf_names stale={.dir=-1};
            if(snprintf(stale.location,sizeof(stale.location),"%s/.ld-%d-%d",parent,owner,pin)
                >=(int)sizeof(stale.location))continue;
            stale.dir=ng_names_open(stale.location);
            ng_names_clear(&stale);
        }
    }
    ng_host_call(SYS_close,fd,0,0,0,0);
}

static int ng_names_begin(struct ng_elf_names *names) {
    if(names->dir<0){
        ng_names_reap();
        if(ng_names_path(names)<0 ||
           ng_host_call(SYS_mkdirat,AT_FDCWD,names->location,0700,0,0)<0)return -1;
        names->dir=ng_names_open(names->location);
        if(names->dir<0){
            int saved=errno;
            ng_host_call(SYS_unlinkat,AT_FDCWD,names->location,AT_REMOVEDIR,0,0);
            errno=saved;return -1;
        }
    }
    return 0;
}

static int ng_names_add(struct ng_elf_names *names,const char *name,const char *object,int fd) {
    const char *id=strrchr(object,'/');
    if(!*name || strchr(name,'/') || !strcmp(name,".") || !strcmp(name,"..") ||
       !id || strlen(++id)!=16 || strspn(id,"0123456789abcdef")!=16){
        errno=EINVAL;return -1;
    }
    if(ng_names_begin(names))return -1;
    char dest[28]="../objects/";
    memcpy(dest+11,id,17);
    if(ng_host_call(SYS_symlinkat,dest,names->dir,name,0,0)<0 && errno!=EEXIST)return -1;
    struct stat expected,actual;
    if(ng_host_call(SYS_fstat,fd,&expected,0,0,0) ||
       ng_host_call(SYS_newfstatat,names->dir,name,&actual,0,0))return -1;
    if(expected.st_dev!=actual.st_dev || expected.st_ino!=actual.st_ino){
        errno=ESTALE;return -1;
    }
    return 0;
}

static int ng_names_slot;

/* dlopen 的二级依赖也可能没有 SONAME。ld.so 只在 exec 时读取搜索
 * 路径，因此沿用本进程已注册的目录名，只在重试期间发布刚核验的单个
 * 对象。并发或递归命中同一目录时不接管别人的目录，退回普通路径。 */
static void *ng_dlopen_named(const char *name,const char *backing,int fd,
                             void *(*load)(const char *,int)) {
    if(ng_names_slot>=3 && !strpbrk(name,"/$")){
        struct ng_elf_names names={.pin=ng_names_slot,.dir=-1};
        void *result=NULL;
        if(!ng_names_add(&names,name,backing,fd))
            result=load(name,RTLD_LAZY|RTLD_LOCAL);
        ng_names_clear(&names);
        if(result)return result;
    }
    return load(backing,RTLD_LAZY|RTLD_LOCAL);
}

/* Consume only our O_PATH pin. Never close a descriptor merely because a
 * number appeared in an inherited environment. The hook runs before main. */
static void ng_release_dynamic_pin(void) {
    const char *value=getenv("DDNATV_ELF_PIN");
    if(!value)return;
    int fd;
    uintmax_t device,inode;
    char extra;
    int parsed=sscanf(value,"%d:%ju:%ju%c",&fd,&device,&inode,&extra);
    int aliases=parsed==4 && extra=='+' && !strcmp(strchr(value,'+'),"+");
    unsetenv("DDNATV_ELF_PIN");
    if((parsed!=3 && !aliases) || fd<3)return;
    long flags=ng_host_call(SYS_fcntl,fd,F_GETFL,0,0,0);
    struct stat st;
    if(flags>=0 && (flags&O_PATH) && !ng_host_call(SYS_fstat,fd,&st,0,0,0) &&
       S_ISREG(st.st_mode) && st.st_dev==device && st.st_ino==inode){
        if(aliases){
            struct ng_elf_names names={.pin=fd,.dir=-1};
            if(!ng_names_path(&names))names.dir=ng_names_open(names.location);
            if(names.dir>=0)ng_names_slot=fd;
            ng_names_clear(&names);
        }
        ng_host_call(SYS_close,fd,0,0,0,0);
    }
}

/* NG-ELF：用 FD 进入原版 ld.so 时，内核无法识别 .ng-ref。除 ELF 自带的
 * RPATH/RUNPATH 外，只接受本次 exec 明确给出的客体目录。不能把启动器的
 * 私有库目录、系统默认值或图形组件自动发布的搜索路径当作应用声明。 */
static const char *ng_program_dirs(char *const envp[]) {
    for(int i=0;envp && envp[i];i++) {
        if(strncmp(envp[i],"LD_LIBRARY_PATH=",16))continue;
        const char *dirs=envp[i]+16;
#ifdef NG_SCOPED_ABI
        if(ng_guest_library_dirs && !strcmp(dirs,ng_guest_library_dirs))return NULL;
#endif
        return *dirs?dirs:NULL;
    }
    return NULL;
}

/* 保留 ld.so 搜索次序，不递归扫描目录。按 DT_NEEDED 广度优先处理，只有
 * 在应用显式目录命中托管库后才沿同目录继续解析。普通文件优先，遇到
 * 循环按稳定对象名去重。队列、深度、字符串表和 --preload 都有界。 */
static int ng_program_deps(const char *pin, const char *libraries, const char *dirs,
                           char *preload, size_t capacity, struct ng_elf_names *aliases,
                           char (*keys)[256]) {
    struct item { size_t offset, bytes; const char *dir; size_t len; unsigned depth; int recurse; };
    struct item queue[ELF_MAX_NEEDED];
    unsigned head=0,tail=0;
    int need_names=0;
    size_t used=strlen(preload);
    char cwd[PATH_MAX]={0};
    struct item from={0};
    for(;;) {
        unsigned char hdr[64];
        char runpath[1024], needed[4096];
        int count=0,has_soname=0;
        // 二级依赖只读之前通过 ng_loader_target 权限检查的对象。
        char *object=preload+from.offset;
        char saved=object[from.bytes];
        if(from.depth)object[from.bytes]=0;
        int fd=ng_host_call(SYS_openat,AT_FDCWD,from.depth?object:pin,O_RDONLY|O_CLOEXEC|(from.depth?O_NOFOLLOW:0),0,0);
        if(fd<0)return -1;
        ssize_t n=pread(fd,hdr,sizeof(hdr),0);
        int kind=n>0?elf_read_dynamic(fd,hdr,n,runpath,sizeof(runpath),needed,sizeof(needed),&count,NULL,&has_soname):0;
        if(from.depth && !has_soname)need_names=1;
        if(from.depth)object[from.bytes]=saved;
        ng_finish(fd,0);
        // 库自身的旧式 RPATH 优先于环境，不能用后者抢先加载其他版本。
        if(from.depth && (kind==2 || !from.recurse))count=0;
        const char *name=needed;
        for(int i=0;i<count;i++,name+=strlen(name)+1){
            if(!*name || strchr(name,'/'))continue;
            for(const char *p=libraries; p && *p;){
                size_t len=strcspn(p,":");
                const char *dir=p;
                p=p[len]?p+len+1:NULL;
                if(!len || len+strlen(name)+2>PATH_MAX)continue;
                char path[PATH_MAX], backing[PATH_MAX];
                const char *base="";
                if(*dir!='/'){
                    // ./lib 相对客体当前目录。若该目录来自外部挂载，不扩展范围。
                    if(!dirs || !lib_dir_list_has(dirs,dir,len))continue;
                    if(!*cwd){
                        long size=ng_host_call(SYS_readlinkat,AT_FDCWD,"/proc/self/cwd",cwd,sizeof(cwd)-1,0);
                        if(size<=0 || size>=(long)sizeof(cwd)-1 || !get_rootfs_subpath(cwd)){
                            cwd[0]=0;
                            break;
                        }
                        cwd[size++]='/';
                        cwd[size]=0;
                    }
                    base=cwd;
                }
                if(snprintf(path,sizeof(path),"%s%.*s/%s",base,(int)len,dir,name)>=(int)sizeof(path))continue;
                const char *rel=get_rootfs_subpath(path);
                if(!rel || climbs_past_root("",rel))continue;
                struct stat st;
                if(!ng_host_call(SYS_newfstatat,AT_FDCWD,path,&st,0,0))break;
                if(errno!=ENOENT && errno!=ENOTDIR)break;
                int local=dirs && !is_rootfs_default_lib_dir(dir,len) &&
                    (*dir=='/' ? len>g_ddnatv_root_len &&
                     (lib_dir_list_has(dirs,rel,len-g_ddnatv_root_len) ||
                      lib_dir_list_has(dirs,dir,len)) :
                     lib_dir_list_has(dirs,dir,len));
#ifdef NG_SCOPED_ABI
                if(local && ng_guest_library_dirs && lib_dir_list_has(ng_guest_library_dirs,
                        *dir=='/'?rel:dir,*dir=='/'?len-g_ddnatv_root_len:len))local=0;
#endif
                if(!local && (from.depth || !kind))continue;
                // 普通符号链接也交给 ng_follow，禁止跳过目录搜索权和文件读取权。
                int obj=ng_loader_target(path,backing);
                if(obj==-1)return -1;
                if(obj<0)continue;
                ng_finish(obj,0);
                if(from.depth && (len!=from.len || memcmp(dir,from.dir,len)))break;
                if(strpbrk(backing,": ")){errno=EINVAL;return -1;}
                size_t bytes=strlen(backing);
                if(lib_dir_list_has(preload,backing,bytes))break;
                if(used+bytes+2>capacity){errno=E2BIG;return -1;}
                preload[used++]=':';
                memcpy(preload+used,backing,bytes+1);
                if(tail==ELF_MAX_NEEDED || strlen(name)>=sizeof(keys[0])){errno=E2BIG;return -1;}
                strcpy(keys[tail],name);
                queue[tail++]=(struct item){used,bytes,dir,len,from.depth+1,
                                            local && from.depth<DLOPEN_PRELOAD_DEPTH};
                used+=bytes;
                break;
            }
        }
        if(head==tail)break;
        from=queue[head++];
    }
    /* 依赖图内只要有一个无 SONAME 的库，就让 ld.so 按原依赖顺序加载
     * 整个图。混用 --preload 会改变 C++ 静态初始化顺序和符号优先级。 */
    if(need_names)for(unsigned i=0;i<tail;i++){
        char *object=preload+queue[i].offset;
        object[queue[i].bytes]=0;
        int fd=ng_host_call(SYS_openat,AT_FDCWD,object,O_PATH|O_CLOEXEC|O_NOFOLLOW,0,0);
        if(fd<0)return -1;
        int rc=ng_names_add(aliases,keys[i],object,fd);
        ng_finish(fd,rc);
        if(rc)return -1;
    }
    return 0;
}

/* GLIBC-ALLOC-BOOT：只有声明 jemalloc 的普通 glibc 程序才走到这里。
 * 禁用分配器在装载期间主动创建的后台线程，保留同步回收，应用仍可通过
 * mallctl 主动开启。显式 MALLOC_CONF（含空值）有优先权。只操作
 * prepare_ddnatv_env 为当前 exec/spawn 留出的两个槽位，不写父进程环境。 */
static void ng_allocator_boot(char **env, mode_t mode) {
    if(!env || (mode & (S_ISUID|S_ISGID)) || getuid()!=geteuid() || getgid()!=getegid())return;
    size_t n=0;
    while(env[n]) {
        if(!strncmp(env[n],"MALLOC_CONF=",12))return;
        ++n;
    }
    char *config=strdup("MALLOC_CONF=background_thread:false");
    char *mark=strdup("DDNATV_ALLOC_BOOT=1");
    if(!config || !mark){free(config);free(mark);return;}
    env[n]=config;
    env[n+1]=mark;
    env[n+2]=NULL;
}

static int ng_exec_dynamic_pin(orig_execve_f_type execute, const char *loader,
                               const char *hook, const char *libraries, const char *target,
                               const char *name, char *const argv[], char *const envp[],
                               int fd, char pin[64], const struct stat *st, int deps, int jemalloc) {
    if(in_exec_rehearsal())return ng_finish(fd,0);
    if(!hook){errno=ENOENT;return ng_finish(fd,-1);}
    if(fd<3){
        int copy=fcntl(fd,F_DUPFD_CLOEXEC,3);
        ng_finish(fd,copy);
        if(copy<0)return -1;
        fd=copy;
        snprintf(pin,64,"/proc/self/fd/%d",fd);
    }
    /* 多级 C++/Qt 库可有数十个依赖。每个托管对象的完整路径包含
     * 空间根，8 KiB 在长路径下会过早 E2BIG。只给有依赖的托管
     * ELF 分配临时堆空间，不能挤占工作线程的小栈。 */
    enum { preload_limit = 64 * 1024 };
    char *preload=NULL;
    struct ng_elf_names aliases={.pin=fd,.dir=-1};
    const char *modules=hook;
    const char *dirs=ng_program_dirs(envp);
    /* 与 NG 的客户端预加载规则一致。身份切换期间不得用调用者给的目录
     * 在托管对象里额外预加载依赖，即使主程序自身没有 set-id 位。 */
    if((deps || dirs) && !(st->st_mode&(S_ISUID|S_ISGID)) &&
       getuid()==geteuid() && getgid()==getegid()){
        if(strlen(hook)>=preload_limit){errno=E2BIG;return ng_finish(fd,-1);}
        preload=malloc(preload_limit+ELF_MAX_NEEDED*256);
        if(!preload)return ng_finish(fd,-1);
        strcpy(preload,hook);
        if(ng_program_deps(pin,libraries,dirs,preload,preload_limit,&aliases,
                           (char (*)[256])(preload+preload_limit))){
            ng_names_clear(&aliases);
            free(preload);
            return ng_finish(fd,-1);
        }
        if(aliases.dir<0)modules=preload;
        /* 有显式非系统库目录的托管程序可能到运行期才载入插件。
         * 预留一个空目录，使 ld.so 缓存它为有效路径。未设置搜索目录
         * 的一般程序不付出这个开销。 */
        if(aliases.dir<0 && dirs){
            for(const char *p=dirs; *p;){
                size_t len=strcspn(p,":");
                if(len && !is_rootfs_default_lib_dir(p,len) &&
                   (*p!='/' || !get_rootfs_subpath(p))){
                    ng_names_begin(&aliases);
                    break;
                }
                p+=len;
                if(*p)p++;
            }
        }
    }
    char *with_names=NULL;
    if(aliases.dir>=0 && asprintf(&with_names,"%s:%s",aliases.location,libraries)<0){
        ng_names_clear(&aliases);
        free(preload);return ng_finish(fd,-1);
    }
    char **args=build_ldso_argv(loader,modules,with_names?with_names:libraries,pin,name,argv);
    args=ng_qt_argv(args,target,libraries,envp,st->st_mode);
    if(!args){
        ng_names_clear(&aliases);free(with_names);free(preload);return ng_finish(fd,-1);
    }
    char **env=ensure_hook_in_envp(envp,target,libraries);
    if(jemalloc)ng_allocator_boot(env,st->st_mode);
    size_t count=0;
    while(env && env[count])count++;
    char **handoff=env?malloc((count+2)*sizeof(*handoff)):NULL;
    int result=-1;
    if(handoff){
        char marker[96];
        snprintf(marker,sizeof(marker),"DDNATV_ELF_PIN=%d:%ju:%ju%s",fd,
                 (uintmax_t)st->st_dev,(uintmax_t)st->st_ino,with_names?"+":"");
        handoff[0]=marker;
        memcpy(handoff+1,env,(count+1)*sizeof(*env));
        if(!fcntl(fd,F_SETFD,0))result=run_execve(execute,loader,args,handoff);
    }
    int saved=errno;
    close(fd);
    free(handoff);
    free_modified_env(env,envp);
    free(args);
    ng_names_clear(&aliases);
    free(with_names);
    free(preload);
    errno=saved;
    return result;
}

static int ng_go_exec(orig_execve_f_type execute, const char *loader, const char *program,
                      const char *libraries,char *const argv[],char *const envp[]) {
    if(in_exec_rehearsal()) {errno=0;return 0;}
    char guest[PATH_MAX], paths[PATH_MAX*6], segment[PATH_MAX];
    if(!guest_path_of_host_dir(program,guest,sizeof(guest))) {errno=ENOENT;return -1;}
    char *copy=strdup(libraries);
    if(!copy) return -1;
    size_t length=0;
    paths[0]='\0';
    for(char *next=copy,*entry;(entry=strsep(&next,":"))!=NULL;) {
        if(!*entry) continue;
        const char *name=guest_path_of_host_dir(entry,segment,sizeof(segment));
        if(!name) continue;
        size_t count=strlen(name);
        if(length+count+2>sizeof(paths)){free(copy);errno=ENAMETOOLONG;return -1;}
        if(length) paths[length++]=':';
        memcpy(paths+length,name,count+1);
        length+=count;
    }
    free(copy);
    const char *network=NULL;
#ifndef NG_SCOPED_ABI
    // MUSL-09: 只传客体只读路径。原始 envp 仍按下方规则过滤宿主加载器环境。
    if(ng_musl_tun_available(loader)) network=NG_MUSL_TUN;
#endif
    char **args=build_ldso_argv(loader,network,paths,guest,guest,argv);
    if(!args) return -1;
    int error=0;
    char **via=loader_argv(loader,args,&error);
    if(error) {free(args);errno=error;return -1;}
    size_t count=0;
    while(envp && envp[count]) count++;
    char **env=calloc(count+1,sizeof(char *));
    if(!env) {free(via);free(args);return -1;}
    size_t out=0;
    for(size_t i=0;i<count;i++) {
        if(strncmp(envp[i],"DDNATV_",7) && strncmp(envp[i],"LD_PRELOAD=",11)
           && strncmp(envp[i],"LD_LIBRARY_PATH=",16)) env[out++]=envp[i];
    }
    if(ng_static_start(loader,-1,program)) {
        error=errno;
        free(env);free(via);free(args);
        errno=error;
        return -1;
    }
    execute(via?g_exec_loader:loader,via?via:args,env);
    _exit(errno==ENOENT?127:126);
}
