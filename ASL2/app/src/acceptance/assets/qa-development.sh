#!/bin/bash
# 仅由独立包在新建的测试账号下运行，所有输出和工程留在该账号内。
set -euo pipefail
test "$(id -u)" != 0
test "$PWD" = "$HOME"
umask 077
export CI=true FLUTTER_SUPPRESS_ANALYTICS=true DART_SUPPRESS_ANALYTICS=true
export PUB_HOSTED_URL=https://pub.flutter-io.cn FLUTTER_STORAGE_BASE_URL=https://storage.flutter-io.cn
echo "NG_QA $(id -un) $(uname -m) $LANG $(locale charmap)"
if [ "$1" = flutter ]; then
    if [ ! -d flutter/.git ]; then
        tar -xf /tmp/flutter-source.tar
        git clone --quiet --branch 3.47.7 --no-hardlinks source.git flutter
    fi
    test "$(git -C flutter rev-parse HEAD)" = abaf9c523780a608bd46686fd5e53740a07077f8
    test "$(cat flutter/bin/internal/engine.version)" = deb287481e3ce9468f3434937ced4240a70539ca
    if [ ! -x flutter/bin/cache/dart-sdk/bin/dart ]; then
        mkdir -p flutter/bin/cache
        unzip -q -o /tmp/dart-sdk-linux-arm64.zip -d flutter/bin/cache
        cp flutter/bin/internal/engine.version flutter/bin/cache/engine-dart-sdk.stamp
    fi
    test "$(cat flutter/bin/cache/engine-dart-sdk.stamp)" = "$(cat flutter/bin/internal/engine.version)"
    dart=flutter/bin/cache/dart-sdk/bin/dart
    "$dart" --version
    printf '%s\n' "void main() => print('中文测试');" > example.dart
    result=$("$dart" example.dart)
    test "$result" = 中文测试
    echo "PASS Dart"
    timeout 200 flutter/bin/flutter --no-version-check --version
    echo "PASS Flutter CLI"
    exit
fi
if [ "$1" = widget ]; then
    export PATH="$HOME/flutter/bin:$PATH"
    test -f flutter/bin/flutter
    if [ ! -f ng_demo/pubspec.yaml ]; then
        timeout 240 flutter --no-version-check create --platforms=linux --no-pub ng_demo
    fi
    cd ng_demo
    timeout 180 flutter --no-version-check pub get
    timeout 180 flutter --no-version-check test --no-pub --reporter expanded test/widget_test.dart
    echo "PASS Flutter widget"
    exit
fi
if [ "$1" = flutterlinux ] || [ "$1" = flutterclean ]; then
    # widget 测试不会编译 GTK 可执行文件或产生 release AOT。复用同一套
    # SDK 和依赖，分别测清理后全量与增量构建，工具链不装进用户空间。
    export PATH="$HOME/flutter/bin:$PATH"
    cd ng_demo
    test "$PWD" = "$HOME/ng_demo" && test -f linux/CMakeLists.txt
    if [ "$1" = flutterclean ]; then
        timeout 120 flutter --no-version-check clean
        timeout 120 flutter --no-version-check pub get --offline
    fi
    echo "FLUTTER_BUILD begin $1 $(date +%s)"
    # GNU time 报告进程树中单个进程的 RSS 高水位，不等于所有并发进程之和。
    /usr/bin/time -f 'FLUTTER_TIME elapsed=%e user=%U sys=%S maxrss_kib=%M exit=%x' \
        timeout 600 flutter --no-version-check build linux --release --no-pub
    bundle=build/linux/arm64/release/bundle
    test -x "$bundle/ng_demo"
    for f in ng_demo lib/libapp.so lib/libflutter_linux_gtk.so data/icudtl.dat data/flutter_assets/AssetManifest.bin; do
        test -s "$bundle/$f"
        stat -Lc '%n %s' "$bundle/$f"
    done
    LC_ALL=C readelf -h "$bundle/ng_demo" | grep -F AArch64
    echo "PASS Flutter Linux ARM64 release $1 $(date +%s)"
    exit
