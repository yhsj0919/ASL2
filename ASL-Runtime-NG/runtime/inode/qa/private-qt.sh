#!/bin/sh
# 在已有编译器、Python 3、系统 fontconfig 和 FreeType 的 AArch64 glibc 验收空间运行。
# 仅在 /opt 下建临时包，不需要 Qt、真实显示器或第三方软件。用无关程序
# 和原始空 LD_PRELOAD 检查规则没有扩散到环境或子进程。
set -eu
dir=$(mktemp -d /opt/ng-qt.XXXXXXXX)
trap 'rm -rf -- "$dir"' EXIT
cd "$dir"
mkdir -p qt/plugins/platforms qt/lib child
printf 'int old_ft(void) { return 1; }\n' |
    cc -x c -shared -nostdlib -fPIC -Wl,-soname,libfreetype.so.6 -o qt/lib/libfreetype.so.6 -
cp qt/lib/libfreetype.so.6 qt/plugins/platforms/libqxcb.so
cc -x c - -Wl,-rpath,'$ORIGIN' -ldl -o app <<'C'
#define _GNU_SOURCE
#include <assert.h>
#include <dlfcn.h>
#include <spawn.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>
int main(int argc, char **argv) {
    if (argc == 3) {
        pid_t pid;
        assert(!posix_spawn(&pid, argv[1], NULL, NULL, argv + 1, environ));
        int status;
        assert(waitpid(pid, &status, 0) == pid && WIFEXITED(status));
        return WEXITSTATUS(status);
    }
    assert(argc == 2);
    int present = dlsym(RTLD_DEFAULT, "FT_Done_MM_Var") != NULL;
    assert(present == atoi(argv[1]));
    if (present) {
        assert(getenv("LD_PRELOAD") == NULL);
        execl("./child/app", "./child/app", "0", (char *)NULL);
        return 1;
    }
    return 0;
}
C
cp app child/app
unset LD_PRELOAD DISPLAY
export QT_QPA_PLATFORM=wayland
"$dir/app" 0
export DISPLAY=:123
"$dir/app" 1
"$dir/child/app" "$dir/app" 1
# 复现重打包共享库的实际偏移。仅搬移节表，保持动态符号、字符串和
# PT_LOAD 内容有效。截断一字节时必须拒绝判定，不能当成旧库缺符号。
python3 - <<'PY'
import struct
from pathlib import Path

lib = Path("qt/lib/libfreetype.so.6")
data = bytearray(lib.read_bytes())
offset, = struct.unpack_from("<Q", data, 40)
size, count = struct.unpack_from("<HH", data, 58)
target = 586076
assert data[:6] == b"\x7fELF\x02\x01" and size == 64 and count > 0
assert offset + size * count <= len(data) <= target
sections = data[offset:offset + size * count]
assert any(struct.unpack_from("<I", sections, i * size + 4)[0] == 11 for i in range(count))
struct.pack_into("<Q", data, 40, target)
sample = data.ljust(target, b"\0") + sections
lib.write_bytes(sample)
Path("truncated.so").write_bytes(sample[:-1])
PY
"$dir/app" 1
"$dir/child/app" "$dir/app" 1
cp truncated.so qt/lib/libfreetype.so.6
"$dir/app" 0
cp qt/plugins/platforms/libqxcb.so qt/lib/libfreetype.so.6
LD_PRELOAD= "$dir/app" 0
QT_QPA_PLATFORM=offscreen "$dir/app" 0
cp qt/lib/libfreetype.so.6 qt/plugins/platforms/libqwayland.so
"$dir/app" 0
rm qt/plugins/platforms/libqwayland.so
cp qt/lib/libfreetype.so.6 qt/lib/libfontconfig.so.1
"$dir/app" 0
rm qt/lib/libfontconfig.so.1
printf 'void FT_Done_MM_Var(void) {}\n' |
    cc -x c -shared -nostdlib -fPIC -Wl,-soname,libfreetype.so.6 -o qt/lib/libfreetype.so.6 -
"$dir/app" 0
echo NG_QT_FREETYPE_OK
