# ASL2

## 融合窗口和软件包验收（2026-12-29）

- 在独立验收包的 Ubuntu 51 使用原始 ARM64 安装包验证同版本重装。工具依赖、失败回滚与覆盖范围见[包管理器回归](../ASL-Runtime-NG/runtime/inode/包管理器硬链接回归.md)。
- X11 启动阶段可能只有一个无父窗口的模态框。此时显示合成器场景，等独立窗口出现再交给窗口管理。主窗和分屏以各自面板的实际尺寸及渲染比例设置输出。1920×1080 仅用于输入坐标归一化，隐藏的 16×16 占位视图不参与分辨率计算。
- 玄戒原生 3408×2272，Android 密度 400，自动缩放对应 Xft 240 DPI。WPS 首个对话框的实际宽度由约 2325 像素恢复到 1310 像素，上下留白消失，正文可触摸滚动。四周黑色仍是弹窗背后的合成器背景。只验证了该首窗，未把登录或账号操作计为通过。
- X11 只有合成器启动场景时，IBus 窗口焦点及单击不再自动打开安卓键盘。手动菜单仍可唤起输入法。独立包从应用中心打开 WPS 文字，启动和两次点按协议正文后 mInputShown 均为 false。打开 XTerm 点按后为 true，输入 exit 后正常返回。此规则只处理还没有独立窗口的启动阶段，不识别所有 Qt 控件的编辑属性。

## 玄戒体验包镜像验证

- Rocky Linux 9 和 AlmaLinux 9 的 ARM64 镜像已下载、导入并创建普通用户。应用终端验证 UID 1000，`sudo -k id` 先拒绝错误密码，再接受正确密码并返回 UID 0。两个空间暂未接入桌面。
- RPM 安装的 sudo 可能是 04111。NG 通过托管 inode 保留客体权限。Rocky 使用手工分步验证，AlmaLinux 使用新版自动处理，确认普通用户不能读取 sudo 文件。尚未复测新版从空目录安装这两套系统的全过程。
- Alpine Linux 3.25.1 已在玄戒体验包下载、导入并创建普通用户。BusyBox、apk、文件读写和用户终端可用。独立包从干净镜像一次初始化通过，默认终端已验证 sudo 错密拒绝、正确密码执行与身份恢复，见 [NG 的 musl 兼容记录](../ASL-Runtime-NG/runtime/inode/musl兼容记录.md)。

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

1. 在有 X11 开发依赖的 ARM64 Ubuntu 构建环境执行 `bash ASL-Runtime-NG/runtime/x11/build-xwayland.sh ASL-Runtime-NG/runtime/x11/.stage`。脚本读取本地归档，校验源码并按顺序应用融合窗口补丁。异机构建时将 `ASL_XWAYLAND_BIN` 指向生成的 Xwayland 文件。
2. 从仓库根目录执行 `python ASL2/stage.py` 准备资产。已有完整资产时，也可单独运行 `python ASL-Runtime-NG/runtime/x11/stage.py ASL2/.stage/assets --xwayland-only`，再执行 `python ASL2/stage_components.py` 同步共享组件摘要。
3. 在 Windows 执行 [合成器构建脚本](../ASL-Drivers/g2/build-wayland-qa.ps1)。归档中的旧合成器不支持本版窗口标记和透明边缘。重新准备资产会保留已编译的合成器，更新合成器补丁后须重建。
4. 在 ASL2 目录运行 `gradlew.bat --offline "-PngApplicationId=dev.asl.ng.acceptance" :app:assembleDebug :app:verifyReleaseComponents` 构建独立验收包。Gradle 同时检查合成器 JNI 接口。运行环境的基准数据见 [NG 说明](../ASL-Runtime-NG/runtime/README.md)。

融合主题和 GTK 3 模块由 ASL2 打包，源码、CSS 和 ARM64 模块在 [fusion-appearance](fusion-appearance)。在装有 GTK 3 开发包的 Ubuntu ARM64 环境中执行 `sh fusion-appearance/build.sh` 可重建模块。窗口控件及 KDE 桌面入口由 ASL2 管理，NG 提供客体及图形会话接口。

共享 G2/Mesa 归档由 [驱动打包脚本](../ASL-Drivers/g2/package-component.sh)生成。在执行 `stage.py` 前设置 `ASL_G2_ARCHIVE` 指向该 TAR 或 gzip TAR。默认读取 `.stage/g2-mesa-component.tar.gz`。预处理会将 G2/Mesa 和 XWayland 的归档及校验值放入 APK 资产目录。

