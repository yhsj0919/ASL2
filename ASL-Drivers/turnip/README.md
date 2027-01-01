# 高通 Adreno 客体驱动

从 0.2.16 起，正式包和独立高通验收包共用同一套 Turnip 驱动。真机测试使用独立包的 Ubuntu ARM64 图形会话。验证机为小米 14（23127PN0CC），骁龙 8 Gen 3，Adreno 750，Android 17，内核 6.1.157，4 KiB 页。其他 Adreno 型号仍需逐机验证。

## 设备选择

- [NG 驱动选择](../../ASL-Runtime-NG/runtime/android/dev/asl/ng/runtime/ComponentVersions.kt)在 Android 应用身份下检查随包 ICD 和渲染节点。只有能打开真实 KGSL 字符设备且有 Linux Turnip 库时，才提供 Turnip。设置的空间、单应用和分屏入口共用这份可用列表。旧设备留下的不可用选择按当前设备回退，保留原偏好。
- [会话启动](../../ASL-Runtime-NG/runtime/android/dev/asl/ng/runtime/Fusion.java)复用原有 Mesa 26.3.2 的 EGL、GBM 和 Zink，通过临时清单绑定独立 ICD。目录名里的 `g2-` 是共享组件的历史缓存键。实际 Vulkan 驱动以启动日志里的 `driver`、映射的库和渲染器名为准。原发行版的 Vulkan 和 EGL 清单保持不变。
- 小米 14 同时有 `msm_drm` 显示节点和 KGSL。Turnip 使用 `/dev/kgsl-3d0`，DMA 堆为 `/dev/dma_heap/system`。Wayland 发布实际设备号，嵌套输出保留设备号和缓冲身份检查。Manet 的 ICD、G2 的提交预算和 Mali 视频开关均不随 Turnip 启用。

## 离线构建

在仓库根目录执行。先按原有流程准备共享 Mesa、Manet 和 NG 的输入。仅从已校验的 DD-Turnip v0.3.4 合集或归档镜像提取 Linux ARM64 glibc 库，沿用上游的 NOTICE、元数据和许可文件。脚本将两种输入的摘要和最终 ICD 的摘要分别锁定。读取 zstd 归档和交叉编译探针需要 Python 3.14、bsdtar、Clang 与 LLD。

```powershell
python ASL-Drivers/turnip/prepare-turnip.py <归档路径>
python ASL-Drivers/turnip/build-kgsl.py --qa
python ASL-Drivers/turnip/build-probe.py
python ASL-Drivers/turnip/build-probe.py --isolation
python ASL-Drivers/video/tests/stage-avc.py --va ASL-Drivers/video/assets/ng-video/libva-drm.so.2
python ASL-Drivers/video/tests/stage-avc.py --chrome
& ./ASL-Drivers/video/build-bridge.ps1
python ASL2/stage.py
& ./ASL-Drivers/g2/build-wayland-qa.ps1
& ./ASL2/gradlew.bat -p ASL2 --offline "-PngApplicationId=dev.asl.ng.acceptance" "-PngTurnip=true" :app:assembleDebug
python ASL-Drivers/turnip/verify-apk.py --inputs ASL2/app/build/outputs/apk/debug/app-debug.apk
```

原版合集文件名为 `DD-Turnip-v0.3.4.zip`，本轮从本地 `ubuntu-r2-asl.tar.zst` 提取 Linux ARM64 驱动。正式版在签名后运行 `python ASL-Drivers/turnip/verify-apk.py --release --inputs ASL2/app/build/outputs/apk/release/ASL2-release.apk`。验收探针、样片与跟踪版视频桥禁止进入正式包。

## 0.2.16 对应源码

