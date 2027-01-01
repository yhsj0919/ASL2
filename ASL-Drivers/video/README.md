# NG 视频解码独立验收组件

NG 在支持的 Wayland 浏览器启动时声明视频需求，ASL2 主融合窗口申请视频桥。独立验收入口和本地 H.264 探针仅供 `dev.asl.ng.acceptance` 使用。AGP 按构建变体打包诊断资源，验收时需核对最终 APK。

## 组件归属

- 宿主和客体使用[同一份协议源码](../../ASL-Runtime-NG/archive/ASL2/dependencies/media-codec)。在 Windows 用 [build-bridge.ps1](build-bridge.ps1) 编译 Android 服务，将监听地址适配到会话文件套接字，保留同 UID 校验。服务与 VA 驱动都必须支持 VDEC_CONTROL。当前每个宿主进程允许一个活动监听器，未验收多窗口并发。
- 客体保留原 `libva.so.2` 与 `libva-wayland.so.2`。在 Ubuntu ARM64 用 [build-va.sh](build-va.sh) 重建 libva 2.24.1 的 DRM 适配库与 VA 驱动。新增 [0004](0004-retain-verified-carrier.patch) 让显示重建时仍能核对原设备号，始终要求实际字符设备。该补丁叠加在归档 0002 和 0003 上。上游支持从已验证的设备描述符重建后可移除。
- NG 只提供会话路径映射和私有加载器搜索目录。驱动在验收会话内临时展开，套接字使用 `/run/ng-display/va.sock`，不写入发行版的系统库目录。主窗口命令结束时停止服务并清理临时文件。当前没有浏览器专用后端。

## 验证带 KGSL 或 kbase 的 Android 设备

早期 VA 显示适配器只比对 `/dev/mali0`。Android 的 KGSL 同样可以提供真实字符设备，但设备号不同。现在由 NG 在有视频租约时根据当前驱动传出 `ASL_VA_RENDER_DEVICE`，适配器只接受已支持的设备，逐次核对 FD 的设备号。首次核对时检查节点类型，重建时按节点分别复用已经验过的设备号。原生 DRM 的识别次序保持不变。此逻辑不授予新权限。

Windows 在仓库根目录执行以下命令。工具依赖现有的 ARM64 离线构建仓库、Python 3.14、Clang、LLD、bsdtar 和 patch。第一条只在临时目录重建显示适配器，核对后再复制到 `ASL-Drivers/video/assets/ng-video/libva-drm.so.2`。第二条生成独立包验收资源，同时带上浏览器原片时多占约 14 MB。

```powershell
python ASL-Drivers/video/tests/stage-avc.py --va ASL-Drivers/.stage/video/libva-drm.so.2
python ASL-Drivers/video/tests/stage-avc.py --chrome
& ./ASL-Drivers/video/build-bridge.ps1
```

构建带 Turnip 验收资源的独立调试包。只有先前已由 `ProductivityTrialActivity` 创建、归属标记与私有记录一致、当前普通用户是 `ngdev` 的临时 Ubuntu 可用。先关闭该包的图形窗口，每轮单独采集 `NGVideoQA`、`DroidDeckVenc`、`NGFusion` 与 `NGGuest` 日志。

```powershell
adb -s $serial shell am start -n dev.asl.ng.acceptance/dev.asl.ng.VideoTrialActivity --es test bridge
```

| test | 适用场景 | 验收依据 |
| --- | --- | --- |
| `bridge` | 普通 Linux 进程直连本会话的 `libng-devices.so.1` 客户端 | 检查真实 Android 解码器、返回帧、时间戳和 DMA-BUF 像素，不代表客体设备节点已通过 |
| `v4l2` | 独立包临时空间已设置 `cache/qa-scoped-ubuntu-<空间号>` 时，通过 NG 受监督进程和 `/dev/video-ng-dec` 打开 | 同上，并检查节点可见性。若采用固定缓冲，首尾帧另核对 V4L2 和 EXPBUF 两种映射。该标记只用于这一轮，其他模式要求它不存在 |
| `chrome` | 已安装原版 Chrome，播放同一段本地静音自动播放的 MP4 | 页面展示总帧数、丢帧。硬解还要核对浏览器解码器与宿主 MediaCodec 实际出帧日志，GPU 合成和沙箱状态单独记录 |
| `fixed` | 同一客户端先导出固定 EXPBUF | 禁止切到逐帧借用，回读结果必须与借用路径一致 |
| `pressure` | 保留 13 帧并第二次经过队列 | 已借帧的文件和像素不变，允许饱和时按需分配暂存，归还后恢复借用 |
| `retire` | 首帧未归还就关闭队列 | 停止生产者后销毁残余帧，检查 retired、held |

