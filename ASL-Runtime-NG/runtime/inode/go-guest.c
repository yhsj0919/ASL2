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

static int ng_dynamic_go(const char *path) {
    int saved=errno, fd=open(path,O_RDONLY|O_CLOEXEC), result=0;
    if(fd>=0) {
        struct ddnatv_phdr segments[64];
        uint16_t arch=0;
        int count=read_elf_phdrs(fd,&arch,segments,64);
        result=count>0 && arch==EM_AARCH64 && elf_is_go(fd,segments,count);
        close(fd);
    }
    errno=saved;
    return result;
}

#ifdef NG_SCOPED_ABI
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
    if(ng_fd_permit(fd,pin,st,R_OK|X_OK))return ng_finish(fd,-1);
    return fd;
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
    unsetenv("DDNATV_ELF_PIN");
    if(parsed!=3 || fd<3)return;
    long flags=ng_host_call(SYS_fcntl,fd,F_GETFL,0,0,0);
    struct stat st;
    if(flags>=0 && (flags&O_PATH) && !ng_host_call(SYS_fstat,fd,&st,0,0,0) &&
       S_ISREG(st.st_mode) && st.st_dev==device && st.st_ino==inode)
        ng_host_call(SYS_close,fd,0,0,0,0);
}

static int ng_exec_dynamic_pin(orig_execve_f_type execute, const char *loader,
                               const char *hook, const char *libraries, const char *target,
                               const char *name, char *const argv[], char *const envp[],
                               int fd, char pin[64], const struct stat *st) {
    if(in_exec_rehearsal())return ng_finish(fd,0);
    if(!hook){errno=ENOENT;return ng_finish(fd,-1);}
    if(fd<3){
        int copy=fcntl(fd,F_DUPFD_CLOEXEC,3);
        ng_finish(fd,copy);
        if(copy<0)return -1;
        fd=copy;
        snprintf(pin,64,"/proc/self/fd/%d",fd);
    }
    char **args=build_ldso_argv(loader,hook,libraries,pin,name,argv);
    if(!args)return ng_finish(fd,-1);
    char **env=ensure_hook_in_envp(envp,target,libraries);
    size_t count=0;
    while(env && env[count])count++;
    char **handoff=env?malloc((count+2)*sizeof(*handoff)):NULL;
    int result=-1;
    if(handoff){
        char marker[96];
        snprintf(marker,sizeof(marker),"DDNATV_ELF_PIN=%d:%ju:%ju",fd,
                 (uintmax_t)st->st_dev,(uintmax_t)st->st_ino);
        handoff[0]=marker;
        memcpy(handoff+1,env,(count+1)*sizeof(*env));
        if(!fcntl(fd,F_SETFD,0))result=run_execve(execute,loader,args,handoff);
    }
    int saved=errno;
    close(fd);
    free(handoff);
    free_modified_env(env,envp);
    free(args);
    errno=saved;
    return result;
}
#endif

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
    char **args=build_ldso_argv(loader,NULL,paths,guest,guest,argv);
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
