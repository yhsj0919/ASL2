# ASL2

首页使用 Kotlin、Miuix Compose，包含看板、终端、应用和 Docker。设置单独进入。普通入口跟随选中的 Linux 空间，后台服务的归属保持不变。见[多空间规则](../ASL-Runtime-NG/docs/ASL首页和多空间交互.md)及[Docker 组件安装和复验](../ASL-Components/docker/README.md)。

## 设置与桌面验收

- 独立包已点验空间三项菜单、切换空间、备份与恢复、Mousepad 长按菜单、界面缩放、分辨率和按应用渲染下拉。主页使用 Miuix Scaffold 承载下拉菜单。输入和破坏性确认继续使用对话框。传感器清单真机枚举 71 项。

- 玄戒 M367FC，独立包 Ubuntu 51。KDE 用 paplay 播放测试音，音量减、静音、取消静音、音量加使安卓媒体音量从 41 变为 31、0、31、41。pactl 采样左右声道均为 100%，未静音。
- 授予独立包所有文件访问后，普通用户终端从 /mnt/android/Download 读出安卓写入的 android726，追加 linux726 后由安卓读回。已删除测试文件并撤权。此授权由安卓按应用管理，所有空间共享。
- 设备互通中的麦克风和传感器按空间保存，切到后台时释放采集。传感器清单由安卓提供，客体采样目前只接加速度计终端。软件 TPM 由 Ubuntu 按需安装，已看到 swtpm 和两个 Unix 套接字，尚需完整命令回归。
- 图形后端默认 G2。Manet ICD 使用本地 NG 归档中 ASL/app/src/main/assets/runtime/gpu/libvulkan_manet.so，构建时校验 9637f430 开头的 SHA-256。实际检查 KWin 映射包含 libvulkan_manet.so 和共享 Mesa。G2 使用原版浏览器的硬件光栅化和合成，未关闭沙箱。Chrome 的渐变页面仍有斜向色块，发布前需通过驱动回归。KDE 和融合入口均已验证玄戒 3840×2160 H.264 解码。
- KDE 修复重装缺失的翻译包，固定版 kwin-data 取自内置包。Ubuntu 51 已补齐窗口装饰和窗口规则的中文目录。Konsole 已验普通用户、家目录、提示符。KWin 仅配置嵌套输出 WL-0 的缩放，玄戒自动模式实测 2.5，不再叠加 Qt、GTK 全局倍率。
- 融合窗口铺满可用区域。返回键和 F11 交给焦点应用。设置的「窗口」组可控制安卓状态栏和自动补充的右上角按钮，按应用设置与渲染方式分别进入独立页面。全局默认给使用系统装饰的窗口补按钮，单项可跟随、显示或隐藏。KDE 继续使用自己的窗口装饰。
- 设置包含通知、媒体控制、托盘提醒、设备清单、宿主开发调试、默认应用和 Ubuntu 软件源管理。文件选择器导入的是普通用户目录中的副本。直接修改共享文件仍应使用已授权的共享目录。普通文件导入不会申请所有文件访问。
- 仍需验证实体摄像头、外接 USB、悬浮托盘及扩展场景。当前托盘支持 StatusNotifierItem，摄像头面向 PipeWire。Java 编辑区兼容、沙箱配置及更新检查尚未完整迁移。Debian 和 Fedora 尚不能使用 Ubuntu 的备份格式。

## 组件与发布

正式环境只装已通过验收的最新驱动和 NG。先按[构建说明](../ASL-Runtime-NG/runtime/inode/默认后端验收.md)将两种 ABI 放入 `ASL-Runtime-NG/runtime/inode/jniLibs/arm64-v8a`。G2 组件由 `stage_components.py` 校验并放入 `.stage/assets/asl-components`。仅使用已经验收的归档。候选通过独立包真机回归后，更新 `app/build.gradle` 的组件摘要。Release 构建执行 `verifyReleaseComponents`。镜像、离线构建材料和 APK 保存在本机，不随源码提交。

## 初始构建

Run `python ASL2/stage.py` from the workspace root to stage the fixed Ubuntu 26.04 ARM64 rootfs and archived ASL nativeguest binaries. Build from the ASL2 directory with `gradlew.bat --offline :app:assembleDebug` using the archived Gradle 9.9.4 setup or an existing compatible installation. See ../ASL-Runtime-NG/runtime/README.md for scope and benchmark data.

The test app package is dev.asl.ng.phase1. The app imports its bundled image into private app storage. Opening the terminal starts an interactive Bash session. Run exit to return to the home screen.

For fusion acceptance builds, run [the compositor build script](../ASL-Drivers/g2/build-wayland-qa.ps1) from the repository root after staging the assets. It rebuilds and stages the compositor with the current G2 and X11 window patches. Then build the separate `dev.asl.ng.acceptance` APK.

融合主题和 GTK 3 模块由 ASL2 打包，源码、CSS 和 ARM64 模块在 [fusion-appearance](fusion-appearance)。在装有 GTK 3 开发包的 Ubuntu ARM64 环境中执行 `sh fusion-appearance/build.sh` 可重建模块。窗口控件及 KDE 桌面入口由 ASL2 管理，NG 提供客体及图形会话接口。

共享 G2/Mesa 归档由 [驱动打包脚本](../ASL-Drivers/g2/package-component.sh)生成。在执行 `stage.py` 前设置 `ASL_G2_ARCHIVE` 指向该 TAR 或 gzip TAR。默认读取 `.stage/g2-mesa-component.tar.gz`。预处理会将 G2/Mesa 和 XWayland 的归档及校验值放入 APK 资产目录。