## 按需下载系统镜像

已接入与实验性可安装条目都使用 NG 固定的 ARM64 镜像摘要。仅预览条目从上游查询镜像层大小或根文件系统目录，失败时使用 [内置清单](app/src/main/assets/image-catalog.json)。大小不含初始化依赖。

玄戒独立体验包已从页面导入 Ubuntu 24.04（ubuntu24）和 Debian 12 slim（debian12）。两者各有独立根目录和默认用户，当前每个版本一个空间。均已验证普通用户家目录、sudo 错密拒绝、正确密码提权、返回原用户及 sudo apt update 退出码 0。Debian 12 首次因 NG 依赖 GLIBC_2.38 而无法启动 Bash，重建两个兼容库后从看板继续初始化通过。只验证了终端流程，未验证桌面和图形应用。

### 玄戒实验性镜像终端验收

独立体验包保留原有 Ubuntu 24.04 和 Debian 12，新增以下四个空间。四款均通过真机在线下载、摘要校验、解包、普通用户创建、终端登录、sudo 错密拒绝和正确密码执行 id。提权后终端仍为原普通用户，最终包分别重进并正常退出。测试不涵盖桌面、融合窗口、系统全面升级和正式包。

| 发行版 | 来源 | 普通用户 UID | 管理组 | 安装记录 |
| --- | --- | ---: | --- | --- |
| Arch Linux ARM | aarch64-latest.tar.gz | 1001 | wheel | 保留软件包签名检查，解决 OpenSSL 3 与 4 并存、挂载表读取。验收中手动结束过 pacman 使用的 GPG 代理，最终脚本改用独立子 shell 清理，尚未重新完整冷装验证该清理逻辑 |
| openSUSE Tumbleweed | opensuse/tumbleweed | 1000 | wheel | 使用创建用户的密码，保留厂商的 /usr/etc 配置 |
| Kali Linux Rolling | kalilinux/kali-rolling | 1000 | sudo | 通过 APT 安装 sudo |
| Void Linux glibc | void-aarch64-ROOTFS-20250202.tar.xz | 1000 | wheel | 从已校验的缓存重新导入后一次完成，已清理修复前的测试目录 |

NG 按压缩头识别 XZ 和 gzip。可信镜像中的特殊权限位保存在客体 inode 元数据中，用户备份恢复仍拒绝导入特权位。setmntent 通过客体路径打开挂载表。新建空间遇到指向缺失 proc 挂载表的链接时提供根挂载记录，并非完整的动态挂载表。安装详情显示下载或缓存校验的字节进度以及导入时已读取的条目数。

Arch 的 pacman 若报告缺少 Landlock，仅在初始化事务的临时配置中关闭文件系统沙箱，包签名验证仍保留。滚动发行版的仓库会更新，固定摘要不匹配时必须重新核对加载器和依赖，禁止跳过校验。

Ubuntu 24.04 与 Debian 12 的加载器和 libc 按镜像内文件摘要适配。APT 暂时排除 libc6 和 libc-bin 的升级，安全更新需与 NG 加载器验证同步。重新构建原生库后，打正式包前仍需完成原有发行版回归和 Release 摘要审核。

可用 Gradle 参数 `-PngImageCatalogUrl=https://example.org/image-catalog.json` 指定同格式的 HTTPS 清单。只更新实验性展示信息，无权替换已接入的镜像或开启安装。未配置或请求失败时直接查询上游。

新建空间时只下载所选的 Docker 官方 ARM64 镜像层，Ubuntu 26.04 约 39.2 MiB，Debian 13 约 28.9 MiB，Fedora 43 约 62.5 MiB。基础软件包另计。驱动、X11 和输入组件仍随包分发。

[GuestImages.java](../ASL-Runtime-NG/runtime/android/dev/asl/ng/runtime/GuestImages.java) 固定每层长度和 SHA-256。先访问 mirror.gcr.io，失败后尝试 Docker Hub。校验通过后才将临时文件移入应用缓存 ng-images。再次创建时重新校验缓存。清理缓存不影响已有空间启动。

下载的原始层保持原样。Ubuntu 之前在打包时执行的硬链接和绝对软链接转换改由 NG 在导入时执行。更新摘要前需复核层顺序、删除标记和加载器兼容性。

## APK 体积复盘与后续计划

移出三份系统镜像后，完整重打的独立体验包从约 326.8 MiB 降到 189.8 MiB（198,967,450 字节）。这是 Debug APK 文件大小，不含下载缓存和空间展开后的占用。首次增量打包仍保留大量空隙，后续比较应使用相同构建类型并完整重打。

