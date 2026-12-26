# Android 桌面音频组件

复用已归档的 Android ARM64 PulseAudio 17、AAudio 播放模块及管道输入模块。组件的 Android 源码位于 [audio/android](android)。ASL 按空间分配私有 PulseAudio socket，供融合窗口、KDE 与音频终端复用。客体使用 `ASL` 输出和 `asl_microphone` 输入。

音源进入 `RUNNING` 时，ASL 通过 NG 申请设备租约，组件用 Android AudioRecord 向 FIFO 写入 48 kHz、单声道、16 位 PCM。ASL 负责 Android 运行时权限与按空间授权。撤权时 NG 同步关闭 AudioRecord 和 FIFO 写端，已有 PCM 可被客体消费，随后不再有新数据。再授权时打开新租约。播放沿用 AAudio 输出。

输入可跟随 Android，也可请求使用当前枚举到的设备。切换会回收旧租约并在活跃录音时打开新租约。实际路由以 AudioRecord 录音期间报告的设备为准。

Linux 客户端通过 Unix socket 使用 PulseAudio 协议，服务以 `--disable-shm=true` 启动。录音侧由音频服务持有 PCM FIFO 写入 FD，PulseAudio 持有读端。撤权关闭 AudioRecord 和写入 FD，已经排队的 PCM 可以排空。最后一个窗口离开空间时，服务先停止 PulseAudio，再清理该空间的 socket、FIFO 和目录。

[管道音源归档](assets/asl-pulse/module-pipe-source.so)来自历史 ASL2 PulseAudio 17 组件，SHA-256 为 `d82ff13b379acc2ad44a7b5112ddbd002737b73959c765ffa38f74a23388b273`。

[归档源码、构建与许可](../../ASL-Runtime-NG/archive/ASL2/dependencies/pulseaudio)
