#!/bin/bash
# 原版 tar 包只装在验收用户家目录。无头检查与首次启动、交互编辑分开记录。
set -euo pipefail
test "$PWD" = "$HOME" && test "$(id -un)" = ngdev && test "$(id -u)" -ne 0
case "$1" in
    navicat)
        mkdir -p navicat
        cd navicat
        cp /tmp/navicat.AppImage ./navicat.AppImage
        chmod u+x ./navicat.AppImage
        # 免 root 环境使用 AppImage 自带的解包入口，不修改二进制或许可状态。
        timeout 150 ./navicat.AppImage --appimage-extract > files.txt
        test -x squashfs-root/AppRun
        echo "PASS AppImage extraction"
        exit 0 ;;
    vscode) file=/tmp/vscode-1.151.1-linux-arm64.tar.gz ;;
    idea) file=/tmp/idea-2026.3.2-aarch64.tar.gz ;;
    *) exit 2 ;;
esac
mkdir -p "$1"
tar -xzf "$file" --strip-components=1 -C "$1"
if test "$1" = vscode; then
    test -x vscode/code
    timeout 45 vscode/bin/code --version
    timeout 45 vscode/bin/code --list-extensions
    echo 'PASS VS Code CLI'
else
    test -x idea/bin/idea.sh
    timeout 30 idea/jbr/bin/java -version
    printf '%s\n' 'class Project {public static void main(String[] args) {System.out.println("中文工程");}}' > Project.java
    # 系统 JDK 可比 IDE 自带的运行时更新。用两端共同支持的 class 格式。
    javac --release 17 Project.java
    test "$(timeout 30 idea/jbr/bin/java Project)" = 中文工程
    echo 'PASS IDEA JBR application'
fi