目前驱动和组件可以跨空间共享，但构建时仍把两款驱动、Ubuntu 图形和输入依赖、可选桌面组件一起装入 APK。即使用户只开终端，也要先下载这些内容。下表按 APK 内条目的压缩大小统计。

| 组件 | 体积 | 主要内容 |
| --- | ---: | --- |
| G2 与 Mesa | 60.7 MiB | G2、Gallium、LLVM 和运行库 |
| Ubuntu X11 输入组件 | 48.2 MiB | 中文字体、GTK3、Python、IBus 和多语言表情词典 |
| KDE 配套包 | 19.2 MiB | KWin、Mesa 等桌面依赖 |
| Ubuntu X11 基础环境 | 15.9 MiB | XTerm、图形库及其依赖 |
| Manet | 8.5 MiB | 备用 Vulkan 驱动 |

以上五项合计约 152.5 MiB，占体验包约 80%。其中 G2 组件的名称容易让人高估驱动本身的大小。单独用 gzip 压缩时，G2 驱动约 7.9 MiB，LLVM 约 41.2 MiB，两者均已计入组件，不能再累加。检查 ELF 动态依赖可见，当前 `libgallium-26.3.2.so` 直接依赖 `libLLVM.so.21.1`，`libvulkan_g2.so` 没有直接依赖它。直接删库会影响 Gallium 加载。

### 后续优化（暂缓）

- [ ] 先建立 Release 完整打包基线，分别记录 APK、首次联网下载量和多空间实际磁盘占用。
- [ ] 评估驱动与 KDE 组件按需分发，保留完整性校验、跨空间复用和下载失败恢复。先验证 Android 对宿主原生库加载的限制。
- [ ] 核对各发行版可提供的 X11、字体和输入依赖，优先使用发行版软件包，验证中文输入、剪贴板和离线重进。
- [ ] 单独试编关闭 LLVM、保留 Zink 的 Mesa，评估 Softpipe 回退。对照现版验证 G2 Vulkan、OpenGL、KWin、浏览器及软件渲染的兼容性与性能，再决定是否替换。

## 正式包与第二批镜像

从 0.2（versionCode 2）起，只有 `dev.asl2` 的 Release 构建在桌面显示「ASL2 正式版」，文件选择器显示「用 ASL2 正式版 打开」。调试包和独立测试包仍显示「ASL2」。

正式构建执行 :app:assembleRelease，G2、NG hook、scoped 与 musl 模块按摘要校验。构建通过后在当前 Windows 账户运行 sign-release.ps1，生成 app/build/outputs/apk/release/ASL2-release.apk 并检查证书。私钥及 DPAPI 密码文件位于用户目录的 .android/asl2-release，仅本机签名，私钥及密码材料不得放入仓库。签名证书 SHA-256 为 e6d9ff1163f68ff7e8f385befa76d964af95902a7871e282833552b81640e14c。升级应保留相同证书并递增 versionCode。旧版同名包不能直接接管空间。

Chimera Linux、Gentoo、OpenWrt 已开放实验性导入，NixOS 目前仅预览。见 [真机结果与限制](../ASL-Runtime-NG/runtime/inode/musl兼容记录.md)。图标来源为 Chimera Linux 官网 assets/chimera-logo.png 及 Simple Icons 的 Gentoo、OpenWrt、NixOS 矢量图。

## 空间服务与自启动

NG 的 SpaceServices 以发行版和空间编号隔离服务组。ASL2 从看板启动 OpenWrt、进入终端、启动融合应用或 KDE 时请求加载对应服务。仅选中卡片不启动。已有服务按名称复用，终端退出不停止服务。停止空间按相反顺序回收。Android 结束应用进程也会回收服务。

- 系统级脚本放在 /etc/asl-autostart.d/，需 root 所有且父目录和文件不能允许组或其他人写入。
- 用户级脚本放在 ~/.config/asl/autostart.d/，按所选普通用户的 UID、GID 和附加组运行。root 管理终端只请求系统服务。不同 UID 的同名脚本独立。
- 仅加载可执行的普通 .sh 文件，按名称顺序由 /bin/sh 执行。使用前台模式，不自行 daemonize。进程退出后下次进入可重新启动。此机制不执行整套 systemd 或 OpenRC 启动流程。
- OpenWrt 使用独立的 LuCI 服务组。看板地址使用可信 Wi-Fi 的 HTTP 18080，另保留 HTTPS 18443。首次设置后沿用空间中的密码。
- 正式版 OpenWrt 24.10.5 实测系统脚本 UID 0、ngtrial 脚本 UID/GID 1000 和组 999，普通用户向系统目录写入被拒绝。退出终端后管理页仍可访问，停止空间后服务进程全部回收。玄戒独立验收包 Ubuntu 26.04、Debian 13、Fedora 43 已通过同名脚本、身份、终端退出及跨空间回收验证，详见 NG 三发行版回归记录。

