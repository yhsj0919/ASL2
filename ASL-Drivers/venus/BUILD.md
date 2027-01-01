# Venus 独立驱动

从 0.2.17 起，正式版和独立验收包均可在空间的图形渲染设置选择 Venus，重新启动应用或桌面生效。两个空间可同时使用不同驱动。每包只保留一份 Venus 26.3.2，版本随包更新。现有空间默认设置不变，自动模式仍优先选择设备直连驱动。

NG 在启动时校验 Android Vulkan 特性、宿主组件和驱动清单。每个选择 Venus 的图形进程树独占一个 vtest 服务和监听地址。使用已有的授权显示目录，客体只接收目录别名，不改发行版的全局配置。程序自带的 Vulkan 驱动或软件渲染不会额外启动 Venus。正常退出及启动失败都由图形租约关闭服务。

## 离线准备

从仓库根目录执行 [prepare-venus.py](prepare-venus.py)。脚本只在 `ASL-Drivers/.stage/venus` 下生成打包输入。已有暂存与预期不同会报错，避免混装。可以从同批验收 APK 恢复，也可以读取以下留存材料。源码仓库不包含这些二进制文件。

| 组件 | 输入与选择依据 |
| --- | --- |
| Android ARM64 | `ASL-Runtime-NG/archive/ASL2/app/src/main/jniLibs/arm64-v8a/` 内的 libvirgl_test_server、libvirgl_render_server、libvirglrenderer、libepoxy。vtest 需支持 `RESOURCE_IMPORT_DMABUF`。 |
| Linux ARM64 Mesa 26.3.2 | 同一归档的 `assets/runtime/gpu/venus/libvulkan_virtio.so`。支持 vtest、libudev 和真实同步文件。在旧版 Chrome 融合验收中使用过。 |
| 共享 Mesa | 用 [构建脚本](../g2/build-scoped-gallium.sh) 在 ARM64 Linux 构建 Gallium。用 [重组工具](../g2/repack-icd.py) 替换基线包中的 Gallium，保留 G2 ICD 和其他依赖。正式版和独立验收包均使用这份共享组件和配套摘要。 |

当前 ICD 依赖 glibc 2.38 及以上版本。清单中的 Vulkan 1.4.363 是实例接口版本，硬件实际支持的版本以应用枚举结果为准。

```powershell
# 将已构建的 libgallium-26.3.2.so 放入 .stage/venus，基线组件保持原样
python ASL-Drivers/g2/repack-icd.py --gallium ASL-Drivers/.stage/g2/ng-space-driver.bundle .stage/venus/libgallium-26.3.2.so .stage/venus/shared.bundle
# 其他目录可指定 --archive <app/src/main> 和 --mesa <共享组件>
python ASL-Drivers/venus/prepare-venus.py

# 或从此前保留并包含相同制品的 APK 离线恢复
python ASL-Drivers/venus/prepare-venus.py --from-apk saved-acceptance.apk

# 在已有 NG 和共享图形输入的构建机上启用 Venus，随后只读检查实际打包文件
& ./ASL2/gradlew.bat -p ASL2 --offline "-PngApplicationId=dev.asl.ng.acceptance" "-PngVenus=true" "-PngTurnip=true" "-PngVideoAudit=false" :app:assembleDebug
python ASL-Drivers/venus/prepare-venus.py --verify-apk ASL2/app/build/outputs/apk/debug/app-debug.apk
python ASL-Drivers/turnip/verify-apk.py --inputs ASL2/app/build/outputs/apk/debug/app-debug.apk
```

[sha256sums.txt](sha256sums.txt) 锁定一份客体 ICD、四份 Android 宿主库、驱动清单、共享组件和摘要。APK 核验按完整文件比较，缺件、重名、额外版本、重新 strip 或换成同版本的其他构建都会失败。上面的 Turnip 开关用于同时带入共享的 Vulkan 回读探针。正式构建使用相同的已验收驱动输入，不打包探针。执行 `ASL2/qa/verify-release.py` 会独立核对两个 APK 中的 Venus、共享 Mesa 和其他组件。

## 玄戒问题记录

在 KDE 下首轮出现重复的 `drmPrimeFDToHandle: Operation not permitted`。Zink 对可导入 DMA-BUF 的原生 Android 渲染节点请求了 DRM GEM 句柄。现在[补丁](../g2/zink-render-only.patch)先比对文件描述符和原生字符设备的设备号，确认是 Mali 或 KGSL 节点时走已有的文件描述符路径。真实 DRM 节点沿用原行为。此修改不绕过同步栅栏，也不保证所有窗口都走直出。

## 独立包复测

仅限拥有系统 DUMP 权限的测试端调用 [VenusTrialActivity](../../ASL2/app/src/acceptance/kotlin/dev/asl/ng/VenusTrialActivity.kt)。先退出独立包正在使用的桌面和窗口，保留现有空间。首次 `select` 前自动记下原来的空间驱动，覆盖安装或应用重启后仍可执行 `restore`。

1. 指定已初始化的 Ubuntu 空间编号，用 `--es test select --es driver venus` 选驱动。可选 `g2` 或 `manet` 对照。`--es test inspect` 只读当前选择。
2. 用 `--es test probe` 进行 Vulkan 传输和回读，检查 NGFusion 的设备名、数据校验及 NGGuest 退出码。用 `desktop` 和 `stop` 启停测试桌面。运行中可在另一空间执行探针，检查前一个 KWin 的 PID 和 ICD 映射不变。
3. 运行 `DesktopTrialActivity --es test bench-tools --es distro ubuntu` 时只在 Ubuntu 51 的新临时目录解包 glmark2。使用 NG_BENCH 给出的目录名，例如 `ngbench.XXXXXXXX`，不要带路径。回到 VenusTrialActivity，以 `--ei space 51 --es test score --es bench <目录名>` 跑 1920×1080 全套 33 项。把 `score` 换成 `bench` 可连续运行 24 秒的 build VBO 场景。保留正常呈现策略。
4. 内屏点亮并确认融合窗口在前台后，在固定场景开始约 2 秒时运行 `python ASL2/qa/desktop_present.py <标签> --serial <设备> --fusion --seconds 12`。采集时保持相同画面方向和前台窗口。直出图层核对 TX 和 DisplayFrame，宿主合成图层核对 SurfaceView 的 SurfaceFlinger 时间戳与 DisplayFrame。后者不推算提交丢弃数。两个通道均须逐帧匹配。
5. 等测试退出，分别对使用过的空间执行 `--es test restore`。核实原选择生效、服务和试验探针已回收，再仅清理本次创建的 glmark2 临时目录。
