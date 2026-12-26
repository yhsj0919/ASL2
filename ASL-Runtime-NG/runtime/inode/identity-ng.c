#include <limits.h>

// Supplementary groups are part of the guest identity, independent of Android.
static int ng_groups(int capacity, gid_t *out, gid_t wanted, int lookup) {
    const char *p = getenv("NG_GROUPS");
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
