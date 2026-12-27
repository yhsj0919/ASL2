// Ordinary (non-supervised) counterpart of index-unlink-test.c.
// cc -O2 -Wall -Wextra -Werror batch-unlink-test.c -o batch-unlink-test
#define _GNU_SOURCE
#include <assert.h>
#include <sys/wait.h>
#include <unistd.h>

static unsigned reads;
static ssize_t counted(int d, const char *p, char *buf, size_t n) {
    ++reads;
    return readlinkat(d,p,buf,n);
}
#define readlinkat counted
#include "store.c"
#undef readlinkat

static int make_file(struct ng_store *s, const char *name) {
    int fd = ng_create(s,name,(struct ng_owner){1001,1001},0600,O_RDWR);
    assert(fd >= 0);
    return fd;
}

int main(void) {
    char tmp[] = "./ng-batch-XXXXXX";
    assert(mkdtemp(tmp));
    int root = open(tmp,O_DIRECTORY|O_RDONLY);
    struct ng_store s;
    assert(root >= 0 && !ng_init(&s,root));
    int data = make_file(&s,"base");
    assert(write(data,"X",1) == 1);
    assert(!ng_link(&s,"base","old-alias"));
    for (int i=0; i<400; ++i) {
        char name[32];
        snprintf(name,sizeof(name),"test%d",i);
        close(make_file(&s,name));
    }
    reads=0;
    for (int i=0; i<400; ++i) {
        char name[32];
        snprintf(name,sizeof(name),"test%d",i);
        assert(!ng_unlink(&s,name));
    }
    printf("400 unlinks readlinkat=%u\n",reads);
    assert(reads < 1200);
    assert(!ng_unlink(&s,"old-alias"));
    char id[17], ch;
    assert(!ng_resolve(s.names,"base",id) && ng_count(s.names,id)==1);
    close(make_file(&s,"warm"));
    ng_batch.directory = 0;
    assert(!ng_unlink(&s,"warm"));
    assert(ng_only_name(&ng_batch,id));
    pid_t child=fork();
    if (!child) _exit(ng_link(&s,"base","child")!=0);
    int status;
    assert(child>0 && waitpid(child,&status,0)==child && status==0);
    int one=1;
    assert(!fsetxattr(data,count_key,&one,sizeof(one),0));
    struct stat changed;
    assert(!fstat(s.names,&changed));
    ng_batch.changed = changed.st_ctim;  // force the same timestamp tick
    assert(!ng_unlink(&s,"base"));
    int live=ng_open(&s,"child",O_RDONLY);
    assert(live>=0 && read(live,&ch,1)==1 && ch=='X');
    close(live);
    // Interruption between generation invalidation and a new alias.
    assert(!fremovexattr(s.names,alias_key));
    assert(!symlinkat(id,s.names,"recovered"));
    assert(!fstat(s.names,&changed));
    ng_batch.changed = changed.st_ctim;
    assert(!ng_unlink(&s,"child"));
    assert(ng_count(s.names,id)==1);
    assert(!ng_unlink(&s,"recovered"));
    assert(ng_count(s.names,id)==0 && pread(data,&ch,1,0)==1 && ch=='X');
    close(data);
    close(s.names);
    close(s.objects);
    assert(!unlinkat(root,"names",AT_REMOVEDIR));
    assert(!unlinkat(root,"objects",AT_REMOVEDIR));
    close(root);
    assert(!rmdir(tmp));
    puts("PASS repeated deletion, peer alias, interrupted alias, stale count, open fd");
    return 0;
}
