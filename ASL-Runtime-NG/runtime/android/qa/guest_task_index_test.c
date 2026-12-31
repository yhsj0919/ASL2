// 用与 guest_session.c 相同的 Android NDK 参数编译。只构造内存中的任务树，
// 不启动客体，也不跟踪实际进程。固定制造同槽 TID，验证回收和复用不会串身份。
#define main ng_session_main
#include "../guest_session.c"
#undef main
#undef NDEBUG
#include <assert.h>

int main(void) {
    struct ng_tree tree = {0}, other = {0};
    const pid_t a = 417, b = a + sizeof(tree.recent) / sizeof(tree.recent[0]);
    struct ng_task *first = register_task(&tree, a);
    struct ng_task *second = register_task(&tree, b);
    struct ng_task *peer = register_task(&other, a);
    assert(first && second && peer && tree.pending == 2);
    first->user = 42;
    assert(task_slot(&tree, a) == task_slot(&tree, b));
    assert(find_task(&tree, a) == first && find_task(&other, a) == peer);
    assert(find_task(&tree, b) == second);
    retire_task(&tree, first);
    assert(*task_slot(&tree, b) == second && !find_task(&tree, a));
    first = register_task(&tree, a);
    assert(first && find_task(&tree, a) == first && !first->user);
    retire_task(&tree, first);
    assert(!*task_slot(&tree, a) && !find_task(&tree, a));
    assert(find_task(&tree, b) == second && find_task(&other, a) == peer);
    retire_task(&tree, second);
    retire_task(&other, peer);
    assert(!tree.pending && !other.pending && !tree.tasks && !other.tasks);
    puts("PASS task lookup, collision, retirement, reuse, independent trees");
    return 0;
}
