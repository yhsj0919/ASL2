#define _GNU_SOURCE
#include <unistd.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/vfs.h>
#include <fcntl.h>
#include <stdio.h>
#include <errno.h>
#include <stdlib.h>
#define CHECK(cond) do { if(!(cond)) { perror(#cond); return __LINE__; } } while(0)

/* Probe the parent before the database exists, then reopen the managed
 * inode without following a user-created final symlink. */
static int check_statfs(void) {
    char parent[80],name[96];
    snprintf(parent,sizeof(parent),"/tmp/ng-static-fs-%d",getpid());
    snprintf(name,sizeof(name),"%s/db",parent);
    char slash[96];
    snprintf(slash,sizeof(slash),"%s/",parent);
    CHECK(!syscall(SYS_mkdirat,AT_FDCWD,slash,0700));
    CHECK(syscall(SYS_mkdirat,AT_FDCWD,"///",0700)==-1 && errno==EEXIST);
    struct statfs fs,ref;
    CHECK(!syscall(SYS_statfs,parent,&fs));
    int dir=syscall(SYS_openat,AT_FDCWD,parent,O_DIRECTORY|O_RDONLY|O_CLOEXEC,0);
    CHECK(dir>=0);
    CHECK(!syscall(SYS_mkdirat,dir,"sub///",0700));
    CHECK(syscall(SYS_mkdirat,dir,"sub/",0700)==-1 && errno==EEXIST);
    CHECK(syscall(SYS_mkdirat,dir,"missing/sub/",0700)==-1 && errno==ENOENT);
    CHECK(!syscall(SYS_unlinkat,dir,"sub",AT_REMOVEDIR));
    CHECK(!syscall(SYS_fstatfs,dir,&ref));
    CHECK(fs.f_type==ref.f_type && fs.f_bsize==ref.f_bsize);
    CHECK(syscall(SYS_statfs,name,&fs)==-1 && errno==ENOENT);
    int flags=O_RDWR|O_CREAT|O_NOFOLLOW|O_CLOEXEC;
    int fd=syscall(SYS_openat,AT_FDCWD,name,flags,0600);
    CHECK(fd>=0 && write(fd,"a",1)==1);
    struct stat st,other;
    CHECK(!syscall(SYS_fstat,fd,&st) && st.st_uid==geteuid());
    CHECK(!syscall(SYS_newfstatat,dir,"db",&other,AT_SYMLINK_NOFOLLOW));
    CHECK(S_ISREG(other.st_mode) && st.st_ino==other.st_ino);
    CHECK(!syscall(SYS_statfs,name,&fs) && fs.f_type==ref.f_type);
    CHECK(!close(fd));
    fd=syscall(SYS_openat,dir,"db",flags,0600);
    char c;
    CHECK(fd>=0 && read(fd,&c,1)==1 && c=='a');
    CHECK(!close(fd));
    CHECK(!syscall(SYS_symlinkat,"db",dir,"link"));
    CHECK(syscall(SYS_openat,dir,"link",flags,0600)==-1 && errno==ELOOP);
    CHECK(!syscall(SYS_unlinkat,dir,"link",0));
    CHECK(!syscall(SYS_unlinkat,dir,"db",0));
    CHECK(!close(dir));
    CHECK(!syscall(SYS_unlinkat,AT_FDCWD,parent,AT_REMOVEDIR));
    puts("PASS static statfs, missing file, nofollow create and reopen");
    return 0;
}

int main(int argc,char **argv) {
    if (argc==1) return check_statfs();
    if (argc!=2) return 2;
    uid_t uid=(uid_t)strtoul(argv[1],NULL,10);
    uid_t real,effective,saved;
    CHECK(!getresuid(&real,&effective,&saved) && real==uid && effective==uid && saved==uid);
    CHECK(getgroups(0,NULL)==0);
    CHECK(syscall(SYS_geteuid)==uid && syscall(SYS_getgid)==77);
    int d=syscall(SYS_openat,AT_FDCWD,"/tmp",O_RDONLY|O_DIRECTORY,0);
    CHECK(d>=0);
    int fd=syscall(SYS_openat,d,"ng-phase-data",O_RDONLY,0);
    if(uid==4444) {
        CHECK(fd==-1 && errno==EACCES);
        puts("PASS ACL deny");
        return 0;
    }
    CHECK(fd>=0);
    struct stat st,other;
    CHECK(!syscall(SYS_fstat,fd,&st) && st.st_uid==1234 && st.st_gid==2345);
    CHECK(!syscall(SYS_newfstatat,d,"ng-phase-data",&other,0) && other.st_ino==st.st_ino);
    struct statx sx;
    CHECK(!syscall(SYS_statx,d,"ng-phase-data",0,STATX_BASIC_STATS,&sx) && sx.stx_uid==1234);
    char acl[128];
    CHECK(syscall(SYS_fgetxattr,fd,"system.posix_acl_access",acl,sizeof(acl))==44);
    if(uid) {
        CHECK(syscall(SYS_openat,d,"ng-phase-data",O_WRONLY,0)==-1 && errno==EACCES);
        puts("PASS ACL read only, stat, dirfd, uid/gid");
        return 0;
    }
    char name[80],alias[80];
    snprintf(name,sizeof(name),"ng-link-%d",getpid());
    snprintf(alias,sizeof(alias),"ng-other-%d",getpid());
    int f=syscall(SYS_openat,d,name,O_CREAT|O_EXCL|O_RDWR,0600);
    CHECK(f>=0);
    CHECK(!syscall(SYS_linkat,d,name,d,alias,0));
    CHECK(!syscall(SYS_fstat,f,&st) && st.st_nlink==2);
    CHECK(write(f,"ok",2)==2);
    int b=syscall(SYS_openat,d,alias,O_RDONLY,0);
    CHECK(b>=0);
    CHECK(!syscall(SYS_unlinkat,d,name,0));
    CHECK(!syscall(SYS_fstat,b,&other) && other.st_ino==st.st_ino && other.st_nlink==1);
    char data[2];
    CHECK(read(b,data,2)==2 && data[0]=='o' && data[1]=='k');
    CHECK(!syscall(SYS_unlinkat,d,alias,0));
    puts("PASS absolute, dirfd, fstat/statx, ACL, link/write/unlink/read");
}
