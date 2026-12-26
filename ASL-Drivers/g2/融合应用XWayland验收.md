# NG 融合应用 XWayland 验收

玄戒 M367FC，ASL2 独立验收包，Ubuntu 26.04 空间 30，共享 G2 与 Mesa。

## 组件与启动

- XWayland 使用旧 ASL 归档的 ARM64 24.1.15 包，版本为 `24.1.15-0ubuntu0+droiddeck1+asl1`，SHA-256 为 `638f268795907dfc1cb86cd27e677186a180f51fc0c7250464980ba2d16b5449`。
- X11 窗口重定向复用归档中的已构建程序，安装路径为 `/opt/ng-xwayland/redirect`，SHA-256 为 `f7b9eb9825ccb2d20633d067f6a8c5b056c42d224b959bb9c74564cfec48572e`。
- 融合入口识别 XTerm、UXTerm 和标记 `X-ASL-Backend=x11` 的桌面条目。XWayland 使用 rootless、共享内存传帧和 X11 Cookie，只监听本地连接。X11 应用使用旧 ASL 的顶层窗口接口和独立 Surface。原生 Wayland 应用沿用共享 G2 和 Mesa。XTerm 的共享内存路径只用于验证 X11 窗口与输入。
- 初次验收在空间 30 离线解包 Ubuntu ARM64 的 XTerm 407 和 X11 依赖。空间 31 改由新建流程初始化，见下文。

## 真机结果

XTerm 和 Weston EGL 并排运行。通过 Android 键盘事件向 XTerm 输入 `touch /tmp/xterm-ng-keyboard` 并回车，随后在测试空间确认文件存在。XTerm 缩小后，两应用仍保持原进程。关闭 XTerm 后，XWayland 和重定向进程退出，Weston 继续使用原 PID。

[独立 XTerm](fusion-results/ng-x11-host.png) · [XTerm 与 Weston 并排](fusion-results/ng-x11-parallel.png) · [缩小 XTerm 后](fusion-results/ng-x11-resized.png)

## 单窗口全屏回归

退出分屏后从验收空间重新打开原生 Wayland Cube，切到 3408×2272 单窗口全屏。物理内屏和投屏同时开启，连续采集 30 秒。实际呈现 3597 帧，119.9999 FPS，零漏刷新，最长帧间隔 8.526 毫秒。合成器记录零复制、零图层复制、3614 次释放确认和零释放错误。包含进入全屏过渡的第一组统计有四帧未计入直出，后两个完整稳定区间每 10 秒 1200 帧均为直出。

[呈现时间线](fusion-results/fusion-xwayland-cube.csv) · [合成器统计](fusion-results/fusion-xwayland-cube.log)

## 共享组件与全新 Ubuntu 空间

独立的 XWayland 组件包含 XWayland 24.1.15 和 X11 重定向程序，安装一次到应用级 `files/drivers/xwayland-24.1.15`。融合进程通过 NG 路径绑定使用共享二进制。新建 Ubuntu 26.04 时，基础镜像和离线 X11 文件在同一个暂存根目录解包，完成后才发布空间。离线层包含 XTerm 407、XKB、字体和 X11 运行库。Mesa 继续由共享 G2 组件提供。离线层按镜像文件部署，未写入 dpkg 安装记录。

在真机从首页新建空间 31，直接从融合应用页打开 XTerm。空间内没有 XWayland 或重定向程序副本，两进程的内存映射指向应用级共享目录。Weston EGL 和 Cube 为验收用例，仅复制了这两个演示程序及其桌面条目。XTerm 与 Weston 并排显示，在 XTerm 键入命令创建验收文件，随后关闭 XTerm，Weston 仍保持原进程。构建可从归档的离线输入重建两个独立资产。

[新空间并排截图](fusion-results/ng-x11-new-space.png) · [离线组件打包脚本](../../ASL-Runtime-NG/runtime/x11/stage.py)

空间 31 的 Cube 单窗口全屏连续采集 30 秒，3597 次物理呈现，120.0002 FPS，零漏刷新，最长帧间隔 8.412 毫秒。合成器记录零复制、零图层复制，3615 次释放确认和零释放错误。

[新空间呈现时间线](fusion-results/fusion-x11-init-cube.csv) · [新空间全屏日志](fusion-results/fusion-x11-init-cube.log)