fi
if [ "$1" = graphics ]; then
    test -x /usr/bin/glmark2-es2-wayland
    exit
fi
mkdir -p qa-languages
cd qa-languages
if [ "$1" = pipeline ]; then
    # 普通用户离线联调。每轮在新目录构建，禁止复用上次的可执行文件或报表。
    # Java 生成包含退货的订单，C++ 与 C 联合计价，Rust 汇总，Go 编码，
    # Node 用临时回环端口提供报表，Python 独立核算并检查落盘后重新读取。
    cd "$(mktemp -d pipeline.XXXXXXXX)"
    echo "TEST pipeline $PWD"
    cat > Orders.java <<'JAVA'
import java.nio.file.*;
class Orders {
    public static void main(String[] args) throws Exception {
        var regions = new String[]{"杭州", "西安", "深圳"};
        try (var file = Files.newBufferedWriter(Path.of("订单.csv"))) {
            file.write("地区,数量,单价分\n");
            for (int i = 0; i < 4096; i++) {
                int count = i % 11 == 0 ? -1 : i % 5 + 1;
                file.write(regions[i % 3] + "," + count + "," + (199 + i % 127) + "\n");
            }
        }
    }
}
JAVA
    javac -encoding UTF-8 Orders.java
    java -Xmx128m Orders
    cat > price.c <<'C'
long long price(int quantity, int cents) {
    return (long long)quantity * cents;
}
C
    cat > items.cpp <<'CPP'
#include <iostream>
#include <string>
extern "C" long long price(int, int);
int main() {
    std::string line, region;
    if (!std::getline(std::cin, line) || line != "地区,数量,单价分") return 1;
    while (std::getline(std::cin, region, ',')) {
        int count, cents;
        char comma;
        if (!(std::cin >> count >> comma >> cents) || comma != ',' || std::cin.get() != '\n') return 2;
        std::cout << region << '\t' << price(count, cents) << '\n';
    }
    return std::cin.eof() && std::cout ? 0 : 3;
}
CPP
    gcc -Wall -Werror -c price.c -o price.o
    g++ -std=c++17 -Wall -Werror items.cpp price.o -o items
    cat > totals.rs <<'RS'
use std::{collections::BTreeMap, io::{self, BufRead}};
fn main() {
    let mut totals = BTreeMap::<String, i64>::new();
    for line in io::stdin().lock().lines() {
        let line = line.unwrap();
        let (region, value) = line.split_once('\t').unwrap();
        *totals.entry(region.to_owned()).or_default() += value.parse::<i64>().unwrap();
    }
    for (region, total) in totals { println!("{region}\t{total}"); }
}
RS
    rustc totals.rs -o totals
    cat > report.go <<'GO'
package main
import ("encoding/json"; "fmt"; "io"; "os")
func main() {
    totals := map[string]int64{}
    for {
        var region string
        var cents int64
        n, err := fmt.Scan(&region, &cents)
        if n == 0 && err == io.EOF { break }
        if err != nil { panic(err) }
        totals[region] = cents
    }
    if err := json.NewEncoder(os.Stdout).Encode(totals); err != nil { panic(err) }
}
GO
    # 只使用已安装的标准库，避免首次构建用尽平板内存或联网下载工具链。
    GOTOOLCHAIN=local GOPROXY=off GOMAXPROCS=2 go build -p 2 -o report report.go
    ./items < 订单.csv | ./totals | ./report > 汇总.json
    cat > serve.cjs <<'JS'
const body = require('node:fs').readFileSync('汇总.json');
const server = require('node:http').createServer((req, res) => {
    if (req.url !== '/report') return res.writeHead(404).end();
    res.writeHead(200, {'Content-Type': 'application/json; charset=utf-8'}).end(body);
});
server.listen(0, '127.0.0.1', () => console.log(server.address().port));
// 在启动者意外退出时也有明确的回收期限。
setTimeout(() => process.exit(2), 20000).unref();
JS
    python3 - <<'PY'
