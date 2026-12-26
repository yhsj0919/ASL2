# NG 多空间资源争用与回收验收

玄戒 M367FC，Android 17。使用真机已有的独立验收包 `dev.asl.ng.acceptance`。两个私有测试空间均为 Ubuntu 26.04.1 ARM64。空间 36 通过 NG 执行 GCC 15 编译，每轮写入 8 MiB 并校验产物。空间 29 使用五缓冲 G2 Vulkan Cube，通过验收合成器连接 Wayland。负载由 ADB 在验收包 UID 下启动，终止操作针对具体测试 PID。

| 先结束的负载 | 操作 | 存活空间 | 回收结果 |
| --- | --- | --- | --- |
| Wayland | 900 帧正常完成，退出码 0 | 编译继续，最终第 27 轮的汇编和数据文件 SHA-256 校验通过 | 客户端 PID 消失，进程内设备和缓冲 FD 随退出关闭。合成器 FD 从 225 降到 215 |
| Wayland | 活跃时 SIGKILL，退出码 137 | 编译继续，最终第 16 轮两个文件校验通过 | 客户端 PID 消失。合成器 FD 从 232 降到 215 |
| 编译 | 完成当前轮并正常退出 | 同一 Cube 进程继续，Wayland 释放事件从 249 增至 655，客户端正常退出 | 编译进程退出，未发现匹配本轮路径的残留进程 |
| 编译 | 活跃时 SIGKILL，退出码 137 | 同一 Cube 进程继续，释放事件从 249 增至 655，客户端正常退出 | 编译进程退出，未发现匹配本轮路径的残留进程 |

首次并行阶段系统可用内存由 5808332 KiB 降至 5601264 KiB，Dirty 由 4636 KiB 增至 13752 KiB。本轮未取得可比较的 CPU 占用和磁盘压力时间序列。释放事件计数用于证明图形负载继续推进。

合成器基线为 207 个 FD。四轮客户端离开后的读数依次为 215、215、221、225。退出验收界面后，同一 PID 降到 203，仍可看到 1 个 AHardwareBuffer DMA-BUF、1 个同名 memfd 和 7 个 sync_file。宿主两只 Mali 设备 FD 在基线就存在。现有快照还无法把最后一个 AHardwareBuffer 及栅栏逐个归因到客户端或合成器缓存。下一轮应对照逐轮 FD 标识、导入记录和合成器空场景释放，验证会话结束后无未归还的客户端缓冲，并补齐产品入口的会话与子进程回收证据。

上述第一轮为独立负载基线。正式融合入口和逐客户端回收结论见下节。

| 输入 | SHA-256 |
| --- | --- |
| 独立验收 APK | `da8e7f295afa191bbb90604b4b420da465caf8e399e9b7cab4af25507f134862` |
| NG libddexec.so | `c7932369866f3044fdc97e025cc097756ea9b07fe9295e66a1efb40130b2567a` |
| NG 兼容 hook | `29e0d8a8a10cfbc6d3b82ca636d8b2994b3d605668e4e9764ba851e5606fd39d` |
| G2 FIFO 驱动 | `5400fd383d38d3e7eccbde2cdfd55a6cf4e968439a58f52bf5e9647e87a0a015` |

本地采样日志见 [Wayland 先退出](../../ASL2/.stage/ng-contention-ubuntu.log) 与 [编译先退出](../../ASL2/.stage/ng-contention-reverse.log)。

## ASL 入口与逐客户端复测

独立验收 APK SHA-256 为 `b53c4807268539610d8eefa60970b5a770841c62d3701248251cfac55b5fc392`。Ubuntu 36 从终端入口启动编译与读写后返回空间列表，PTY 保持运行。Ubuntu 29 从融合应用列表启动 G2 Cube。验收合成器记录客户端 PID、缓冲 token、DMA-BUF inode、在层状态及释放事件。回收逻辑沿用现有实现。

| 路径 | 回收证据 |
| --- | --- |
| Ubuntu 正常退出 | Cube 完成 1800 帧，PID 23535 的 5 个 DMA-BUF 全部回收。Ubuntu 36 继续运行。 |
| Ubuntu 异常退出 | 对融合进程下的 Cube PID 29834 发 SIGKILL。5 个缓冲全部回收。断连时仍在显示层上的 token 8、9、10 分别等到显示回执后才释放。 |
| 物理全屏释放栅栏补测 | 同一个验收包用独立全屏入口跑 660 帧，确认 25 次有效 FD 的 SYNC_IOC_FILE_INFO 状态为成功。5 个客户端缓冲全部回收，释放时均无在层引用或待处理栅栏。 |
| Debian 13 和 Fedora 43 | 复用同一验收包和 G2，在各自 Linux 空间跑 240 帧短回归，分别跟踪 PID 31535 和 32281。两侧各 5 个缓冲全部回收，Ubuntu 编译继续运行。验收入口为发行版图形 QA。 |

缓冲回执在正式入口两轮走 Android 已释放路径。该路径的 previous release fence 值为 -1。有效 FD 的等待及确认由全屏轮覆盖。[Android NDK 接口](https://developer.android.com/ndk/reference/group/native-activity#asurfacetransactionstats_getpreviousreleasefencefd)

正式融合窗口退出后剩下的一对 AHardwareBuffer 描述符，与空白缓存日志的 inode 完全一致。正常轮为 885524 和 1386850，SIGKILL 轮为 885584 和 1380079。已跟踪的客户端 DMA-BUF 和释放栅栏没有残留。进程级匿名 sync_file 在两轮退出后的快照分别为 4 个与 2 个，未随退出累积。其余宿主同步 FD 尚未逐个标注调用方。未发现需要更改回收行为的客户端泄漏。

SIGKILL 前单次采样 Cube 为 15.3% CPU，合成器 11.5%，系统 iowait 为 0%。该样本不代表持续负载的上界。复测结束时 Ubuntu 36 的编译产物和 8 MiB 数据校验通过。编译空间经应用入口结束会话，未发现本轮负载进程残留。测试使用旧 ASL 和正式包之外的独立验收包。

日志见 [正常轮](../../ASL2/.stage/ng-resource-production.trace)、[异常轮](../../ASL2/.stage/ng-resource-production.kill-trace)、[全屏显式栅栏](../../ASL2/.stage/ng-resource-explicit.trace)和[发行版短回归](../../ASL2/.stage/ng-resource-production.distros)。

## 同一合成器重复开关六轮

玄戒独立验收包从正式融合应用列表重复开 Cube。三轮正常退出，三轮运行中 SIGKILL。合成器 PID 全程相同，六个客户端各回收 5 个导入缓冲。每轮等待 7 秒后采样，宿主同步 FD 数依次为 **4、2、4、0、4、0**，未见逐轮增长。

在 Android 输出脱离时用 `SYNC_IOC_FILE_INFO` 读取仍存活的 FD 与时间线。详细日志有 45 条 `detached-driver / signaled-timeline` 的已信号记录。另有一次 `mali / kcpu` 栅栏仍处于等待状态，时间线包含合成器 PID，与客体 PID 不同，该轮延后采样归零。可将剩余 FD 归到宿主输出的临时同步和 Mali 合成工作，六轮未发现客户端带入或跨轮累积的 FD。此次只加归属诊断，栅栏等待和回收条件沿用原实现。

[六轮原始日志](../../ASL2/.stage/ng-fence-ownership.trace)