### 看板与本地软件包

- 看板按同一行最高的空间卡片对齐底边、分隔线和底部操作。后台服务运行时，“停止空间”与终端、桌面操作同行。玄戒横屏独立包混排 Fedora、Debian 和运行中的 Ubuntu 时，首行三张卡片都在纵坐标 397 到 831，操作区在 691 到 811。坐标仅为测试记录，布局跟随内容和可用宽度变化。
- Ubuntu 26.04 基线 v9 将常见维护工具纳入基础包。hexdump、readelf、update-desktop-database 分别由 bsdextrautils、binutils 和 desktop-file-utils 提供。已有空间通过“安装本地 .deb”安装前，先在客体检查文件和执行权限。若有缺项，使用该空间的 APT 源安装对应的工具并复查，再提交本地包。用户明确选择同版本文件也会执行重装。已声明的依赖继续由 APT 求解。
- 工具清单不依赖第三方包名，也不从错误行推断要运行的命令或安装任意软件。终端直接运行 dpkg 仍遵循其自身的依赖处理流程。安装失败时页面优先显示缺失命令、权限或存储错误，可展开查看 dpkg 原始原因和末尾输出。[离线日志回归](qa/Test-PackageOutput.ps1)覆盖两种 shell、500 轮进度输出和客体路径还原。

### 融合窗口的软键盘与普通用户配置

- X11 的输入法焦点可能覆盖整个窗口。点按后由 NG 查询可编辑控件，无法判断时，在独立 XWayland 显示中读 XFixes 光标名称或无名称的插入光标轮廓。已判断为只读的控件不再使用光标推断。新手势、切换分屏或失焦会使过期回复失效。无明确输入目标时收起自动弹出的键盘，菜单仍能手动唤起。自绘控件没有可访问性信息且不改变光标时，可能仍需手动唤起。见[光标回归](../ASL-Runtime-NG/runtime/input/qa/test_cursor_hit.py)。
- 玄戒独立验收包 Ubuntu 51（Ubuntu 26.04）使用普通用户从应用中心三次打开 WPS 文字，首页可操作，登录页均显示。搜索、手机号、邮箱和 XTerm 点按能弹键盘，菜单、切换登录方式及关闭弹窗未误弹，点登录页空白处可收起。未输入账号或执行登录。实测内嵌网页进程加载自带 SwiftShader，未验收该页面的硬件加速。
- 原有 Office.conf 属于 root，经用户允许，单独备份并核对内容后只修正这一个文件的属主和属组。用户已自行确认的许可状态在重开后保留，图标视图也能跨重启保留，测试后已切回列表视图。没有在应用或 NG 中写入许可选项。底层修改见 [NG 回归记录](../ASL-Runtime-NG/runtime/inode/三发行版回归.md)。

### 玄戒 Ubuntu 51 的文档编辑与渲染回归

