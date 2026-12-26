# ASL2

首页使用 Kotlin、Miuix Compose，包含看板、终端、应用和 Docker。设置单独进入。普通入口跟随选中的 Linux 空间，后台服务的归属保持不变。见[多空间规则](../ASL-Runtime-NG/docs/ASL首页和多空间交互.md)及[Docker 组件安装和复验](../ASL-Components/docker/README.md)。

## 组件与发布

正式环境只装已通过验收的最新驱动和 NG。先按[构建说明](../ASL-Runtime-NG/runtime/inode/默认后端验收.md)将两种 ABI 放入 `ASL-Runtime-NG/runtime/inode/jniLibs/arm64-v8a`。G2 组件由 `stage_components.py` 校验并放入 `.stage/assets/asl-components`。仅使用已经验收的归档。候选通过独立包真机回归后，更新 `app/build.gradle` 的组件摘要。Release 构建执行 `verifyReleaseComponents`。镜像、离线构建材料和 APK 保存在本机，不随源码提交。

## 初始构建

Run `python ASL2/stage.py` from the workspace root to stage the fixed Ubuntu 26.04 ARM64 rootfs and archived ASL nativeguest binaries. Build from the ASL2 directory with `gradlew.bat --offline :app:assembleDebug` using the archived Gradle 9.9.4 setup or an existing compatible installation. See ../ASL-Runtime-NG/runtime/README.md for scope and benchmark data.

The test app package is dev.asl.ng.phase1. The app imports its bundled image into private app storage. Opening the terminal starts an interactive Bash session. Run exit to return to the home screen.

For fusion acceptance builds, run [the compositor build script](../ASL-Drivers/g2/build-wayland-qa.ps1) from the repository root after staging the assets. It rebuilds and stages the compositor with the current G2 and X11 window patches. Then build the separate `dev.asl.ng.acceptance` APK.

融合主题和 GTK 3 模块由 ASL2 打包，源码、CSS 和 ARM64 模块在 [fusion-appearance](fusion-appearance)。在装有 GTK 3 开发包的 Ubuntu ARM64 环境中执行 `sh fusion-appearance/build.sh` 可重建模块。窗口控件及 KDE 桌面入口由 ASL2 管理，NG 提供客体及图形会话接口。

共享 G2/Mesa 归档由 [驱动打包脚本](../ASL-Drivers/g2/package-component.sh)生成。在执行 `stage.py` 前设置 `ASL_G2_ARCHIVE` 指向该 TAR 或 gzip TAR。默认读取 `.stage/g2-mesa-component.tar.gz`。预处理会将 G2/Mesa 和 XWayland 的归档及校验值放入 APK 资产目录。
