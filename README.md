# ASL2

在安卓平板上使用原生 Linux 空间。应用侧管理空间、选择组件和申请授权，运行时使用 Android 内核执行 ARM64 客体程序。当前以玄戒设备上的 Ubuntu 26.04 为主，Debian 13、Fedora 43 用于兼容回归。

| 目录 | 职责 |
| --- | --- |
| [ASL2](ASL2/) | Kotlin、Compose 和 Miuix 界面，终端、融合窗口、可选桌面及验收入口 |
| [ASL-Runtime-NG](ASL-Runtime-NG/) | 路径、身份、进程、隔离、图形会话与设备接口 |
| [ASL-Drivers](ASL-Drivers/) | 独立的 G2、视频、音频和桌面组件、构建配方与测试 |

[开发计划](ASL-Runtime-NG/docs/完整开发计划.md) · [验收清单](ASL-Runtime-NG/docs/开发验收清单.md) · [开发进度](ASL-Runtime-NG/docs/开发进度.md) · [浏览器视频实测](ASL-Runtime-NG/docs/玄戒浏览器视频帧率.md)

## 构建材料

本仓库保存源码、构建脚本、配置、补丁及中文记录。离线归档、发行版镜像、编译器和预编译库、Gradle 包装器 JAR、应用安装包、样片、原始设备日志与截图保存在本地。文档中指向 `archive`、`.stage` 或构建输出的链接仅在配套工作区有效。仅克隆源码无法直接离线生成完整 APK。

- 开始构建前按[材料清单](ASL-Runtime-NG/docs/可复用资产清单.md)和[应用说明](ASL2/README.md)恢复外部依赖。使用本机 Gradle 或恢复对应版本的包装器。
- 调试包使用 `dev.asl.ng.acceptance`。在 `ASL2` 目录执行 `./gradlew --offline -PngApplicationId=dev.asl.ng.acceptance :app:assembleDebug`。Windows 使用 `gradlew.bat`。
- 设备操作前设置 `ANDROID_SERIAL`。真机验收只使用独立空间。浏览器保持原版并启用沙箱，按[视频组件说明](ASL-Drivers/video/README.md)核对实际解码器、图层呈现和缓冲归还。

## 版本管理

`main` 保持一套当前实现。需要对照的试验放在短期分支，完成验收后将有效改动合并到主线，同步进度，删除已合并的临时分支。历史版本通过提交记录查找。未合并的独有改动先核实再处理。
