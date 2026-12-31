#pragma once

#include "alias-index.h"
#include <stddef.h>
#include <stdint.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/xattr.h>

// INODE-PEERS：一个真实桌面空间有 102735 个名字，只有 15 对硬链接。
// 进程树每次启动、进程间 link 换代都重读全部名字，甚至慢于加载应用。
// 把可能有多个名字的 ID 和候选 token 保存在私有 names 目录，不占用
// 客体文件的属性，也不往 names/objects 增加会被当作用户数据的文件。
// 只有完整扫描或在已有完整表上持 LOCK_EX 更新才可发布。此表不能证明
// 文件存在；删除、恢复可能留下过期 token，正命中仍须逐个核对。
static const char ng_peers_key[] = "user.ng.peers.v1";
struct ng_peer { uint64_t id, token; };
struct ng_peers {
    uint64_t check, device, directory, generation[2];
    uint64_t used;
    // 目录 xattr 有大小限制。不规则名字、超出容量的 ID 永远不做
    // 否定推断。位碰撞最多使无关对象走旧路径，不会遗漏额外链接。
    unsigned char uncertain[256];
    struct ng_peer items[128];
};

static inline size_t ng_peers_size(const struct ng_peers *p) {
    return offsetof(struct ng_peers, items) + p->used * sizeof(p->items[0]);
}

// xattr 整条原子替换。额外校验长度、内容和目录身份，防止短记录或
// 恢复到另一目录的旧表命中。此校验只用于检测数据损坏。
static inline uint64_t ng_peers_check(const struct ng_peers *p) {
    uint64_t v = UINT64_C(14695981039346656037);
    const unsigned char *bytes = (const unsigned char *)p;
    size_t end = ng_peers_size(p);
    for (size_t i = sizeof(p->check); i < end; ++i)
        v = (v ^ bytes[i]) * UINT64_C(1099511628211);
    return v;
}

static inline int ng_peers_read(int names, struct ng_peers *p, const struct stat *st,
                                 const uint64_t generation[2]) {
    ssize_t n = fgetxattr(names, ng_peers_key, p, sizeof(*p));
    return n >= (ssize_t)offsetof(struct ng_peers, items) &&
        p->used <= sizeof(p->items) / sizeof(p->items[0]) &&
        ng_peers_size(p) == (size_t)n && p->device == st->st_dev &&
        p->directory == st->st_ino && (generation[0] || generation[1]) &&
        !memcmp(p->generation, generation, sizeof(p->generation)) &&
        p->check == ng_peers_check(p);
}

static inline int ng_peers_write(int names, struct ng_peers *p, const uint64_t generation[2]) {
    if (generation != p->generation)
        memcpy(p->generation, generation, sizeof(p->generation));
    p->check = ng_peers_check(p);
    return fsetxattr(names, ng_peers_key, p, ng_peers_size(p), 0);
}

static inline int ng_peer_unknown(const unsigned char *bits, uint64_t id) {
    return bits[(id >> 3) & 255] & (1u << (id & 7));
}

static inline void ng_peer_defer(struct ng_peers *p, uint64_t id) {
    p->uncertain[(id >> 3) & 255] |= 1u << (id & 7);
}

static inline void ng_peer_add(struct ng_peers *p, uint64_t id, uint64_t token) {
    for (size_t i = 0; i < p->used; ++i)
        if (p->items[i].id == id && p->items[i].token == token) return;
    if (p->used == sizeof(p->items) / sizeof(p->items[0])) {
        ng_peer_defer(p, id);
        return;
    }
    p->items[p->used++] = (struct ng_peer){id, token};
}
