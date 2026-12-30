/* NG-DL：运行时和插件通过 dladdr 查找相邻文件。例如 HotSpot 从
 * lib/server/libjvm.so 反推 lib/modules。ld.so 必须打开实际的数据对象，
 * 客体只应看到它自己的库路径。这里不改变装载、符号和基址语义。 */
struct ng_dl_name {
    struct ng_dl_name *next;
    char object[17];
    char name[];
};

/* dli_fname 可能被长期持有，不能返回栈地址或复用线程缓冲区。每个查询过的
 * 托管对象仅保留一份不可变名字，进程退出时释放。用原子发布避免在加载器
 * 回调中获取互斥锁，fork 后子进程也不需要重置锁。 */
static const char *ng_dl_object_name(const char *path) {
    static const char prefix[] = "/var/lib/ng-inode/objects/";
    if (strncmp(path, prefix, sizeof(prefix) - 1)) return path;
    const char *id = path + sizeof(prefix) - 1;
    if (strlen(id) != 16 || strspn(id, "0123456789abcdef") != 16) return path;
    static struct ng_dl_name *names;
    struct ng_dl_name *head = __atomic_load_n(&names, __ATOMIC_ACQUIRE);
    struct ng_dl_name *entry = NULL;
    do {
        for (struct ng_dl_name *p = head; p; p = p->next) {
            if (!strcmp(p->object, id)) {
                if (entry) free(entry);
                return p->name;
            }
        }
        if (!entry) {
            /* 与 /proc/self/fd 共用经 inode 核实的名字，兼容 exec 时预载的
             * 依赖。没有可验证的名字时不缓存失败，后续查询仍可以重试。 */
            char name[PATH_MAX];
            size_t len = sizeof(prefix) - 1 + 16;
            memcpy(name, path, len + 1);
            ssize_t n = ng_display_inode_name(name, len, sizeof(name) - 1);
            if (n <= 0) return path;
            name[n] = 0;
            if (!strcmp(name, path)) return path;
            entry = malloc(sizeof(*entry) + n + 1);
            if (!entry) return path;
            memcpy(entry->object, id, sizeof(entry->object));
            memcpy(entry->name, name, n + 1);
        }
        entry->next = head;
    } while (!__atomic_compare_exchange_n(&names, &head, entry, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE));
    return entry->name;
}

int dladdr(const void *address, Dl_info *info) {
    typedef int (*lookup_fn)(const void *, Dl_info *);
    static lookup_fn lookup;
    static _Thread_local int resolving;
    lookup_fn native = __atomic_load_n(&lookup, __ATOMIC_ACQUIRE);
    if (!native) {
        if (resolving) return 0;
        resolving = 1;
        native = (lookup_fn)dlsym(RTLD_NEXT, "dladdr");
        resolving = 0;
        if (!native) return 0;
        __atomic_store_n(&lookup, native, __ATOMIC_RELEASE);
    }
    int ok = native(address, info);
    /* 启动器自身依赖真实路径定位根目录和下一次 exec 的 preload。
     * 保留解析器或分配器重入时的原始查询，不在其中递归查找 inode。 */
    if (!ok || resolving || !g_initialized || address == (const void *)init_ddnatv_hook ||
        address == (const void *)ddnatv_hook_library || !info->dli_fname || info->dli_fname[0] != '/')
        return ok;
    const char *path = get_rootfs_subpath(info->dli_fname);
    if (path) {
        int saved = errno;
        resolving = 1;
        info->dli_fname = *path ? ng_dl_object_name(path) : "/";
        resolving = 0;
        errno = saved;
    }
    return ok;
}
