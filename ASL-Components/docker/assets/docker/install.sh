#!/usr/bin/env bash
# 由 NG 以当前空间管理员身份执行。只发布预先校验过的文件，不执行 deb 维护脚本，
# 不启动服务，不触碰 /var/lib/asl-docker、用户镜像和卷。
set -eu
umask 022
export PATH=/usr/bin:/bin:/usr/sbin:/sbin
fail() { echo "ASL-INSTALL-$1"; exit 1; }
[ "$(id -u)" = 0 ] || fail USER
for tool in tar sha256sum mktemp mv; do command -v "$tool" >/dev/null || fail TOOLS; done
for socket in /run/docker.sock /var/run/docker.sock /run/asl-docker/daemon.sock; do
    [ ! -S "$socket" ] || fail BUSY
done
cd /usr
for path in local local/bin local/lib local/lib/docker local/lib/docker/cli-plugins local/libexec local/libexec/ng-upstream; do
    [ ! -L "$path" ] || fail CONFLICT
    # 只设置本轮新建目录的权限。已有目录的属主和访问策略由用户管理。
    if [ ! -d "$path" ]; then mkdir -m 755 "$path"; fi
done
cd local
stage=$(mktemp -d .asl-docker.XXXXXXXX)
trap 'rm -rf -- "$stage"' EXIT
tar -xf - --no-same-owner -C "$stage" || fail EXTRACT
(
    cd "$stage"
    sha256sum -c --status SHA256SUMS
) || fail EXTRACT

# 与独立验收 ui-install 使用相同入口。Compose 和 CLI 共用 NG 适配程序，
# 上游原件只存入 libexec。所有目标先检查再发布，不替换其他来源的文件。
files=(docker dockerd docker-proxy ctr containerd containerd-shim-runc-v2 runc docker-compose docker-buildx ng-network ng-oci ng-compose)
target() {
    case "$1" in
        docker|docker-compose) echo "libexec/ng-upstream/$1" ;;
        docker-buildx) echo "lib/docker/cli-plugins/$1" ;;
        ng-compose) echo lib/docker/cli-plugins/docker-compose ;;
        *) echo "bin/$1" ;;
    esac
}
compatible() {
    [ ! -L "$2" ] || fail CONFLICT
    if [ -e "$2" ]; then
        [ -f "$2" ] && [ -x "$2" ] || fail CONFLICT
        # 精简镜像未必提供 diffutils，复用校验下载包时同样的 SHA-256 比较。
        expected=$(sha256sum "$1")
        actual=$(sha256sum "$2")
        [ "${expected%% *}" = "${actual%% *}" ] || fail CONFLICT
    fi
}
for file in "${files[@]}"; do
    [ -f "$stage/$file" ] && [ ! -L "$stage/$file" ] || fail EXTRACT
    dst=$(target "$file")
    compatible "$stage/$file" "$dst"
    # 不覆盖发行版包管理器安装的 Docker 或已有的备选实现。
    case "$file" in
        docker|dockerd|containerd)
            if command -v "$file" >/dev/null && [ ! -e "$dst" ]; then fail CONFLICT; fi ;;
    esac
done
compatible "$stage/ng-compose" bin/docker
publish() {
    # 失败后再次运行从已核对的文件继续。先安装依赖，最后发布可见的 docker 入口。
    if [ ! -e "$2" ]; then
        mv -nT "$1" "$2"
        # 临时目录是 0700，跨目录发布后在最终路径设置 NG 的客体模式。
        # mv -n 遇到并发创建不会移走源文件，不能修改非本次发布文件的权限。
        if [ ! -e "$1" ]; then chmod 755 "$2"; fi
    fi
    if [ -e "$1" ]; then compatible "$1" "$2"; fi
    [ -x "$2" ] || fail EXTRACT
}
cp "$stage/ng-compose" "$stage/cli"
for file in "${files[@]}"; do publish "$stage/$file" "$(target "$file")"; done
publish "$stage/cli" bin/docker
echo ASL-INSTALL-OK
