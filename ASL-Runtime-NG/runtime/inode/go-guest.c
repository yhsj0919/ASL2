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
