# KDE 桌面兼容包

此目录按组件保存旧 ASL 验证过的 ARM64 DEB，由 ASL2 的可选 KDE 安装入口一次交给 APT。Plasma、系统设置等其余软件包由 Ubuntu 26.04 ARM64 官方仓库解析。组件版本为 KWin 6.6.7、Mesa 26.3.2、PipeWire 1.6.12，沿用归档的 ASL 构建。KWin 的 GBM 版本依赖由同一套 Mesa 包满足。

构建输入和补丁见 [KWin 和 Mesa 归档](../../ASL-Runtime-NG/archive/inputs)及[旧 ASL PipeWire 构建](../../ASL-Runtime-NG/archive/ASL/dependencies/runtime/pipewire)。