前两项使用同一段 1280×720、30 fps 原片的 450 个访问单元。只有 `decoding video/avc 1280x720 with` 的实际设备名匹配 `hardwareCandidates` 里的硬件解码器、宿主提交和交付均为 450、客体收到 450 帧且时间戳、同步、像素变化、排空和退出都正常时，才记作硬件解码通过。仅列出解码器或仅打开网页不计。自动协商遵循 FFmpeg 客户端的行为，只有不支持逐帧借出时才转用固定缓冲。固定缓冲及 `byte buffer` 结果均不计为端到端零拷贝。

## 高通 AVC 输出和固定缓冲

手机上的字节缓冲路径曾把解码结果交给匿名映射，之后写回客体缓冲，原计数遗漏了这次写入。[视频桥](build-bridge.ps1)现在单独记录字节输出和 gralloc 写入量。没有输出统计的运行不能判定为零拷贝。请先重建桥再生成独立包，用 `verify-apk.py --inputs` 检查 APK 中的视频库加载段和新计数标记。

1. [解码输出](nv12-output.inc)保留原来已验证的图形路径。KGSL 设备上的 8 位 AVC 可协商可读、可采样的 YUV Surface，核对实际解码组件和每帧的时间戳、裁剪、分配范围与使用权限。P010 和其他编码仍走原来路径。未能配置 Surface 时保留字节输出。已提交的参考帧不能迁移到另一个解码器，无法证明安全读取时本次解码报错，下一次配置走原有回退。
2. [布局核验](qcom-nv12.h)只接受 [QCOM 非压缩 VENUS 格式](https://android.googlesource.com/platform/hardware/qcom/sdm845/display/%2B/android-10.0.0_r40/gralloc/gralloc_priv.h) `0x7fa30c04` 的单平面原始映射。按[公开的对齐规则](https://android.googlesource.com/platform/hardware/qcom/msm8994/%2B/4d667ba/kernel-headers/media/msm_media_info.h)核验行跨度和 UV 起点。允许 AVC 末端宏块补齐。用只读锁得到的地址核对本进程零偏移共享映射、完整覆盖、文件设备号及 inode，核对可导出的读栅栏。缓存按 AHB 编号索引，每次重新检查句柄中的文件。元数据 FD、压缩布局、受保护内容均不可借出。首次锁定用于核验身份，不搬运像素。
3. 只有逐帧协商成功且未绑定固定目标的 M2M 队列才借用原图。生产者完成后才交付，收到 QBUF 且原 DMA-BUF 的读者已完成时才回收。队列饱和允许回退，关闭时先停生产者。固定 VA 或 EXPBUF 需要保留原文件，直接从已验证的图写入该目标，保留缓存同步及写入栅栏。若仅能通过公开接口取得三个 YUV 平面，核对各平面边界后按行写入，不推测文件身份。
4. 独立包可临时放置 `cache/qa-va-trace-ubuntu-<空间号>`，跟踪首次 export、submit、ready 和 reuse-request。诊断结束删除该标记，正式会话不会开启逐帧日志。Chrome 158 在首次提交前就已导出并保留 22 个 VA 目标。桥内换 FD 无法更新已交给客户端的文件。Android [MediaCodec 输出接口](https://developer.android.com/ndk/reference/group/media#amediacodec_releaseoutputbuffer)也没有为每个输出令牌指定这些既有文件的参数。继续区分解码交付、图形合成和上屏三段。

[多尺寸探针](tests/nv12-sizes.cpp)以 NDK 交叉编译，只在独立包身份运行。生成固定 YUV 的单帧 AVC，再由解码器输出，用生产代码核实身份，在首、中、尾取样。测试同时拒绝压缩、受保护、错误跨度及越界布局，检查带填充的 I420、NV21 和 NV12 写回。该测试不随 APK 分发，也不用于报告浏览器帧率。[小米 14 复测数据](../turnip/README.md#高通视频桥复测)另列。

### 固定目标验收

VA 的 [ensure_backing](../../ASL-Runtime-NG/archive/ASL2/dependencies/media-codec/va/va_driver.c) 在首次导出时通过 [asl_nv12_allocate](../../ASL-Runtime-NG/archive/ASL2/dependencies/media-codec/va/decode_client.c) 请求分配文件。Chrome 提前导入并缓存这些文件。解码时传给桥的目标编号只在接收输出时匹配令牌。[MediaCodec 的 QueueRequest](https://developer.android.com/reference/android/media/MediaCodec#getQueueRequest(int)) 对应输入槽，[OutputFrame](https://developer.android.com/reference/android/media/MediaCodec.OutputFrame#getHardwareBuffer()) 只能取得产生的图形缓冲。[setOutputSurface](https://developer.android.com/reference/android/media/MediaCodec#setOutputSurface(android.view.Surface)) 切换接收队列，生产者仍从 [BufferQueue](https://source.android.com/docs/core/graphics/arch-bq-gralloc) 申请空闲缓冲。仅改 VA 对齐、重排 FD 或按经验预测槽号都无法保证已导出的文件收到正确帧。

按 [Turnip 构建说明](../turnip/README.md)准备独立包依赖后，在仓库根目录单独启用[逐帧文件核对](tests/fixed-targets.inc)。它只记录聚合计数，保留原有同步和释放流程。

```powershell
& ./ASL-Drivers/video/build-bridge.ps1 -AuditTargets
& ./ASL2/gradlew.bat -p ASL2 --offline "-PngApplicationId=dev.asl.ng.acceptance" "-PngTurnip=true" "-PngVideoAudit=true" :app:assembleDebug
python ASL-Drivers/turnip/verify-apk.py --inputs --video-audit ASL2/app/build/outputs/apk/debug/app-debug.apk
```

仅在已登记的临时 Ubuntu 空间运行 `VideoTrialActivity --es test aligned`。独立包通过[内置生成器](../../ASL2/app/src/acceptance/kotlin/dev/asl/ng/AvcControl.kt)在手机上生成 1080p30 控制样片，输出实际编码器名、两个 AVC 解码器的可查询厂商参数和 `control page=/tmp/…`。在同一空间的 KDE 和融合模式各播放一次该页面和原有 `file:///tmp/ng-avc.html`。换页后读取 `DroidDeckVenc` 的 `NG targets`。仅当 `verified=frames` 才能用整段数据判定。分别检查布局相同的帧数、同一文件的帧数和源目标的多对多关系。若将来支持逐帧指定目标，还应验证解码前的槽位绑定、读者释放后才复用、影像回读和写入计数，不能仅凭文件相同宣布通过。

测试后去掉 `-PngVideoAudit=true` 和 `--video-audit` 重建并核验普通独立包。构建脚本将跟踪库单独输出到暂存目录，普通构建的校验脚本会拒绝误打包的跟踪库。[小米 14 实测](../turnip/README.md#固定目标直写对照)记录了两种模式的文件关系。

## 玄戒 H.264 复测

Ubuntu 26.04 普通用户，从主融合窗口运行使用[原版 FFmpeg 8.1.4 源码](../../ASL-Runtime-NG/archive/ASL/dependencies/runtime/codec/experiments/ffmpeg-asl-eof/source/ffmpeg-8.1.4.tar.xz)编译的最小测试客户端。仅在既有独立的 ARM64 构建环境中编译，解码和 Chrome 均在 NG 的空间 51 执行。使用[原验收样片](../../ASL-Runtime-NG/archive/ASL2-retired/build/asl2-chromium-acceptance-h264.mp4)。

```sh
./configure --disable-everything --disable-autodetect --disable-doc --disable-ffplay \
  --disable-ffprobe --disable-network --disable-debug --disable-encoders \
  --enable-encoder=wrapped_avframe --enable-decoder=h264 --enable-hwaccel=h264_vaapi \
  --enable-vaapi --enable-libdrm --enable-parser=h264 --enable-protocol=file,pipe \
  --enable-demuxer=mov --enable-muxer=null --enable-filter=null,format,hwdownload \
  --disable-vulkan --disable-xlib
make -j6 ffmpeg
```

在融合会话下运行编译产物，显式请求 VA-API 硬件帧并回读 NV12。回读用于确认解码器实际返回结果，不测显示和零拷贝。

```sh
./ffmpeg -hide_banner -nostdin -loglevel verbose -nostats \
  -init_hw_device vaapi=codec:/dev/mali0 -hwaccel vaapi -hwaccel_device codec \
  -hwaccel_output_format vaapi -i acceptance.mp4 -an -vf hwdownload,format=nv12 -f null -
```

两次独立启动均报告 `ASL MediaCodec H.264`、450 帧解码、0 解码错误。Android 日志两次记录 `c2.xring.avc.decoder` 输出 450 帧、丢弃 0 帧。与[浏览器验收结果](../../ASL-Runtime-NG/docs/玄戒隔离能力验收.md#纯-ng-的独立视频链路)分开记录。

## 独立的 AVC 流式解码接口

Ubuntu 26.04 验收空间没有安装 libavcodec，G2 自身也不提供 H.264 解析器。ASL2 在持有视频租约时启动独立组件，NG 只管设备路径、描述符和会话寿命。Firefox 161.0 使用流式解码，Chrome 158 使用原有的 VA-API 接口。两个应用都用原包，设备目录随会话关闭，未把宿主的视频节点交给客体。

- [主机服务](m2m-server.cpp) 的每个连接有单独队列。它接收 H.264 Annex B 访问单元，调用 MediaCodec 的 AVC 解码器，按输入时间戳交付单平面 NV12。最多 24 槽，单队列分配上限 128 MiB。只有在应用归还并且 DMA-BUF 的写入等待已满足时才复用缓冲。
- [客户端](m2m-client.c) 只处理本组件端点的请求。输入用 USERPTR，输出通过 [QUERYBUF](https://docs.kernel.org/userspace-api/media/v4l/vidioc-querybuf.html) 和 [mmap](https://docs.kernel.org/userspace-api/media/v4l/func-mmap.html) 映射，或者用 [EXPBUF](https://docs.kernel.org/userspace-api/media/v4l/vidioc-expbuf.html) 获取可跨进程传递的真实 DMA-BUF。NG 将有效的映射请求交给内核，成功和失败后均关闭临时 FD。无效长度、私有映射、越界索引、重复排队都会失败。
- [客体入口](../../ASL-Runtime-NG/runtime/inode/session-device.c) 将当前租约的套接字显示为 `/dev/video-ng-dec`，lstat 返回它的真实套接字类型。仅启动者能沿这个入口建立连接。受限子进程仍须由自己的应用按原有规则分发已打开的 FD。该接口只覆盖当前会话的 H.264 解码子集，不提供摄像头、任意设备 ioctl、多平面或完整 V4L2 驱动功能。
- [兼容解码模块](ng_h264_m2m.c) 在独立精简版 FFmpeg 的临时源码副本中替换 H.264 V4L2 M2M 构建对象。保留 FFmpeg 解析、码流转换和排空机制，输出 DRM PRIME。AVFrame 最后一个引用释放后才允许再次入队。没有改浏览器、归档原件或系统 FFmpeg。请求 V4L2 M2M 且解码服务已就绪的会话优先加载配套解码库，解决完整桌面安装后的系统库抢先加载问题。VA-API 会话使用发行版库。自动模式只在发行版缺少 libavcodec.so.53 至 .63 时提供精简版。玄戒 Ubuntu 26.04 上已回归 Firefox 161 的 H.264，其他编码仍需分别核对。

[Debian 13 和 Fedora 43 的实播记录](../../ASL-Runtime-NG/docs/玄戒浏览器视频帧率.md#debian-13-与-fedora-43-基本播放)覆盖两段本地 H.264。双浏览器均使用原版 ARM64 程序和普通用户。独立验收包的 `browserVideoTrial` 入口只允许 Ubuntu 51、Debian 1 和 Fedora 1，预先设置对应的一次性标记。设置 `NG_VIDEO_DISTRO=debian` 或 `fedora` 并以 `NG_LOCAL_VIDEO=720p30` 和 `bframes60` 分别运行。在已有日志上执行 `compare-playback.py --include-space` 以核对每段实际使用的驱动。共享精简 FFmpeg 的 `libavcodec.so.62` SHA-256 为 `d5eb3f8c89ee07c8c3256921c9a1a9b65997d5b558d63dedd8e38c58ac8c31af`。

[Chrome 冷启动](tests/chrome-cold-start.cjs)使用单次授权标记 `cache/qa-browser-<发行版>-<编号>-chrome`，固定普通用户 Ubuntu 51 为 ngfusionqa，另两个空间为 nguserqa。只将本次启动记录里的回环调试端口转发到本机，执行 `node chrome-cold-start.cjs <发行版> <本机端口> <浏览器端点路径>`，复核本地 qa.html 和 720p30.mp4 的首帧后正常关闭。保存每轮同前缀的 `-request.txt`（设备发起前月日、时分秒及毫秒）、`-start.txt`（am start 输出）、`-launch.log`（NGStartTiming、NGTree 和 NGFusion）、`-cdp.json`（脚本输出）和 `-exit.log`（NGTree、NGGuest、NGFirstFrame 和 DroidDeckVenc）。用 `python summarize-cold-start.py <前缀> ...` 生成[计量表](../../ASL-Runtime-NG/docs/玄戒Chrome冷启动.csv)。原始日志只保存在本地。

### 重建与独立验证

客体库在已准备好 libdrm、libva、编译工具的 Ubuntu ARM64 中离线构建。以下命令从仓库根目录执行，输出目录由操作者指定。Android 侧在有 NDK 的 Windows 上执行 `ASL-Drivers/video/build-bridge.ps1`。打包仅使用独立验收变体。 构建前先[准备 ARM64 链接输入](../toolchain/README.md)，避免精简 FFmpeg 在较早的 glibc 上无法加载。

```sh
v="$PWD/ASL-Drivers/video"
export ASL_ARM64_ABI_DIR="$PWD/ASL-Drivers/.stage/arm64-abi/target"
a="$PWD/ASL-Runtime-NG/archive"
src="$a/ASL/dependencies/runtime/codec/experiments/ffmpeg-asl-eof/source/ffmpeg-8.1.4.tar.xz"
out="$PWD/avc-out"
mkdir -p "$out/fallback"
bash "$v/build-m2m.sh" "$out"
bash "$v/build-avcodec.sh" "$src" "$out/fallback"
gcc -O2 -Wall -Wextra -Werror -Wl,-z,max-page-size=16384 "$v/tests/v4l2-avc.c" -o "$out/avc-test"
python3 "$v/tests/avc-sample.py" "$a/ASL2-retired/build/asl2-chromium-acceptance-h264.mp4" "$out/packets.bin"
```

[样片提取器](tests/avc-sample.py) 先检查完整 SHA-256，按原顺序取 450 个访问单元。将产出的 libng-devices.so.1 和 fallback 子目录放入验收包的 ng-video 资源。在同一图形与视频租约下运行 `avc-test packets.bin`。[真机用例](tests/v4l2-avc.c) 对所有帧检查顺序、时间戳和同步，逐字节对照首尾帧的两种映射。M367FC 结果为 `submitted=450 received=450 pts=ok dma_sync=ok mmap=ok first=641c6a36 last=d2977ada eos=ok`。Firefox 的后续 EGL 导入和实际屏幕展示另行核对，单测不代表整条链路零拷贝。

### 浏览器展示帧率复测

[采集工具](tests/browser-frames.cjs) 只在 M367FC 的独立包融合窗口位于前台时运行。先在独立临时资料目录中用默认沙箱打开同一原片，Firefox 开启 WebDriver BiDi，Chrome 开启 CDP。工具只接管指定的本地样片标签，拒绝其他页面。保留自动化提示条。

1. 在电脑配置 `ANDROID_SERIAL`、已存在的输出目录 `NG_TRACE_DIR` 和 Perfetto 的 `TRACE_PROCESSOR` 可执行路径。使用支持全局 WebSocket 的 Node。按测试会话实际端点做 ADB 本机端口转发，另外执行 `adb reverse --no-rebind tcp:45119 tcp:45119`。如有端口冲突，保留其他会话的绑定。
2. 在仓库根执行 `node ASL-Drivers/video/tests/browser-frames.cjs firefox <标签> <本机转发端口>`。Chrome 用 `node ASL-Drivers/video/tests/browser-frames.cjs chrome <标签> <本机转发端口> /devtools/browser/<本次端点编号>`。每轮换标签。工具只向回环提供固定散列的本地视频和动画页，不依赖外网。测完移除本轮新增的转发。
3. 用 `python ASL-Drivers/video/tests/measure-presentation.py <输出目录>/<浏览器>-<标签>` 分析。保留 JSON、SF 时间戳、Perfetto 跟踪和逐帧 CSV。取当前融合图层的实际呈现时间，跨采样去重后按时钟快照换算。只采用与 FrameTimeline 显示时间相差不超过 0.5 ms 的帧，剔除首尾各 1 秒。隐藏页面、未播完、采样断档、面板频率变化或匹配率不足 99.9% 都判为无效。
4. 视频看源片帧数、解码器、浏览器丢帧和实际耗时。动画看 1280×720 Canvas 的 requestAnimationFrame 和内屏图层提交的实际呈现。相同视频画面重复合成、光标、工具栏和其他 UI 更新都可能增加图层更新次数。时间戳不能证明每次都是一幅新的内容帧。应用诊断页和主机解码记录另存，尤其检查测前测后的 GPU 进程崩溃计数。

### 按帧借出 NV12 缓冲

硬解器和显示驱动各自独立。MediaCodec 解出的图像由视频桥管理，G2 负责浏览器合成。这里的直传次数只覆盖 Android 解码输出到客体视频帧这一段。Wayland 窗口合成、浏览器颜色转换和安卓投屏编码均另计。

- 默认 V4L2 路径仍然遵守 [EXPBUF 固定缓冲语义](https://docs.kernel.org/userspace-api/media/v4l/vidioc-expbuf.html)。已经导出的槽不能偷偷更换后备内存。
- [精简客体解码器](ng_h264_m2m.c) 在流开启且首包尚未提交时，按连接协商 [逐帧接口](m2m-protocol.h)。这是本组件的私有扩展。旧版端点返回 `ENOTTY` 或解码器不支持直接借出时继续走固定缓冲。它不要求 Firefox 安装插件或修改二进制。
- 每次取帧核对槽号、序列号和实际 Y、UV 布局，再经 SCM_RIGHTS 交付带 `CLOEXEC` 的 DMA-BUF。只接受可采样且布局、范围都已验证的线性 NV12。驱动只能借出当前 ImageReader 已有的容量，始终给回退留一个位置。空间不足或布局不满足时，按实际需要分配转换目标。20 个 1080p 槽或 10 个 4K 槽不再意味着预留相同数量的中转内存。
- 最后一份 AVFrame 引用释放后归还槽。宿主还要等待实际解码缓冲的 [DMA-BUF 读写栅栏](https://docs.kernel.org/driver-api/dma-buf.html) 全部就绪，才交还给生产者。连接中断时，未归还的图像等解码器停止后销毁。普通 `mmap` 和 `EXPBUF` 路径保留。
- 对已提前导出的 AVC 固定缓冲，保留原写入栅栏。新提交前若仍有等待中的帧，[解码器](m2m-slots.inc) 最多等待 4 毫秒检查输出。有帧就先走原有的槽号、时间戳匹配和完成通知，再重试提交。没有输出就继续送入数据，让需要重排的码流拿到后续参考帧。首包、没有待处理栅栏的队列及其他格式不增加这次等待。

原有的 450 帧用例可分别加 `lease`、`pressure` 或 `retire`。依次检查过期请求、保留 13 帧后跨轮复读和带一帧未归还退出。四种模式的 Y、UV 抽样聚合值应一致。固定与逐帧模式还要对照相同首尾亮度、PTS 和 EOS。正常播放要求 `returned=raw`、`retired=0`、`held=0`。故意中断的 `retire` 用例要求 `retired=1` 和 `held=0`。

### 本地 60 帧与投屏对照

查看[玄戒 G2 浏览器实测](../../ASL-Runtime-NG/docs/玄戒浏览器视频帧率.md)和[逐轮数据](../../ASL-Runtime-NG/docs/玄戒浏览器视频帧率.csv)。如需覆盖解码重排，在复制或生成样片时追加 `-IncludeBFrames`，将 `g2-bframes60.mp4` 放到客体样片目录并命名为 `bframes60.mp4`。原始 720p30 对照片在[离线归档](../../ASL-Runtime-NG/archive/ASL2-retired/build/asl2-chromium-acceptance-h264.mp4)。

1. [样片表](tests/local-clips.json) 固定 SHA-256、分辨率、帧率和时长。`make-clips.ps1 -SourceDir <原片目录> -OutputDir <空目录>` 核对并复制两段 `g2-*.mp4`。缺片时可用 `-Ffmpeg <编码器路径>` 按相同参数生成候选。多线程 VBV 重编码可能产生不同散列，比较两个版本时必须用相同字节的文件。
2. 在独立包的 Ubuntu 51 普通用户目录 `/home/ngfusionqa/ng10-video/` 放入 [qa.html](tests/qa.html) 及按样片 ID 命名的 MP4。用独立资料目录打开本地文件页。沿用前述测量命令，每次设置 `NG_LOCAL_VIDEO` 为样片 ID，`NG_VIDEO_FULLSCREEN=1` 请求网页全屏，标签末段为 `-<样片 ID>`。单独检查画面时才设置 `NG_VIDEO_VISUAL=1`，该轮不进入正式比较。
3. 每轮从浏览器启动时刻开始保留该独立包的驱动与编码器日志，在每段结束保存为 `<浏览器>-<轮次>-<样片 ID>-session.log`，关闭浏览器后再存 `<浏览器>-<轮次>-session.log`，同时保留进程状态和已加载库 `<浏览器>-<轮次>-maps.log`。最后一段也需等到解码器释放，核对计数。投屏状态另外核对电脑端进程。需要解码时间线时可用 `build-bridge.ps1 -TraceCodec` 构建诊断库，正式复测必须去掉该参数重建。
4. 运行 `python tests/compare-playback.py <一个或多个测量前缀>` 输出汇总 CSV。40 秒视频剔除首尾各 5 秒统计内屏图层，15 秒对照片剔除首尾各 1 秒。源视频丢帧率和有效帧率按全片统计。图层长间隔阈值为 1.5 个视频帧周期加 0.5 毫秒，避免把 120 Hz 时钟的微小抖动算成超时。工具用玄戒投屏编码器日志辅助检验投屏状态，测试中途切换、缺失日志或夹杂其他录屏时要重新测量。

带 `-TraceCodec` 的诊断轮次可以在生成呈现数据后执行 `python tests/codec-timeline.py <测量前缀>`，对齐已成功入队的包、NV12 写入完成和 SurfaceFlinger 开始合成的时间。分析脚本会生成 `-codec.csv`。只用该轮定位积压，正式对比仍用不带逐帧日志的版本。