## Mousepad 多顶层窗口

融合入口持续跟踪当前 XWayland 会话的顶层窗口 ID。每个窗口各用一个呈现面，点击窗口后按对应 ID 投递输入，缩放和关闭也作用在选中的窗口。XWayland 的根输出保留 1920×1080 坐标，Android 启动用呈现面保持很小。

在空间 31 的 Mousepad 0.7.0 从主窗口打开第二个编辑窗口，两者使用同一进程。同屏保留 Weston EGL。真机验证主窗口键入文本、切换焦点、缩小第二个窗口、关闭第二个窗口后主窗口文本仍在。关闭第二个窗口时 Mousepad 和 Weston 的进程均保留。

保存对话框未通过验收。Mousepad 在 GTK 加载文件选择器的图标时以状态码 134 中止。补齐 SVG 加载模块并试用隔离的兼容图标库后仍可复现，尚未观察到保存对话框成功映射。

[两个编辑窗口及 Weston](fusion-results/mousepad-two-resized.png) · [独立关闭后](fusion-results/mousepad-after-close.png)

Cube 单窗口全屏采集 30 秒，物理呈现 3597 帧，119.9998 FPS，零漏刷新，最长帧间隔 8.421 毫秒。合成器记录零复制、零图层复制，3614 次释放确认和零释放错误。

[全屏呈现数据](fusion-results/fusion-mousepad-cube.csv) · [全屏合成器日志](fusion-results/fusion-mousepad-cube.log)

## Mousepad 保存对话框修复

空间 31 的 SVG 格式探针能读到 Adwaita 的原始图标，用明确指定的 SVG 模块也能解码。NG 的 Ubuntu 基础环境缺少已编译的 MIME 索引，导致 GdkPixbuf 的 GIO 类型探测无法自动选出解码器。用归档版本的 Ubuntu ARM64 shared-mime-info 2.4-5build3 执行 `update-mime-database` 生成的 `mime.cache` 已入库，由打包脚本校验其 SHA-256。

NG 应用级 GTK 组件复用旧 ASL 验证过的 GdkPixbuf、SVG 模块及加载器索引。GTK 3 的 X11 客户端通过 `XDG_DATA_DIRS` 使用共享 MIME 缓存。验收前移开了空间 31 的临时 MIME 索引，保留原始软件包定义，重新启动 Mousepad。测试使用正常的 `/usr/bin/mousepad` 桌面入口。

真机先通过保存对话框输入文件名并验证磁盘内容。Weston EGL 并排运行后，在第二个编辑窗口再次打开「另存为」，保存为 `/root/ng-gtk-save-with-weston.txt`。读回内容恰为 `SavedViaSharedGtk`。保存对话框关闭后两个编辑窗口仍可见，Mousepad 与 Weston 都保留原进程。玄戒系统在本轮仍曾显示右侧分屏占位，拖动分隔线后 Weston 恢复可见。验收环境的 dconf machine-id 警告仍存在。

