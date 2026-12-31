#pragma once

#include <stdint.h>
#include <sys/types.h>

/* Kernel PIDs remain kernel PIDs at the kernel boundary. The supervised
 * glibc ABI uses per-view IDs only for published guest domains. */
enum ng_tree_op {
    NG_TREE_SELF = 1,
    NG_TREE_LOOKUP,
    NG_TREE_NEW_PID_CHILD,
    NG_TREE_STATUS,
    NG_TREE_GUEST_CLONE,
    NG_TREE_GUEST_UNSHARE,
    NG_TREE_CANCEL_CLONE,
    NG_TREE_CHILD_NUMBER,
    NG_TREE_CHILD_TARGET,
    NG_TREE_CHILD_REAP,
    NG_TREE_GUEST_TARGET,
    NG_TREE_GUEST_STATUS,
    NG_TREE_MAP_UID,
    NG_TREE_MAP_GID,
    NG_TREE_DENY_GROUPS,
    NG_TREE_NS_OBSERVED,
    NG_TREE_NS_OPEN,
    NG_TREE_NS_QUERY,
    NG_TREE_FS_LISTENER,
    NG_TREE_TASK_LIST,
    NG_TREE_STATM,
    NG_TREE_TASK_COMM,
    NG_TREE_SELF_NS_ACCESS,
    NG_TREE_CHILD_UMASK,
    NG_TREE_SELF_FDS,
    NG_TREE_SELF_STAT,
};

/* Rights travel out of band. Neither a PID nor a guest fd number is
 * accepted as proof of possession of a namespace object. */
struct ng_ns_reply {
    int error;
    int type;
    unsigned owner;
};

/* Private, register-only guest ABI for the interval between close_range()
 * and exec. No guest pointer, target PID or channel is accepted. */
#define NG_SELF_CONTROL 0x4e475331U
#define NG_FS_CONTROL 0x4e474631U
#define NG_STATIC_DIRECTORY_EVENT 0x4e44
#define NG_SELF_DIRECTORY 0x4e474432U
enum ng_self_directory { NG_FD_LIST = 1, NG_TASK_METADATA };
enum ng_fs_op {
    NG_FS_SEAL_FDINFO = 1, NG_FS_SEAL_FD, NG_FS_CHDIR_ROOT, NG_FS_STATE,
    NG_FS_GET_CAPS, NG_FS_DROP_CAPS, NG_FS_IS_FD_LIST, NG_FS_AUDIT, NG_FS_DISPLAY,
    NG_FS_STACK_TOP, NG_FS_STACK_LIMIT, NG_FS_SINGLE_NAME, NG_FS_CHILD_AUDIT,
    NG_FS_STATIC_DIRENTS, NG_FS_COUNT_NAMES, NG_FS_COUNT_MORE
};
enum ng_self_field {
    NG_ID_STATE, NG_ID_UID, NG_ID_GID, NG_ID_PID, NG_ID_PARENT, NG_ID_DEPTH,
    NG_ID_SCOPE, NG_ID_NETWORK, NG_ID_GENERATION, NG_ID_USER, NG_ID_VIEW,
};

enum ng_id_state {
    NG_MAPPED_UID = 1,
    NG_MAPPED_GID = 2,
    NG_DENIED_GROUPS = 4,
    NG_IDS_READY = NG_MAPPED_UID | NG_MAPPED_GID,
};

struct ng_tree_request {
    uint32_t operation;
    pid_t pid;
    /* SCM_CREDENTIALS authenticates the process. A reservation is consumed
     * only on the requesting thread's own creation event. */
    pid_t tid;
    union {
        int observed_errno;
        pid_t subject_tid;
    };
};

struct ng_tree_reply {
    int error;
    unsigned uid, gid;
    pid_t pid, parent;
    unsigned depth;
    uint64_t scope, network, generation;
    uint64_t user_scope;
    unsigned mapped;
    int guest_view;
    pid_t native;
};

/* A bounded snapshot, never a handle to the supervisor's procfs. */
struct ng_tree_status {
    int error;
    uint32_t length;
    char text[2048];
};

/* The list contains only the tasks of one verified process. A complete
 * snapshot or an explicit overflow, never an open proc directory. */
enum { NG_TASK_LIMIT = 512 };
struct ng_tree_tasks {
    int error;
    uint32_t count;
    struct { uint64_t inode; pid_t tid; } entries[NG_TASK_LIMIT];
};