原 NOTICE 所列下载地址返回 404。[发行附件](https://github.com/yhsj0919/ASL2/releases/download/v0.2.16/DD-Turnip-v0.3.4-source.tar.xz)按上游配方重新打包，包含原 NOTICE、[Drivers 的 DD-Turnip-v0.3.4 补丁和构建脚本](https://gitlab.com/droiddeck/Drivers/-/tree/de8bba431f1c8dd96b61c403262cf74f7756ef19) 与 [Mesa 源码](https://gitlab.freedesktop.org/mesa/mesa/-/commit/e2ab6687d5ad700cc2b856af684aa014f9dae943)。对照两个提交核对了文件内容、权限和链接，以及 APK 内的 9 份许可文件。未重新编译 ICD。

- 本次重打包的源码 SHA-256 为 `a9cc6c89e83fbe5f2156b4ccceeaf04169cdd916816c689aa721c587ea8bde88`。
- 随包 Linux ICD SHA-256 为 `7588ddef632b3143dd3575a2d854e1e26adc034b3397c7767e8e3faae573a4e0`。

## 真机复测

仅对已安装独立包的目标手机使用下列命令。首次在空包中执行 `prepare` 会新建专用测试空间并创建随机密码的普通用户。依次等待每项完成再执行下一项，已有验收空间可以跳过初始化。图形用例还要等待 `NGGuest` 输出退出结果，活动返回 `DONE` 只说明已发出启动请求。

```powershell
adb -s <手机序列号> shell am start -W -n dev.asl.ng.acceptance/dev.asl.ng.ProductivityTrialActivity --es test <用例>
adb -s <手机序列号> logcat -d -s NGDevQA NGGraphics NGFusion NGGuest
```

| 用例 | 核对项 |
| --- | --- |
| `prepare`、`graphics` | 初始化 Ubuntu 26.04，安装发行版 glmark2-es2-wayland，核对普通用户和语言 |
| `vktransfer` | [原生 Vulkan 回读](../g2/vulkan-transfer.c)，每轮等待完成栅栏，核对整块映射数据 |
| `shortbench` | 普通窗口的条件分支和函数场景 |
| `fullbench` | 请求全屏，使用 VBO 绘制 25 秒，核对实际输出尺寸和合成器计数 |
| `benchmark` | 请求 1920×1080，核对切换后的实际缓冲，跑完整默认套件 |
| `isolation-qa` | 在没有图形窗口时测试目录边界、本地 IPC 和两层嵌套 PID、网络、权限，等待两项 PASS 和 DONE |
| `add-kde`、`plasma`、`stop-kde` | 沿用看板的安装、启动和停止流程，检查 KWin 映射及上屏统计 |
| `add-chrome` | 将原版 ARM64 安装包预先放入独立包的 `cache/qa-sdk/chrome158.deb`，核对锁定摘要后按包管理器流程安装 |

视频用例使用独立包的 `dev.asl.ng.VideoTrialActivity`。在图形窗口关闭后分别传入 `--es test bridge` 和 `--es test chrome`，首次欢迎页由测试人自行处理。前者直接验证宿主解码和帧内容，后者从客体普通用户启动原版浏览器播放同一段 MP4。两个用例都只接受本包登记的临时空间。浏览器页面统计不能代替解码器日志，更不能代替物理屏逐帧时间线。

## 2027-01-01 · 最终独立包复验

手机 `dev.asl.ng.acceptance` 的 base.apk 与本地调试包 SHA-256 均为 `d7e127beef7b17d2564cb4e3539f4eb667253c9333c16b09c9ef33307e9985dc`。已从源码重新构建 NG 会话与 GBM 库，移除本轮临时诊断。核对 APK 内 ELF 加载段、Turnip 元数据和摘要、KGSL 提供器、视频组件、合成器与验收样片。只在小米 14 的独立 Ubuntu 26.04 空间测试，未改正式版、旧 ASL 或发行版图形库。

| 手机时间 | 验收项目 | 结果 |
| --- | --- | --- |
| 13:57:13 | 受监督进程 | `scoped_files`、`scoped_children` 通过。普通文件可读，越界文件、符号链接和子域外的进程访问被拒绝。仅元数据的句柄读取正文返回 EBADF。受限子域无法联网，父进程仍可连接。 |
| 13:57:31 起 | 融合窗口播放本地 H.264 | 450 帧、丢帧 0。13:57:51 结束的十秒窗口上屏 317 次，直出和释放各 317 次。关闭窗口后 102 个任务全部回收，13 个命名空间描述符全部归还，退出码 0。 |
| 13:58:53 起 | KDE 菜单启动同一 Chrome，播放同一样片 | 450 帧、丢帧 0。13:59:16 和 13:59:26 结束的两个十秒窗口直出 338 和 212 次，释放 338 和 212 次。255 个任务和 21 个命名空间描述符全部回收，随后正常停止测试桌面。 |
| 14:00:04 和 14:00:25 | 普通视频桥与受监督 V4L2 | 两次各交付 450 帧。PTS、DMA 同步、EOS、EXPBUF 或 MMAP 均通过，首尾亮度摘要 `641c6a36`、`d2977ada`，YUV 摘要 `b0a21305`。V4L2 只在测试时为本空间临时启用受监督标记，已清理。 |

以上三个十秒窗口均为合成复制 0、图层复制 0、池丢弃 0。窗口包含浏览器界面更新，统计的是合成器呈现，不能当作独立解码帧数或物理刷新率。两种模式均加载 Turnip 和 VA 桥，实际解码器为 `c2.qti.avc.decoder`。GPU 子进程 NoNewPrivs 为 1、Seccomp 为 2，共 7 个过滤器。KDE 的 `chrome://gpu` 复核硬件合成、视频解码、栅格化、WebGL、独立 GPU 进程和 Sandboxed。命名空间及 Seccomp-BPF 状态与下文同，两项 Yama 仍为 No。

### 融合窗口的显示连接

在小米 14 的受监督 GPU 进程中，GBM 创建设备时可正常连接本显示会话。首次绘制时才建立分配连接会收到 EPERM。驱动清单用 `gbmDeviceChannel` 声明支持，NG 只为直连硬件 Wayland 的受监督会话加载单独核验的 GBM 组件。KDE 内的应用仍由 KWin 合成，显式软件模式保留原路径。没有添加应用名规则或更改 Chrome 的沙箱策略。

协商只使用本进程、本设备的顺序包连接，按返回的租约编号归还。连接繁忙、设备号或布局不符时保留原 BO。回复超时或格式异常即停止复用，防止错配后续缓冲。关闭和归还前复核套接字身份，避免操作被复用的描述符。手机执行[通道回归测试](../../ASL-Runtime-NG/runtime/qa/gbm-channel.c)通过，覆盖并发、拒绝、异常回复、不同 inode、归还顺序及描述符复用。该测试模拟 Mesa 和连接目标，真机直出另用上表的实际浏览器验证。

驱动按[组件版本规范](../../ASL-Runtime-NG/docs/驱动与组件规范.md)接入。宿主 `DriverBundlesTest` 通过，`RenderDefaultsTest` 通过 21 项。不同空间可保留不同 Mesa 版本，本轮仅有一份 Turnip ICD，未进行同款 ICD 多版本真机混跑。

## 小米 14 首轮基线

- 手机和本地 APK 的 SHA-256 均为 `d9b04c0b4207a37a7ef5118f2bb58147b7e446189ffa580ed1f1bc42fc00be18`。Linux ICD 为 Mesa 27.0.0-devel，提交 `e2ab6687d5`，库摘要为 `7588ddef632b3143dd3575a2d854e1e26adc034b3397c7767e8e3faae573a4e0`。
- 普通用户运行时映射 `libvulkan_freedreno.so`，持有 KGSL 和 system 堆，Wayland 主设备号为 467:0。渲染器上报 Zink、Vulkan 1.4、Turnip Adreno 750 和 OpenGL ES 3.2。Vulkan 120 轮各 1 MiB 全量回读通过。去掉前 20 轮，提交到完成栅栏平均 0.747 ms，不含回读校验耗时。
- 原生 1200×2670 全屏 VBO 场景两轮均为 120 分。连续 10 秒的合成器样本有 1201、1203 帧。Perfetto 在一次 12.6 秒采样中得到 1514 个显示帧，约 120.17 Hz。系统未提供可关联到该应用层的独立显示时间，不能用整屏刷新直接断言应用逐帧显示。
- 1920×1080 的 glmark2-es2-wayland 2023.01 完整默认套件得分 119，耗时约 332 秒，退出码 0。启动横幅显示的是调整前的竖屏尺寸，0.46 秒后合成器已收到 1920×1080 的 AR24 线性缓冲，行跨度 7680。持续采集保留了后段 27 个十秒窗口，合成器平均 119.74 FPS，范围 116.7～120.2，缓冲池丢弃计数为 0。此结果受刷新节拍限制。
- 退出后 glmark2 进程、监督进程和驱动租约均已回收，FusionActivity 图层归零。宿主融合进程仍被 Android 缓存。运行中 `dumpsys meminfo` 的 Graphics 为 88992 KiB，退出约 14 秒后为 2836 KiB。单轮退出检查不能替代持续内存压测。
- 首轮普通窗口和全屏均走线性 DMA-BUF 合成复制。这个预构建 ICD 没有 NG 的 WSI 分配协议，无法凭一个 DMA-BUF 文件描述符认定已有 AHardwareBuffer 租约。
- 首轮受监督隔离用例在执行应用前返回 `ISOLATION_UNAVAILABLE / ENOSYS (38)`。手机 `/proc/config.gz` 显示未编译 `CONFIG_SECURITY_LANDLOCK`。

## 2027-01-01 · Ubuntu 26.04 普通用户复测

### KDE 与图形缓冲

KWin 实际加载 `libvulkan_freedreno.so` 并打开 KGSL。原来的合成器把 1200×2670 可见区域、1216 像素行跨度、2672 行的分配和独立光标误判成需要复制的场景。改前一个十秒窗口有 412 个场景、409 次复制、0 次直出。改后一轮统计为上屏 405，零拷贝 402，合成复制与图层复制均为 0，释放 402，池丢弃 0。菜单操作后的一个窗口录得 37 次零拷贝、0 次复制。这是同一桌面输出的实测，不能据此推算固定刷新率或普通融合窗口的直出比例。

GBM 仅在绘制前允许按分配端返回的行跨度重试一次。导入后复核宽高、格式、平面、偏移、行跨度、修饰符及重新导出的缓冲身份。失败归还租约并走已有复制路径。沿用原有释放栅栏。驱动通过实际 KGSL 属性查询取得版本 3.14 和设备 ABI 3.1，独立视频桥跟随本次会话的渲染设备。

### 无 Landlock 时的 NG 隔离

仅受监督、允许父进程联网的 `SCOPED_CHILDREN` 会话可在内核报告 ENOSYS 或 EOPNOTSUPP 时选择 NG 的 seccomp 通知后端。已有 Landlock 的系统仍用原路径，权限拒绝不触发切换。启动前固定库、空间根和本次授权资源，验证 openat2、pidfd 及通知描述符传递，缺一项就拒绝启动。可读写文件按固定根目录重新解析，密封根、嵌套网络和跨进程检查继续执行。没有获得宿主 root 权限。

- [Linux 6.1 的通知接口](https://github.com/torvalds/linux/blob/v6.1/kernel/seccomp.c#L1520)通过 fget 取得文件，不能直接注入仅含路径的描述符。只对 openat 的不可变纯 O_PATH 标志沿用内核元数据句柄，保留封根检查。测试确认 inode 相同、读取正文返回 EBADF，临时文件删除后仍可通过原数据句柄读写。
- 代发 Unix 消息会让 SO_PASSCRED 报告监督器 PID，多个渲染进程因而被误认为同一个进程。只有独占描述符表且已连接、不能逐包换地址的 Unix 流和顺序包通道由发起者直接发送。其余路径保留代理检查。参见 [Linux Unix 套接字实现](https://github.com/torvalds/linux/blob/v6.1/net/unix/af_unix.c#L2251-L2267)。
- 本轮验证动态 glibc 进程树。静态 ELF 需要第二个通知监听器的路径、离线隔离、私有原生命名空间及多线程带控制消息的完整凭据语义未在本轮认证。该后端不宣称实现完整 Landlock ABI。
- 独立包 `isolation-qa` 通过。空间内普通文件和相对链接可读。宿主对照文件保持可读，客体直接读取和经跨目录链接读取均被拒绝。UID/GID 1001 的两层嵌套进程各见 PID 1。跨层信号、pidfd、进程内存及 TCP/UDP 均返回 EPERM，外层进程信息返回 EACCES。子进程通过继承套接字连接被拒绝，父进程仍能复用同一描述符连接。真实发送者身份和仅元数据句柄断言通过。

### 浏览器与硬解

原版 Chrome 158.0.8127.107-1 ARM64 播放 1280×720、30 FPS、15 秒的 H.264 样片，SHA-256 为 `3c4bc0cb048a1d18e9127d527294cf61f841d44e907843a95d34bb7bc1d18226`。独立包内 13:34 的播放页报告总帧数 450、丢帧 0，宿主同轮创建 `c2.qti.avc.decoder`。GPU 进程含 GpuWatchdog、VizCompositorTh，已加载 Turnip、Mesa EGL 与 libva-drm，NoNewPrivs 为 1、Seccomp 为 2，过滤器由主进程的 6 增至 7，子树记录到封根。未修改浏览器或禁用沙箱。

单独的视频桥回读测试提交与交付各 450 帧，PTS、DMA 同步、EXPBUF、EOS 均通过，首尾亮度摘要为 `641c6a36` 与 `d2977ada`，YUV 抽样摘要为 `b0a21305`。MediaCodec 实际输出为字节缓冲，仍有一次转存。KDE 的零拷贝结论仅覆盖合成结果到宿主上屏。

13:40 从正在运行的 Plasma 菜单启动同一 Chrome，取消新建 KDE 密码库，在地址栏打开 `file:///tmp/ng-avc.html`。解码器仍为 `c2.qti.avc.decoder`，450 帧、丢帧 0。播放期间一个十秒窗口上屏 552 次，零拷贝 522 次，复制 0，图层复制 0，释放 522，池丢弃 0。上屏次数包含桌面更新。`chrome://gpu` 显示合成、栅格化、视频解码、WebGL 均为硬件加速，独立 GPU 进程 Sandboxed 为 true，ANGLE 经 Mesa Zink 调用 Turnip Adreno 750。Chrome 自身的 Vulkan 功能项为 Disabled。`chrome://sandbox` 报告 Namespace、PID、Network、Seccomp-BPF 和 TSYNC 生效，两项 Yama LSM 为 No。

[独立缓冲探针](../video/tests/nv12-probe.cpp)仅在独立包身份下运行。用 `python ASL-Drivers/video/tests/build-nv12-probe.py` 生成 `qa-nv12`，在手机上执行 `qa-nv12 ng-avc-packets`。16 帧全部解码完成，实际格式为 `0x7fa30c04`，行跨度 1280，两个 FD。设备有 QTI Mapper 4.0，现有读取器未取得 Mapper 5 的标准布局信息，0 帧通过线性单缓冲校验，返回 2。不能据此判断物理布局，也不能把第一个 FD 当成线性 NV12 借出。探针不读写帧内容，不随 APK 分发。

### 高通视频桥复测

2027-01-01，小米 14，Ubuntu 26.04 临时空间 18418474，普通用户 ngdev。仅覆盖独立包 `dev.asl.ng.acceptance`。最终 APK 的 SHA-256 为 `c1982b86902b7ced812b3370a3a455673f116b6d5fc645d0a5aa353baa3eebec`，手机回读一致。打包前 `libaslcodec.so` 的 SHA-256 为 `259ed15fee133a146477663a1fee5402902054769c4833356f9bf5a291f52123`，已核对打包后的加载段。NG 隔离复测通过。

#### 解码器到客体缓冲

旧字节输出的 16 帧都指向匿名映射。补齐写入计数后，原版 Chrome 158 的一次 720p30 播放有 450 次连续回写。改用可读、可采样的 Surface 后，Mapper 4.0 的单平面原始映射能够与像素文件唯一对应，元数据仍在另一个文件。见[协商和回收规则](../video/README.md#高通-avc-输出和固定缓冲)。

运行 `python ASL-Drivers/video/tests/build-nv12-probe.py --sizes`，在独立包身份执行生成的 `qa-sizes`。编码器和解码器分别为 `c2.qti.avc.encoder`、`c2.qti.avc.decoder`。原先严格相等检查误拒绝 854 和 1080 两组，改为核对 AVC 末端宏块后四组通过，首中尾取样均在容差内。此项只测单帧布局。

| 可见区域 | 分配尺寸 | 行跨度 B | UV 起始 B | 文件大小 B |
| --- | --- | ---: | ---: | ---: |
| 854×480 | 864×480 | 896 | 430080 | 647168 |
| 1280×720 | 1280×720 | 1280 | 942080 | 1413120 |
| 1920×1080 | 1920×1088 | 1920 | 2088960 | 3133440 |
| 3840×2160 | 3840×2160 | 3840 | 8355840 | 12533760 |

14:21 使用同一 450 帧码流的结果如下。五轮都通过 PTS、DMA 同步、EOS 检查，首尾摘要分别为 `641c6a36`、`d2977ada`，YUV 抽样为 `b0a21305`，退出码和残留持有数均为 0。

| 客体客户端 | 原图直传 | 写入固定或暂存目标 | 回收情况 |
| --- | ---: | ---: | --- |
| 普通进程视频桥 | 450 | 0 | 归还 450，暂存槽 0 |
| NG 受监督 V4L2 节点 | 450 | 0 | 归还 450，暂存槽 0 |
| 保留 13 帧再跨队列复用 | 432 | 18 | 归还 432，暂存槽 4，保留帧未被覆盖 |
| 首帧未交还就关队列 | 450 | 0 | 归还 449，停产后销毁 1 |
| 固定 EXPBUF | 0 | 450 | 固定文件回读通过 |

#### Chrome 两种模式

14:14 的独立跟踪轮使用原版 Chrome，GPU 进程 21980 共 22 次 export，每次都在首帧解码前，token 和 generation 均为 0。450 次 submit 与 450 次 ready 都复用各自首次导出的 inode，429 次 reuse-request。页面报告丢 1 帧。关闭跟踪后，用上方最终包复测原版 Chrome 158.0.8127.107-1 ARM64，仍用同一份 15 秒 H.264 文件。

| 时间与入口 | 页面总帧 / 丢帧 | 解码原图直传 / 固定目标写入 | 十秒窗口内零拷贝上屏 / 总上屏 |
| --- | ---: | ---: | ---: |
| 14:22 融合 | 450 / 0 | 0 / 450 | 351 / 351 |
| 14:23 KDE 菜单启动，取消新建密码库 | 450 / 2 | 0 / 450 | 309 / 309 |
| 14:24 KDE 同进程重播 | 450 / 0 | 0 / 450 | 354 / 354 |

三轮均为 `c2.qti.avc.decoder`，单轮写回 622,080,000 字节，即每帧一次 NV12 写入。keep 为 450，busy、limit、layout、held 均为 0。所列上屏窗口合成复制、图层复制、池丢弃均为 0。上屏含桌面、控件等刷新，不能当作视频帧率。**Chrome 的固定 VA 目标仍需一次转存，端到端零拷贝未通过。**

两种模式下 `chrome://gpu` 的视频解码和合成都为硬件加速，GPU 进程独立且 Sandboxed 为 true，经 Zink 使用 Turnip Adreno 750。实际 GPU 进程 25805 和 27439 均加载 libva-drm、Mesa EGL 和 Turnip，NoNewPrivs=1，Seccomp=2，过滤器 7 层，主进程 6 层。两次 `chrome://sandbox` 的 PID、Network、Seccomp-BPF 和 TSYNC 均为 Yes，两项 Yama 仍为 No。关闭后进程树 pending 和命名空间描述符 outstanding 均为 0，独立包桌面已停止，两个临时验收标记已清理。

### 固定目标直写对照

2027-01-01 14:32 至 14:40，小米 14 独立包、同一 Ubuntu 26.04、原版 Chrome 158.0.8127.107 和 Turnip。结论为**当前无法把高通硬解结果按帧写进 Chrome 的固定 VA 目标**。即使画面布局完全一致，解码器仍从另一组文件中选择输出，每个实际写入的 VA 目标都先后对应过多个解码输出。两种模式均保留一次写入，原图租约和合成上屏分别计数。

融合与 KDE 共用同一份 720p30 原片和同一份 1080p30 对照片。对照片由手机 `c2.qti.avc.encoder` 生成 270 帧移动亮块，SHA-256 为 `a95229f35b287d4bfe1db181f618d7d8d620448078603f81b34d11881f324265`。四轮实际解码器均为 `c2.qti.avc.decoder`。诊断桥在写入前检查双方各自仍有效的文件描述符，按设备号和 inode 判断同一文件，逐帧核对行跨度、UV 起点和可用字节数。

| 入口和样片 | 网页总帧 / 丢帧 | 布局一致 / 核对帧数 | 同一文件帧数 | 不同源 / 目标文件数 | 对应多个源的目标数 | 实际写入字节 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 融合 1080p | 270 / 0 | 270 / 270 | 0 | 11 / 20 | 20 | 846028800 |
| 融合 720p | 450 / 1 | 0 / 450 | 0 | 13 / 20 | 20 | 622080000 |
| KDE 1080p | 270 / 0 | 270 / 270 | 0 | 17 / 20 | 20 | 846028800 |
| KDE 720p | 450 / 0 | 0 / 450 | 0 | 10 / 20 | 20 | 622080000 |

- 720p 两端行跨度都是 1280，源与目标的 UV 偏移分别为 942080 和 921600，容量分别为 1413120 和 1382400。1080p 协商的编码尺寸为 1920×1088，双方跨度 1920、UV 起点 2088960、容量 3133440。该组排除了仅由于布局不同才复制的解释。上轮的 22 是首次导出数，本轮的 20 是各段实际写入的文件去重数，不能跨轮直接相减。
- 两个 GPU 进程 30400 和 1774 都加载 Turnip、Mesa EGL 和 libva-drm，NoNewPrivs=1，Seccomp=2，过滤器 7 层，主进程 6 层。两次 `chrome://gpu` 都报告硬件合成、硬件视频解码、独立 GPU 进程且 Sandboxed=true。720p 期间各取一个十秒窗口，融合 352/352、KDE 333/333 次上屏零拷贝，合成复制和图层复制均为 0。上屏包含界面刷新，不代表视频帧数。两棵 Chrome 进程树退出后 pending 和 outstanding 均为 0。
- 本机标准及低延迟 AVC 解码器分别报告 98 和 99 个厂商参数，未见指定外部输出文件和逐帧槽位的参数。Android 系统 Adreno Vulkan 驱动也未列出 `VK_KHR_video_decode_h264`。结合[视频桥接口判定](../video/README.md#固定目标验收)和实测，不能依赖缓冲轮转顺序进行静态配对。未更改浏览器、沙箱或栅栏。
- 跟踪包 SHA-256 为 `ba2dcccdadf5de18722aa25445b09fd0faaa847c432f04660d887a6673fc7bee`。结束后已停本轮 KDE，覆盖恢复无跟踪的独立验收包 `c5b5af1b81cec83a8b36db1740eeeed3657311c5c678a871928d5f65cc778f87`。两包均按加载段核验，手机摘要与本地一致。普通视频桥仍为上一节的 `259ed15f…`，没有为此改动固定目标的行为。
- 恢复后 `fixed` 和 `bridge` 分别完成 450 帧回读，YUV 抽样均为 `b0a21305`。前者写入 622080000 字节，后者原图直传 450、归还 450、写入 0、暂存槽 0。
