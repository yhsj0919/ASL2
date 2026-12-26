# NG 原生 Wayland 窗口真机验收

玄戒 M367FC，Ubuntu 26.04.1 ARM64，独立验收空间 29。验收 APK 复用旧 ASL 归档里的 Android 合成器和 JNI 依赖。在独立 Android 进程中绑定 SurfaceView、生成私有 wayland-0 socket，并用 Choreographer 提供刷新回调。NG 客体通过私有 socket 连接。合成器 JNI 只打包到独立验收 APK。

原生 XDG 窗口尺寸为 640×360。两个 ICD 使用同一份 Mesa 26.3.2、Zink 和 [EGL 测试程序](wayland-egl-probe.c)，分别等待 120 次交换对应的帧回调。Android 截屏在 G2 窗口存活时得到 [窗口画面](wayland-screen.png)，中心是测试图案的蓝色。合成器记录 XR24 线性 DMA-BUF 导入并复制至屏幕交换链。

| 项目 | G2 | Manet |
| --- | ---: | ---: |
| EGL 交换与 Wayland 帧回调 | 120/120 | 120/120 |
| 发送 DMA-BUF plane FD | 4 | 4 |
| 组合轮观察到的 wl_buffer.release | 118 | 116 |
| 各自独立 10 秒统计窗，硬件客户端帧 | 120 | 120 |
| 同统计窗，合成复制输出 | 123 | 123 |
| 同统计窗，零拷贝输出 | 0 | 0 |
| 同统计窗，缓冲池丢弃 | 0 | 0 |

输出统计包含窗口生命周期内的额外合成帧。此轮小窗口未覆盖整个 3408×2272 场景，合成器明确选择复制路径。帧回调用于节流，缓冲池丢弃为零并不能推算物理屏逐帧掉帧率。客户端未收集 wp_presentation 的逐帧反馈。

合成器有 fence wait 统计，但两轮 GPU release waits 均为 0，协议日志也没有显式同步协议或 release fence FD。已验收的是 wl_buffer.release 通知和缓冲重用，消费端释放栅栏仍未验收。退出前仍由合成器持有的缓冲不能记为丢帧。对照日志见 [G2](panvk_g2-wayland.log) 与 [Manet](manet-wayland.log)。
