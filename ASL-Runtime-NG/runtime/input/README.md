# NG 输入组件

Ubuntu 26.04 ARM64 的输入层包含旧 ASL 的 IBus 引擎、X11 剪贴板桥、字体及客体依赖。ASL2 通过 Android 剪贴板与输入连接对接，Wayland 使用 NG 合成器现有协议。

Ubuntu 初始化安装 `ubuntu26-x11-input.bundle`，现有空间在第一次启动 X11 时补齐缺失文件。和已有 X11 安装层一样，预置文件随镜像覆盖层交付，APT 不会把它们标记为已安装的软件包。

从 Ubuntu Ports 的 `https://ports.ubuntu.com/ubuntu-ports/` 下载 [固定包清单](ubuntu26-input-packages.json) 的文件到同一目录。用 Python 3.14 重建并执行 SHA-256 校验。

```text
python pack-input-bundle.py <deb目录> assets/ubuntu26-x11-input.bundle
```

[玄戒真机验收](../../docs/开发进度.md#融合应用双向剪贴板与中文输入)

## Debian 与 Fedora 剪贴板短回归

在独立验收包的两个已有 NG 空间，准备 `/tmp/ng-clipboard-qa`。加入 `clipboard-regression.sh` 并命名为 `roundtrip.sh`，另放同架构的 `vkcube`、`wl-copy` 和 `wl-paste`。此次使用 Ubuntu ARM64 的 wl-clipboard 2.2.1 包，SHA-256 为 `342d02741b22f631e49fe47069e552460174a67d6cb709a9b6d7cf8f07f151fc`。随后从主 Activity 冷启动传入 `--es qaClipboardDistro debian` 或 `fedora`。检查 `NGFusion` 的 Android 到 Linux 通过记录和 `NGClipboardQA` 的 Linux 到 Android 通过记录。入口仅在 `dev.asl.ng.acceptance` 启用。测试文件在验收结束后清理。

### XWayland 客户端短回归

XWayland 与输入桥在已验收的 Ubuntu 测试空间运行。使用同一个 ARM64 XTerm 和 `xdpyinfo` 验收客户端，分别通过 Debian 和 Fedora 自己的 NG 加载器启动，并连接同一共享 XWayland 服务。临时客户端目录提供匹配库、字体和 Xlib UTF-8 locale 数据；Fedora 子进程保留自己的库路径。启动验收主 Activity 时传入 `qaClipboardDistro`、`qaClipboardX11=true` 与 `qaServerSpace`。用 [XTerm 验收脚本](xterm-clipboard-regression.sh)捕获 Shift+Insert 粘贴结果，再整行选中脚本显示的中文反向测试文本。DPI 回归另加 `qaDisplayOnly=true`，通过 `xdpyinfo` 核对实际 DPI。