[保存对话框与 Weston](fusion-results/mousepad-mime-dialog-and-weston.png) · [保存后两个编辑窗口与 Weston](fusion-results/mousepad-mime-two-editors-and-weston.png) · [GdkPixbuf 的 GIO 类型探测](https://raw.githubusercontent.com/GNOME/gdk-pixbuf/2.44.5/gdk-pixbuf/gdk-pixbuf-io.c)

## ASL2 应用内并排显示

玄戒系统此前有过右侧已启动绘制、系统分屏仍保留占位层的情况。X11 融合窗口通过原有「分屏」按钮打开原生 Wayland 应用时，改为在 ASL2 内并排布局。右侧使用独立 Android 服务进程、独立 Wayland 合成器和应用自己的显示面。关闭右侧只结束右侧应用，左侧的 XWayland 会话及各顶层窗口保留。其他进入 Android 系统分屏的路径仍由系统管理。

空间 31 真机由 Mousepad 首次打开 Weston，并连续关闭重开三次。四次均直接显示，未拖动任何分隔线，Mousepad PID 始终为 17565。另一次并排回归中，新开第二个编辑窗口，再打开保存对话框并键入文件名 `ng-split-save-confirmed.txt`。从磁盘读回 `SplitSaveWithWeston`。对话框关闭后两个编辑窗口和 Weston 均可见，原来的 Mousepad PID 19123 与 Weston PID 19194 均保持不变。

[重开第一轮](fusion-results/mousepad-adjacent-reopen-1.png) · [重开第二轮](fusion-results/mousepad-adjacent-reopen-2.png) · [重开第三轮](fusion-results/mousepad-adjacent-reopen-3.png) · [保存对话框](fusion-results/mousepad-adjacent-save-dialog.png) · [保存后](fusion-results/mousepad-adjacent-saved.png)

Cube 单窗口全屏复测 30 秒，3597 次物理呈现，119.9999 FPS，零漏刷新，最长帧间隔 8.436 毫秒。合成器记录零复制、3616 次释放确认和零释放错误。稳定区间保持零拷贝。[物理呈现](fusion-results/fusion-adjacent-cube.csv) · [合成器日志](fusion-results/fusion-adjacent-cube.log)

## 双向应用内并排

融合窗口可从 X11 打开原生 Wayland，也可从原生 Wayland 打开 X11。两边仍各持一个合成器进程。应用内分隔线可左右拖动，点击画面切换输入焦点。右侧 X11 区域显示一个当前顶层窗口，能通过「切换窗口」切换，关闭按钮作用于当前顶层窗口。任一侧会话退出时，另一侧保留原进程并使用剩余空间。

在空间 31 从 Weston 开 Mousepad，左拖分隔线后先点 Weston，再点 Mousepad 输入 `ReverseSplitProof`，通过保存对话框写入 `/root/ng-reverse-split-final.txt`。读回内容与输入一致。关闭 Weston 后，Mousepad PID 30927 未变，同一文件可继续编辑和保存，读回 `ReverseSplitProofAfterWestonClosed`。另起一轮先关闭 Mousepad，Weston PID 31175 未变，仍可缩小窗口。

[调整宽度与保存对话框](fusion-results/weston-mousepad-divider-dialog.png) · [两侧并排](fusion-results/weston-mousepad-saved.png) · [关闭 Weston 后](fusion-results/weston-mousepad-survives.png) · [关闭 Mousepad 后](fusion-results/weston-survives-mousepad.png)

同版复测 Mousepad 打开 Weston 正常。[正向入口截图](fusion-results/mousepad-weston-bidirectional.png)

Cube 单窗口全屏采集 30 秒，3598 次物理呈现，120.0000 FPS，零漏刷新，最长帧间隔 8.466 毫秒。含切换过程的首个合成器统计区间有 3 次复制，随后两个完整稳定区间均为零复制。释放日志确认 3616 次，零错误。[全屏呈现](fusion-results/fusion-bidirectional-cube.csv) · [合成器日志](fusion-results/fusion-bidirectional-cube.log)

## 右侧 X11 多顶层窗口

应用内并排从 Weston 打开 Mousepad 后，右侧每个 X11 顶层窗口都有自己的输出面和关闭按钮。点击窗口按对应窗口 ID 投递键盘和指针输入。拖动分隔线后，右侧按宽度在两列和单列之间重新排列。验收合成器在右侧 X11 会话中独立呈现 XDG 顶层对话框，普通弹出菜单仍随父窗口绘制。按窗口 ID 关闭时允许已独立呈现的对话框接收关闭请求。

空间 31 使用共享 G2、Mesa 与 GTK 组件。Weston、两个 Mousepad 编辑窗口和保存对话框同时显示。第二个编辑窗口保存为 `/root/ng-right-three-final.txt`，读回内容为 `RightSecondSaved`。重新打开另存为并拖窄右侧，三个窗口从两列变为一列。用对话框自己的按钮关闭后，两个编辑窗口仍在。再关闭第二个编辑窗口，主窗口继续输入，Mousepad PID 6344 和 Weston PID 6155 均保持不变。

[三窗口与 Weston](fusion-results/right-x11-three.png) · [保存后](fusion-results/right-x11-saved.png) · [拖窄后三窗口](fusion-results/right-x11-divider-stacked.png) · [独立关闭后](fusion-results/right-x11-after-close.png) · [验收合成器构建入口](build-wayland-qa.ps1)

Cube 单窗口全屏采集 30 秒，3597 次物理呈现，119.9999 FPS，零漏刷新，最长帧间隔 8.546 毫秒。合成器首个统计区间包含模式切换，记录 2 次复制。随后两个完整稳定区间每 10 秒 1200 帧均为零拷贝。释放确认 3612 次，零错误。[物理呈现](fusion-results/fusion-right-x11-cube.csv) · [合成器日志](fusion-results/fusion-right-x11-cube.log)

## Cube 全屏切换的空场景呈现

给验收合成器补了逐帧合成回退日志。旧的十秒统计把 Cube 刚启动和点全屏之间的过程合在同一区间。逐帧日志复现的两次合成回退均位于窗口尺寸 2544×1600、Cube 首帧提交前，场景绘制项为零。随后两次切到 3408×2272 均没有合成回退。原计数包含空画面走通用合成路径，并不代表有两帧 Cube 缓冲被复制。

空场景现在直接呈现或保留已有的黑底，黑底可用后再隐藏上一层。已有内容、特效和释放栅栏处理保持原路径。[对照逐帧日志](fusion-results/cube-copy-baseline.log)

两轮均从 Weston 打开 Mousepad，拖动分隔线、保存并读取 `CubeTransitionProof`，关闭另存为对话框和第二个编辑窗口后，主窗口仍可输入，Mousepad 和 Weston 保持各自原进程。测试文件分别为 `ng-cube-transition-qa-1.txt` 和 `ng-cube-transition-qa-2.txt`。

| 轮次与阶段 | 采集 | 物理新帧 FPS | 漏刷新 | 合成回退复制 |
|---|---:|---:|---:|---:|
| [第 1 轮切换](fusion-results/cube-transition-1.log) | 4 秒 | 117.9829 | 8 | 0 |
| [第 1 轮稳定全屏](fusion-results/cube-settled-1.log) | 25 秒 | 120.0000 | 0 | 0 |
| [第 2 轮切换](fusion-results/cube-transition-2.log) | 4 秒 | 118.2343 | 7 | 0 |
| [第 2 轮稳定全屏](fusion-results/cube-settled-2.log) | 25 秒 | 120.0000 | 0 | 0 |

切换样本在点按前短暂启动，包含窗口模式、等待新尺寸缓冲和进入全屏后的帧。两轮从输出配置变化到 3408×2272 首帧相隔 92 和 84 毫秒，物理新帧时间线最长间隔均约 50 毫秒，等待期间沿用旧画面。全程日志零复制，释放记录零错误。稳定样本每轮 2997 次物理呈现。[第一轮完整尺寸日志](fusion-results/cube-cycle-1.log) · [第二轮完整尺寸日志](fusion-results/cube-cycle-2.log) · [第一轮独立关闭后](fusion-results/right-x11-cube-regression-1-after-close.png) · [第二轮独立关闭后](fusion-results/right-x11-cube-regression-2-after-close.png)

## Cube 双向尺寸切换计时

沿用 Ubuntu 26.04 空间 31 和共享 G2。验收客户端通过独立的 Vulkan 计时库记录交换链调用，合成器记录 Wayland 配置、旧尺寸直出、新尺寸接管和释放事件。FrameTimeline 统计的是物理屏的新帧呈现。同一个旧缓冲更新几何后仍计作原画面，不计作新的应用帧。释放信号时间由日志计算，分辨率为毫秒。

旧策略在尺寸未就绪时最多等待 50 毫秒，窗口切全屏时配置到确认约 55 毫秒，交换链重建约 31 毫秒，配置到首个新尺寸缓冲锁存为 105.81～114.08 毫秒。旧缓冲在新缓冲提交约 23～24 毫秒后收到释放确认。配置延迟与合成器的等待门槛吻合，释放信号在新缓冲提交之后到达。

新策略仅对单一可直接呈现的 BGRA DMA-BUF 开启。等待期间按原有宽高比把旧尺寸缓冲继续交给显示层，旧尺寸任一帧都经过既有获取和释放路径。新尺寸缓冲到位后可走同一直接路径。若条件不满足，沿用原有的等待和回退行为。

三轮窗口切全屏，配置到确认为 8.99～10.48 毫秒，交换链重建为 12.24～22.96 毫秒，配置到首个新尺寸帧锁存降至 38.50～55.20 毫秒。旧缓冲最后一次提交到释放为 31～48 毫秒，释放仍发生在新缓冲提交之后约 24～25 毫秒。切入全屏漏刷新 2、0、0，切回窗口漏刷新 3、3、4。三轮整段采样为 118.9023、119.2680、119.2680 FPS，含两次尺寸变化。稳定全屏 25 秒为 119.9997 FPS，2997 次物理呈现，零漏刷新。各轮均无复制或释放错误。

[分阶段计时数据](fusion-results/cube-resize-comparison.csv) · [稳定全屏日志](fusion-results/cube-resize-handoff-stable.log) · [Vulkan 计时器源码](trace-vulkan-resize.c) · [旧策略第一轮](fusion-results/cube-resize-hold-1-events.log) · [直接交接第三轮](fusion-results/cube-resize-handoff-3-events.log)

## 切回窗口时提前分配 G2 缓冲

交换链计时和分配服务日志证实，2544×1600 的五次同步 gralloc 分配是冷切换中的主要开销。融合合成器在进入较大的输出尺寸后延迟 400 毫秒，用后台线程准备最多五个尺寸、格式、步长和大小完全匹配的窗口缓冲。每个缓冲只从池中取出一次。池中缓冲从未交给客户或显示层，已提交缓冲的获取和释放栅栏路径保持原样。单组预算 80 MiB，本次五个缓冲请求合计约 77.6 MiB。未命中的请求仍正常分配，未取用的缓冲约 5 秒后释放。

玄戒真机空间 31，Ubuntu 26.04 与共享 G2 保持相同。冷分配与提前分配各三轮，交错测试。两种模式切换期间都保留旧尺寸缓冲直出。下表只统计 3408×2272 切回 2544×1600，同轮正向数据见计时 CSV。

| 轮次 | 冷分配创建交换链 | 预分配创建交换链 | 配置到首个窗口帧锁存，冷 / 预分配 | 漏刷新，冷 / 预分配 |
|---|---:|---:|---:|---:|
| 1 | 35.64 ms | 8.50 ms | 63.33 / 46.51 ms | 4 / 1 |
| 2 | 33.29 ms | 6.31 ms | 79.63 / 38.55 ms | 5 / 0 |
| 3 | 18.02 ms | 4.90 ms | 46.28 / 29.90 ms | 2 / 0 |

三轮提前分配各命中 5/5。创建期间 gralloc 服务耗时由 13.58～31.48 毫秒降到 0.02～0.04 毫秒。含往返两个方向的三段采样为 119.6340、119.8158、119.8169 FPS，分别漏刷新 2、1、1 次。稳定全屏 25 秒为 120.0001 FPS，2998 次物理呈现，零漏刷新。六轮往返、稳定采样及过期回退均未记录复制或释放错误。

长时间全屏后再切回，池已过期，测到 0/5 命中、常规创建 19.66 毫秒，切回漏刷新 2 次。该策略改善短时间内往返切换，长时间全屏后仍按正常路径重新分配。

[逐阶段对照数据](fusion-results/cube-resize-comparison.csv) · [预分配日志](fusion-results/cube-resize-warm-1-events.log) · [稳定全屏](fusion-results/cube-resize-warm-stable.log) · [过期回退](fusion-results/cube-resize-warm-expired.log)

## 长时间全屏保留窗口缓冲

ASL2 前台每 2 秒检查系统可用内存。可用内存须至少达到 512 MiB 和系统低内存阈值加 256 MiB 两者中的较高值。条件满足时保留一组最多 80 MiB 的未导出缓冲，内存压力、离开前台或布局变化时回收。收到低内存回调后暂停补充 15 秒。已有缓冲继续零拷贝呈现，获取和释放栅栏沿用现有实现。

Ubuntu 26.04 空间 31 和共享 G2，三轮全屏约一分钟后切回，均命中 5/5，缓冲 77.6 MiB，系统可用内存 4.79～4.84 GiB。交换链创建 4.67、7.56、6.75 ms，配置到首帧锁存 30.37、37.90、45.45 ms。切换前后各半秒统计漏刷新 3、3、4 次，配置到首帧锁存阶段分别为 0、1、1 次。三轮稳定全屏各 49 秒均为 120 FPS，零漏刷新。

第四轮用验收开关模拟内存压力，日志确认回收五个缓冲共 81,408,000 字节。切回命中 0/5，交换链创建 35.12 ms，首帧锁存 71.80 ms，切换样本漏刷新 7 次。回收前后系统可用内存增加约 80 MiB，这是整机样本。该轮稳定样本为 119.9591 FPS、漏刷新 2 次。四轮均零复制和零释放错误。

[分阶段呈现](fusion-results/cube-retain-phases.log) · [切换计时](fusion-results/cube-retain-comparison.csv) · [回收日志](fusion-results/cube-retain-4-events.log)

## 长时间全屏切回的 SurfaceFlinger 对照

将旧三轮的游戏层物理呈现与 Wayland 配置、首个新尺寸缓冲锁存和 SurfaceFlinger 显示帧逐项对齐。此前切换前后各半秒统计的 3、3、4 次漏刷新中，分别有 3、2、3 次发生在 Wayland 配置前约 45～94 毫秒。第一轮对应的游戏层时间线包含 Buffer Stuffing。其余两轮各有一个间隔跨过首帧锁存，间隔内 SurfaceFlinger 仍记录到一次按时显示，属于少呈现一个游戏层新帧。三轮均无单独发生在锁存后的长间隔。现有数据无法确认配置前间隔由安卓返回入口触发。

在 NG Ubuntu 26.04 空间 31，沿用共享 G2，长时间全屏后新增三轮 F11、安卓返回、F11 对照。均命中 5/5。切换前后各半秒分别漏 1、0、0 次，只有第一轮存在跨锁存的 16.672 ms 间隔，其中显示帧按时。配置到首个新尺寸缓冲锁存分别为 46.93、30.30、30.23 ms。三轮稳定全屏各 49 秒均约 120 FPS、零漏刷新、零复制、零释放错误。未发现可稳定复现且能通过更改调度或栅栏安全消除的回归，本轮仅增加分析工具和采样记录。

[分段与显示帧对照](fusion-results/cube-sf-attribution.log) · [F11 第一轮](fusion-results/cube-sf-f11-1.log) · [安卓返回](fusion-results/cube-sf-back-1.log) · [F11 第二轮](fusion-results/cube-sf-f11-2.log)

## 系统返回手势与 F11 长测收尾

玄戒真机测试包使用 NG Ubuntu 26.04 空间 31 和共享 G2。保持投屏连接，点亮物理内屏。Vulkan Cube 在同一进程交错往返六轮，每轮全屏约 56 秒。系统返回使用手势模式下的左侧屏幕边缘滑动，另三轮用 F11。用真机单调时钟对齐输入发出前的标记、Wayland 窗口尺寸配置与新缓冲锁存。输入发出到配置包括命令分发和手势滑动，手势注入本身设为 175 毫秒。

| 轮次 | 输入发出到窗口配置 | 窗口配置到首帧锁存 | 配置前漏刷新 | 跨锁存漏刷新 | 锁存后漏刷新 |
|---|---:|---:|---:|---:|---:|
| 手势 1 | 207.18 ms | 38.09 ms | 0 | 0 | 0 |
| F11 1 | 30.07 ms | 29.92 ms | 0 | 0 | 0 |
| 手势 2 | 211.17 ms | 38.25 ms | 0 | 0 | 0 |
| F11 2 | 36.55 ms | 38.52 ms | 0 | 1 | 0 |
| 手势 3 | 209.41 ms | 38.24 ms | 0 | 0 | 0 |
| F11 3 | 32.13 ms | 29.58 ms | 0 | 0 | 0 |

切回窗口以 Wayland 配置前后各 0.5 秒为统计窗口。六轮均命中五个窗口缓冲。F11 第二轮的 16.69 毫秒间隔跨首帧锁存，SurfaceFlinger 期间记录到一次按时显示，游戏层少呈现一个新帧；此前配置前的漏刷新未复现。六次切入全屏各在正向切换节点漏两次游戏层刷新。稳定全屏每轮 49 秒，共 35,280 次物理呈现，约 120 FPS，零漏刷新。回到窗口后每轮另取约 15 秒稳定段，均约 120 FPS、零漏刷新。六轮复制计数和释放错误均为零。保留现有交接与释放栅栏实现，按允许切换节点偶发漏刷新收尾。测后退出测试 Cube，内屏恢复关闭，投屏继续运行。

[六轮输入、呈现与锁存明细](fusion-results/cube-resize-closeout.log)