import csv, http.client, json, subprocess
from collections import Counter
from pathlib import Path
expected = Counter()
with open('订单.csv', encoding='utf-8', newline='') as source:
    rows = list(csv.DictReader(source))
assert len(rows) == 4096
for row in rows:
    expected[row['地区']] += int(row['数量']) * int(row['单价分'])
assert dict(expected) == {'杭州': 940687, '西安': 942254, '深圳': 941731}
with subprocess.Popen(['node', 'serve.cjs'], stdout=subprocess.PIPE, text=True) as server:
    try:
        port = int(server.stdout.readline())
        client = http.client.HTTPConnection('127.0.0.1', port, timeout=5)
        try:
            client.request('GET', '/report')
            response = client.getresponse()
            assert response.status == 200 and response.headers.get_content_type() == 'application/json'
            payload = response.read()
        finally:
            client.close()
    finally:
        server.terminate()
        server.wait(timeout=5)
assert json.loads(payload) == dict(expected)
pending = Path('核对.tmp')
pending.write_bytes(payload)
pending.replace('核对.json')
actual = json.loads(Path('核对.json').read_bytes())
assert actual == dict(expected)
print('PASS pipeline', len(rows), 'rows', sum(actual.values()), 'cents', actual)
PY
    exit
fi
printf '%s' 中文测试 > 输入.txt
# 每个程序实际读取同一份 UTF-8 文件，编译器和运行时均需成功。
check_c() {
    gcc --version | head -n 1
    cat > check.c <<'EOF'
#include <stdio.h>
int main(void) {char s[64]; FILE *f=fopen("输入.txt","r"); if(!f || !fgets(s,sizeof s,f)) return 1; puts(s);return fclose(f);}
EOF
    gcc -Wall -Werror check.c -o test-c
    result=$(./test-c)
    test "$result" = 中文测试
    # 管理对象装载不能复用上次的 FD 名称，也不能通过动态加载器读取无权访问的对象。
    for n in 1 2 3; do
        echo "int ng_value(void) {return $n;}" | gcc -x c -fPIC -shared -o "libcheck$n.so" -
    done
    chmod 000 libcheck3.so
    python3 - <<'PY'
import ctypes, errno, os
expected = os.environ['PWD']
assert os.getcwd() == expected == os.readlink('/proc/self/cwd'), (os.getcwd(), expected)
getcwd = ctypes.CDLL(None, use_errno=True).getcwd
getcwd.argtypes = ctypes.c_void_p, ctypes.c_size_t
getcwd.restype = ctypes.c_void_p
for path in (expected, '/'):
    os.chdir(path)
    data = os.fsencode(path)
    buf = ctypes.create_string_buffer(len(data)+1)
    assert getcwd(buf,len(buf)) and buf.value == data
    assert not getcwd(buf,len(data)) and ctypes.get_errno() == errno.ERANGE
os.chdir(expected)
print("PASS guest cwd and ERANGE")
a, b = [ctypes.CDLL(f"./libcheck{n}.so") for n in (1,2)]
assert (a.ng_value(), b.ng_value()) == (1,2)
try: ctypes.CDLL("./libcheck3.so")
except OSError: pass
else: raise AssertionError("permission check missing")
os.chmod("libcheck3.so", 0o600)
PY
    # 同目录动态依赖由原版 ld.so 在 main 之前加载，不能只覆盖 dlopen。
    mkdir -p local/lib local/bin
    echo 'int answer(void){return 42;}' | gcc -x c -shared -fPIC -Wl,-soname,liblocalqa.so -o local/lib/liblocalqa.so -
    echo 'extern int answer(void); int main(){return answer()!=42;}' |
        gcc -x c - -Llocal/lib -llocalqa '-Wl,-rpath,$ORIGIN/../lib' -o local/bin/run
    ./local/bin/run
    chmod 000 local/lib/liblocalqa.so
    if ./local/bin/run 2>/dev/null; then echo "FAIL dependency permissions"; return 1; fi
    chmod 600 local/lib/liblocalqa.so
    "$PWD/local/bin/run"
    echo "PASS managed RUNPATH"
    # 打包工具只设置 LD_LIBRARY_PATH 的情况。无 RUNPATH，间接依赖也须能解析。
    echo 'extern int answer(void); int entry(void){return answer();}' |
        gcc -x c - -shared -fPIC -Wl,-soname,libentryqa.so -Llocal/lib -llocalqa -o local/lib/libentryqa.so
    echo 'extern int entry(void); int main(){return entry()!=42;}' |
        gcc -x c - -Llocal/lib -Wl,-rpath-link,local/lib -lentryqa -o local/bin/indirect
    LD_LIBRARY_PATH="$PWD/local/lib" ./local/bin/indirect
    LD_LIBRARY_PATH=./local/lib ./local/bin/indirect
    chmod 000 local/lib/liblocalqa.so
    if LD_LIBRARY_PATH=./local/lib ./local/bin/indirect 2>/dev/null; then echo "FAIL transitive read"; return 1; fi
    chmod 600 local/lib/liblocalqa.so
    echo "PASS managed LD_LIBRARY_PATH and transitive read"
    # 无 SONAME 时 ld.so 按 DT_NEEDED 文件名查找。两套同名库返回不同值，
    # 不能让先前执行留下的名称映射掩盖路径顺序、改名或失去权限。
    (
        work=$(mktemp -d "$PWD/no-soname.XXXXXXXX")
        trap 'chmod 700 "$work/a" 2>/dev/null || :; rm -rf -- "$work"' EXIT
        cd "$work"
        mkdir a b
        for dir in a b; do
            value=41 offset=1
            if [ "$dir" = b ]; then value=83 offset=3; fi
            echo "int leaf(void){return $value;}" |
                gcc -x c - -shared -fPIC -o "$dir/libngleafqa.so"
            echo "extern int leaf(void); int branch(void){return leaf()+$offset;}" |
                gcc -x c - -shared -fPIC -L"$dir" -lngleafqa -o "$dir/libngbranchqa.so"
        done
        for fn in leaf branch; do
            printf '#include <stdio.h>\nextern int %s(void); int main(void){printf("%%d\\n",%s());}\n' "$fn" "$fn" |
                gcc -x c - -La -Wl,-rpath-link,a "-lng${fn}qa" -o "$fn"
            tags=$(LC_ALL=C readelf -d "./$fn")
            [[ $tags == *"(NEEDED)"*"[libng${fn}qa.so]"* && $tags != *"(RUNPATH)"* && $tags != *"(RPATH)"* ]]
            if [ "$fn" = branch ]; then [[ $tags != *"[libngleafqa.so]"* ]]; fi
        done
        tags=$(LC_ALL=C readelf -d a/libngbranchqa.so)
        [[ $tags == *"(NEEDED)"*"[libngleafqa.so]"* ]]
        tags=$(LC_ALL=C readelf -d a/*.so b/*.so)
        [[ $tags != *"(SONAME)"* ]]
        # 运行时才按裸文件名加载，链接时没有该库的 DT_NEEDED。
        gcc -x c - -ldl -o lookup <<'C'
#include <dlfcn.h>
#include <stdio.h>
int main(int argc,char **argv) {
    void *h=dlopen(argc>1?argv[1]:"libngleafqa.so", RTLD_NOW|RTLD_LOCAL);
    if(!h) return 127;
    int (*f)(void)=dlsym(h,argc>1?"branch":"leaf");
    if(!f) return 1;
    printf("%d\n",f());
    return dlclose(h)!=0;
}
C
        expect_value() {
            local got
            got=$(LD_LIBRARY_PATH="$1" "./$2")
            [[ $got == "$3" ]] || { echo "FAIL $1 $2 expected=$3 got=$got"; return 1; }
        }
        for dirs in "$PWD/a" ./a ./a:./b; do
            expect_value "$dirs" leaf 41
            expect_value "$dirs" branch 42
            expect_value "$dirs" lookup 41
        done
        expect_value ./b:./a leaf 83
        expect_value ./b:./a branch 86
        expect_value ./b:./a lookup 83
        # 不显式声明当前目录就不能找到当前目录的同名文件。
        (cd a; unset LD_LIBRARY_PATH; rc=0; ../lookup || rc=$?; test "$rc" = 127)
        # 只接受启动阶段的拒绝或缺库，崩溃、运行后失败均不能冒充通过。
        unavailable() {
            local rc=0
            LD_LIBRARY_PATH=./a "./$1" 2>/dev/null || rc=$?
            [[ $rc == 126 || $rc == 127 ]] || { echo "FAIL $1 $2 rc=$rc"; return 1; }
        }
        mv a/libngleafqa.so a/old.so
        unavailable leaf renamed
        unavailable branch renamed
        mv a/old.so a/libngleafqa.so
        expect_value ./a branch 42
        chmod 000 a/libngleafqa.so
        unavailable leaf unreadable
        unavailable lookup unreadable
        unavailable branch unreadable
        chmod 600 a/libngleafqa.so
        expect_value ./a branch 42
        chmod 600 a
        unavailable branch unsearchable
        chmod 700 a
        expect_value ./a branch 42
        # 插件以相对路径显式打开，二级库只有名称且插件没有 RUNPATH。
        # 分别测试二级库无 SONAME 和有 SONAME 的情况。
        for dirs in ./a "$PWD/a"; do
            test "$(LD_LIBRARY_PATH="$dirs" ./lookup ./a/libngbranchqa.so)" = 42
        done
        echo 'int leaf(void){return 41;}' |
            gcc -x c - -shared -fPIC -Wl,-soname,libngleafqa.so -o a/libngleafqa.so
        for dirs in ./a "$PWD/a"; do
            test "$(LD_LIBRARY_PATH="$dirs" ./lookup ./a/libngbranchqa.so)" = 42
        done
    )
    echo "PASS managed no-SONAME direct, transitive, isolation and permissions"
    # 用发行版的 unzip 核对旧时间接口，而非只验证创建成功。
    python3 -c 'import zipfile; zipfile.ZipFile("time.zip","w").writestr(zipfile.ZipInfo("unzip.txt",(2021,2,3,4,5,6)),b"ok")'
    TZ=UTC unzip -oq time.zip
    test "$(TZ=UTC date -r unzip.txt +%FT%T)" = 2021-02-03T04:05:06
}
check_cpp() {
    g++ --version | head -n 1
    cat > check.cpp <<'EOF'
#include <fstream>
#include <iostream>
int main(){std::ifstream file("输入.txt");std::cout << file.rdbuf();}
EOF
    g++ -std=c++17 -Wall -Werror check.cpp -o test-cpp
    result=$(./test-cpp)
    test "$result" = 中文测试
}
check_python() {
    python3 --version
    python3 - <<'PY'
import errno,os,tempfile
with tempfile.TemporaryDirectory() as directory:
    fd=os.open(directory,os.O_DIRECTORY)
    try:
        os.mkdir(directory+'/路径/')
        os.mkdir('路径/sub///',dir_fd=fd)
        for name, expected in [('路径/',errno.EEXIST),('missing/sub/',errno.ENOENT),('/',errno.EEXIST)]:
            try: os.mkdir(name,dir_fd=fd)
            except OSError as e: assert e.errno==expected, e
            else: raise AssertionError(name)
    finally: os.close(fd)

# 两个进程共享同一客体数据库。读者在写事务提交前只能看到旧值，
# 提交后由独立连接导出 CSV，再检查回读和异常回滚。
import csv, sqlite3, subprocess, sys
# 每轮使用独立目录，避免读到旧表或覆盖之前留下的结果。
with tempfile.TemporaryDirectory(dir=".") as directory:
    db = os.path.join(directory, '订单.db')
    conn = sqlite3.connect(db)
    assert conn.execute("pragma journal_mode=wal").fetchone()[0] == "wal"
    conn.execute("create table orders(id integer primary key, city text, cents integer)")
    with conn:
        conn.executemany("insert into orders values(?,?,?)", [(1,'杭州',12650),(2,'西安',18000)])
    conn.execute("update orders set cents=cents+2000 where id=2")
    def total():
        return int(subprocess.check_output([sys.executable, '-c',
            'import sqlite3,sys; print(sqlite3.connect(sys.argv[1]).execute("select sum(cents) from orders").fetchone()[0])',db]))
    assert total() == 30650
    conn.commit()
    assert total() == 32650
    conn.execute("delete from orders")
    conn.rollback()
    conn.close()
    with sqlite3.connect(db) as readback, open(os.path.join(directory,"报表.csv"),"w",newline="",encoding="utf-8") as out:
        assert readback.execute("pragma integrity_check").fetchone() == ("ok",)
        csv.writer(out).writerows(readback.execute("select city,cents from orders order by id"))
    readback.close()
    with open(os.path.join(directory,"报表.csv"),newline="",encoding="utf-8") as inp:
        assert list(csv.reader(inp)) == [["杭州","12650"],["西安","20000"]]
    print("PASS SQLite",sqlite3.sqlite_version,"WAL / isolation / commit / rollback / CSV")
PY
    python3 -c 'import pathlib,subprocess; assert pathlib.Path("输入.txt").read_text() == "中文测试"; assert subprocess.check_output(["id","-un"],text=True).strip()=="ngdev"'
}
check_node() {
    node --version
    node -e 'const fs=require("fs"); if (fs.readFileSync("输入.txt","utf8")!=="中文测试")process.exit(1);require("child_process").execFileSync("true");setTimeout(()=>console.log("timer ok"),20);'
}
check_java() {
    java -version
    printf '%s\n' 'import java.nio.file.*; class Hello { public static void main(String[] args) throws Exception {System.out.print(Files.readString(Path.of("输入.txt")));}}' > Hello.java
    javac -encoding UTF-8 Hello.java
    result=$(java Hello)
    test "$result" = 中文测试
    # 发行版 JDK 和随 IDE 解包的 JBR 均须能运行辅助程序，并能接收管道输出。
    cat > Child.java <<'JAVA'
import java.nio.charset.StandardCharsets;
class Child {
    public static void main(String[] args) throws Exception {
        var p = new ProcessBuilder("/usr/bin/cat", "输入.txt").start();
        var data = p.getInputStream().readAllBytes();
        if (p.waitFor() != 0 || !new String(data, StandardCharsets.UTF_8).strip().equals("中文测试"))
            throw new IllegalStateException("子进程未能读回中文");
        System.out.println("PASS Java ProcessBuilder");
    }
}
JAVA
    javac --release 17 -encoding UTF-8 Child.java
    java Child
    if [ -x "$HOME/idea/jbr/bin/java" ]; then
        "$HOME/idea/jbr/bin/java" Child
        echo "PASS managed JBR helper"
    fi
}
check_rust() {
    rustc --version
    cargo --version
    mkdir -p src
    printf '%s\n' '[package]' 'name="ngtrial"' 'version="0.1.0"' 'edition="2021"' > Cargo.toml
    printf '%s\n' 'fn main(){print!("{}",std::fs::read_to_string("输入.txt").unwrap());}' > src/main.rs
    result=$(cargo run --offline --quiet)
    test "$result" = 中文测试
}
check_go() {
    go version
    cat > hello.go <<'EOF'
package main
import("fmt";"os")
func main(){b,err:=os.ReadFile("输入.txt");if err!=nil{panic(err)};fmt.Print(string(b))}
EOF
    go build -o test-go hello.go
    result=$(./test-go)
    test "$result" = 中文测试
}
failed=0
for name in c cpp python node java rust go; do
    case "$1" in
        all|verify) ;;
        base) case "$name" in c|cpp|python) ;; *) continue;; esac ;;
        *) [ "$1" = "$name" ] || continue ;;
    esac
    echo "TEST $name"
    set +e
    (set -e; "check_$name")
    rc=$?
    set -e
    if [ "$rc" = 0 ]; then echo "PASS $name"; else echo "FAIL $name $rc"; failed=1; fi
done
exit "$failed"
