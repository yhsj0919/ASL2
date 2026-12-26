# Mesa、EGL 和 GBM 真机验收

玄戒 M367FC，NG Ubuntu 26.04.1 ARM64 独立验收空间 29。复用归档 Mesa 26.3.2 和已记录哈希的 G2、Manet ICD。Mesa 及依赖解包到客体测试目录 /tmp/ng-vkqa/mesa，通过会话变量指定 ICD、GLVND Mesa 清单、Zink DRI 和 GBM 后端目录。测试使用 NG 加载器与 adb run-as。

| 项目 | G2 | Manet |
| --- | --- | --- |
| Surfaceless EGL + Zink | Mali-G2-Ultra-NX MC16 | Mali-G2-Ultra MC16 |
| GLES 红色像素读回 | 255,0,0,255，GL 错误 0 | 同左 |
| EGL Android native fence 导出和 poll | FD 在 3 秒内可读 | 同左 |
| GBM 线性 XRGB8888 64×64 导出及导入 | 成功，stride 256 | 同左 |

独立前缀首次加载 GBM 时找不到 dri_gbm.so。设置 GBM_BACKENDS_PATH 后两套通过。两者均有设备信息查询警告，Manet 还出现队列创建 ENOTTY。

探针分开验证离屏渲染、GPU native fence 和同进程 GBM FD 往返。EGL fence 属于 GPU 完成信号，Wayland 消费端释放栅栏、跨进程 DMA-BUF 内容验证和物理屏呈现仍待验收。当前 NG APK 源码未接入 Android Wayland 合成器，设备独立包内未发现 Wayland socket。复制次数和掉帧暂无呈现数据。此轮使用测试前缀，组件安装入口仍待接入。