- 独立验收包，普通用户，应用中心启动原版 WPS 文字。修复前在「新建文档」按 Ctrl+N 或打开本地测试 RTF 会报错，退出错误窗口时曾出现主线程持续占满单核。采样落在 libksolite 的退出清理路径。NG 修复了普通用户发布本地套接字时 chmod 失败、改名丢属主的问题，详见 [套接字验收](../ASL-Runtime-NG/runtime/inode/三发行版回归.md)。没有修改 WPS。
- 修复后可启动独立文字编辑进程，完成输入、撤销、关闭、返回首页、退出重开。登录页能显示，未登录。最终包保留「新建文档」和「文字文稿1」两个标签，按 /proc/PID/task/PID/stat 的用户态和内核态时钟计数，每 5 秒读取一次，30.386 秒内主线程只增加 5 个时钟单位（100 Hz），合计 50 毫秒，约占单核 0.16%。关闭两页后重开，从顶部「＋」旁的下拉菜单选择「文字」能再次创建空白文档。
- 玄戒 Ubuntu 51 独立验收包，WPS ARM64 `12.1.2.30327.AK.preread.sw` 未登录。冷启动及重复打开均复现首页「新建 → 文字」转圈，首页「新建 → 表格」也复现。顶部「＋」右侧下拉菜单选择「文字」或「表格」都能直接打开空白编辑器。文字模板页转圈时按 Ctrl+N 也能进入空白文稿。
- 新建插件已加载，普通用户可读 `knewdocs/res/enterprise/index.html`，页面声明的三个本地资源完整性校验通过。冷启动期间监听插件文件，设置页读取了 `kweboptioncenter` 的两份 HTML，新建页读到标签栏配置，未观察到上述新建 HTML 的打开事件。手动只读同一 HTML 可收到事件。文件调用跟踪也未捕获该模板路径的权限错误。尚未确认页面导航停滞的原因，本轮没有更改 WPS、清空缓存或放宽 NG 权限。
- [渲染默认值回归](../ASL-Runtime-NG/runtime/android/qa/RenderDefaultsTest.java) 21 项通过。普通应用默认 EGL 实测 Zink 和 Mali-G2，子进程显式选择软件 GL 时实测 llvmpipe。Vulkan 分别指定两种 ICD 变量均能切换到软件驱动，下一次默认启动仍为 Mali-G2。WPS 内嵌网页加载了自带的 SwiftShader，未判定它是主动指定还是自动回退。这里未测试运行中修改 GL 环境变量后的同进程切换。

### 融合应用的 X11 文件对话框

- NG 已上报对话框标记。ASL2 在 [X11Pane](app/src/main/kotlin/dev/asl/ng/X11Pane.kt) 中只让普通窗口参与平铺。独立的对话框在本侧应用区域居中，空间不足时按首次显示尺寸等比缩小。输入交给最上层对话框，关闭后恢复之前的主窗选择。
- 玄戒独立验收包 Ubuntu 51 从 WPS 文字执行两次「文件 → 打开」。修复前文稿被压到 1724 × 2272，修复后文稿保持 3408 × 2272，文件框为 2272 × 1514，左上角位于 (568, 379)。点击背景未触发底层菜单，文件名框能唤起安卓键盘，取消后无需再点文稿即可输入。「保存」弹窗居中，点右上角关闭只关闭弹窗。测试文稿未保存。
- [纯 Kotlin 回归](qa/X11PaneCheck.kt) 覆盖双主窗、嵌套对话框、分屏两侧焦点、窄窗缩放及恢复。此次真机验证使用单应用全屏。

### X11 模态窗口、窗口装饰和透明边缘

- XWayland 现在识别首次映射时的 EWMH 模态标记。窗口类型和是否请求服务端装饰分开报告。没有可见父窗的弹窗可以在同一 XWayland 会话的主窗口上方独立显示，避免丢到隐藏的场景里。按应用强制显示按钮的设置仍然优先。共享组件更新和回退由 NG 管理。
- 独立弹窗过去按内容尺寸分配输出，裁掉了合成器原有着色器在窗口外的投影。现为这类输出每侧留 48 个缓冲像素，启用透明清屏、写入 alpha 和透明合成。两侧窗口都只把内容尺寸传回客体，输入反向换算同一偏移。底下没有主窗口时使用所在区域的背景色。Android 不单独绘制阴影，普通窗口和 KDE 不扩边。
- 玄戒 Ubuntu 51 独立包分步验证。窗口角色修复后，「存储管理」「配置工具」「关于」都能显示，主窗口保持 3408 × 2272，「关于」只有一个关闭按钮。「外观设置」继续在父窗口中显示。透明输出版本用 WPS 许可页和同一 XWayland 下临时创建的空白测试窗口核对启动、出现主窗口、主窗口退出三个场景。未操作账号、许可选项或主题。覆盖安装后许可页再次出现，普通用户对 Office.conf 仍有写权限，许可状态持久化和最终包的首页响应时间有待核对。
- 融合窗口默认最大化，移除右下角浮动菜单和触摸热区，避免挡住文档的全屏、缩放按钮。需要分屏时使用 Android 系统分屏。键盘显示时返回先收起键盘，普通单次返回交给客体。1.5 秒内对同一窗口连续返回两次会请求应用关闭，应用仍可提示保存。KDE 的断开与停止逻辑独立。
- 玄戒独立包 Ubuntu 52 在 WPS 文字打开本地文档，直接点右下角进入阅读全屏。单次返回未关闭应用，随后双返回正常回到应用列表。另从系统最近任务划走独立 XTerm，确认对应任务与客体 xterm 退出，主界面任务保留。建议有未保存内容时先用双返回，让应用处理保存提示。
