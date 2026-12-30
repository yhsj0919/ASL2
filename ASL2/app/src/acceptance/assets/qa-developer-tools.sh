#!/bin/bash
# 仅在独立验收空间的普通用户中运行。使用 npm 官方 Linux ARM64 可选包，
# 不运行安装钩子。版本和摘要一起更新，不能跟随 latest 静默换包。
set -euo pipefail
umask 077
test "$(id -u)" != 0
test "$(uname -m)" = aarch64
test "$PWD" = "$HOME"
test "$#" = 1
tool=$1
case "$tool" in
    claude)
        version=2.1.358
        package=@anthropic-ai/claude-code-linux-arm64
        archive=claude-code-linux-arm64-$version.tgz
        member=package/claude
        digest=481284aeba50821b2ba3dbd10a9e94e348f85ccc3133b9b8b50ac80123693844
        binary=8e28298e689f84b8fbe66f09ecf9acade601a50383a2bf4631bb33dd1c21c401
        ;;
    codex)
        version=0.180.0
        package=@openai/codex
        archive=codex-$version-linux-arm64.tgz
        member=package/vendor/aarch64-unknown-linux-musl/bin/codex
        digest=c023b0091a4ecbd300f3dccdda38c65b325149569afd3b23878a151ee6372c12
        binary=d18547f82cd1c96d6610efd397cf313a64da3803bc2ee037fe20002ff65d624e
        ;;
    *) exit 64 ;;
esac
work=$(mktemp -d "$HOME/qa-cli.XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
cd "$work"
mkdir home tmp home/codex home/claude
echo "TEST $tool $version"
# 可以从宿主预放包以隔离网络波动，下载和预放两条路径使用同一份校验。
source=/tmp/$archive
if [ ! -e "$source" ]; then
    source=$work/$archive
    env -i HOME="$work/home" PATH=/usr/bin:/bin timeout 240 python3 -I - \
        "https://registry.npmjs.org/$package/-/$archive" "$source" <<'PY'
import shutil, sys, urllib.request
url, path = sys.argv[1:]
with urllib.request.urlopen(url, timeout=45) as response, open(path, 'xb') as out:
    if response.url != url:
        raise ValueError("npm registry URL changed")
    shutil.copyfileobj(response, out, 65536)
PY
fi
test -f "$source" && test ! -L "$source" || exit 1
printf '%s  %s\n' "$digest" "$source" | sha256sum --check --strict
# 只取指定的入口程序，避免解压其他二进制和语音组件。解包后再次校验实际执行的文件。
tar -xOzf "$source" "$member" > "$tool"
printf '%s  %s\n' "$binary" "$tool" | sha256sum --check --strict
chmod 700 "$tool"
run() {
    # 每个进程仅继承白名单环境，stdin 关闭，不使用已有配置、授权或账号。
    env -i HOME="$work/home" TMPDIR="$work/tmp" PATH=/usr/bin:/bin \
        LANG=C.UTF-8 CI=1 TERM=dumb NO_COLOR=1 CODEX_HOME="$work/home/codex" \
        CLAUDE_CONFIG_DIR="$work/home/claude" CLAUDE_CODE_SIMPLE=1 \
        CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1 DISABLE_AUTOUPDATER=1 \
        DISABLE_TELEMETRY=1 DISABLE_ERROR_REPORTING=1 \
        timeout -k 5s 45s "$work/$tool" "$@" </dev/null
}
run --version > version.txt
cat version.txt
grep -Fq "$version" version.txt
run --help > help.txt
grep -q -- '--version' help.txt
echo "PASS $tool version and help"
case "$tool" in
    claude)
        # 只验证本地清单格式，既不加载插件也不向模型发送请求。
        mkdir -p demo/.claude-plugin
        printf '%s\n' '{"name":"ng-example","version":"1.0.0","description":"中文离线验收","author":{"name":"NG QA"}}' > demo/.claude-plugin/plugin.json
        # 必须按目录成功。失败时保留首次退出码，分别检查普通客体程序和打包运行时
        # 对相对路径、客体绝对路径及单文件的识别，区分清单语法与目录查找问题。
        if run plugin validate ./demo; then
            :
        else
            failure=$?
            python3 -I - <<'PY' || echo "CHECK guest Python failed $?"
import json, os, stat
manifest = "demo/.claude-plugin/plugin.json"
for path in ("demo", "demo/.claude-plugin", manifest):
    item = os.lstat(path)
    print("CHECK", path, stat.filemode(item.st_mode),
          "guest-realpath", os.path.realpath(path) == os.environ["PWD"] + "/" + path)
with os.fdopen(os.open(manifest, os.O_RDONLY | os.O_NOFOLLOW), encoding="utf-8") as source:
    assert json.load(source)["name"] == "ng-example"
print("CHECK plugin.json nofollow read ok")
PY
            for target in "$work/demo" "$work/demo/.claude-plugin/plugin.json"; do
                if run plugin validate "$target"; then
                    echo "CHECK guest absolute validate $target ok"
                else
                    echo "CHECK guest absolute validate $target failed $?"
                fi
            done
            exit "$failure"
        fi
        echo "PASS claude plugin validate"
        ;;
    codex)
        # 检查实际生成的补全定义与 Bash 语法，不执行生成的脚本。
        run completion bash > completion.bash
        grep -q 'codex' completion.bash
        bash --noprofile --norc -n completion.bash
        echo "PASS codex completion bash"
        ;;
esac
