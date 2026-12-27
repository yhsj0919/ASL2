# NG 视频解码独立验收组件

只在 `dev.asl.ng.acceptance` 打包 Android ARM64 媒体库和客体 VA 库。选用带设备查询接口的 G2 后，NG 在支持的 Wayland 浏览器启动时声明视频需求，ASL2 主融合窗口申请视频桥。其他诊断可用 `qa-video-<发行版>-<编号>` 标记。正式包未启用。

## 组件归属

- 宿主和客体使用[同一份协议源码](../../ASL-Runtime-NG/archive/ASL2/dependencies/media-codec)。在 Windows 用 [build-bridge.ps1](build-bridge.ps1) 编译 Android 服务，将监听地址适配到会话文件套接字，保留同 UID 校验。服务与 VA 驱动都必须支持 VDEC_CONTROL。当前每个宿主进程允许一个活动监听器，未验收多窗口并发。
- 客体保留原 `libva.so.2` 与 `libva-wayland.so.2`。在 Ubuntu ARM64 用 [build-va.sh](build-va.sh) 重建 libva 2.24.1 的 DRM 适配库与 VA 驱动。新增 [0004](0004-retain-verified-carrier.patch) 让显示重建时仍能核对原设备号，始终要求实际字符设备。该补丁叠加在归档 0002 和 0003 上。上游支持从已验证的设备描述符重建后可移除。
- NG 只提供会话路径映射和私有加载器搜索目录。驱动在验收会话内临时展开，套接字使用 `/run/ng-display/va.sock`，不写入发行版的系统库目录。主窗口命令结束时停止服务并清理临时文件。当前没有浏览器专用后端。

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
