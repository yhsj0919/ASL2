# 玄戒 NPU 免 Root 可行性

[验收清单](开发验收清单.md#阶段-8--npu-接入) · [独立探测器](../../ASL-Drivers/npu/probe.c) · [验收包入口](../../ASL2/app/src/acceptance/kotlin/dev/asl/ng/NpuTrialActivity.kt)

本次只做前期可行性调查。真机日期 2026-12-27，玄戒 O3 平板 M367FC，Android 17（SDK 37），系统 OS4.0.21.0.XBMCNXM。独立调试包 `dev.asl.ng.acceptance`，target 35，普通应用 UID 10297。应用在自己的 `:npu_qa` 进程执行，未授予系统身份。设备上没有运行来自小爱的代码副本。

## 判断与证据

现有固件允许普通应用加载厂商 XNN 运行库。直接创建设备时，驱动被 Android 访问策略拒绝。NG 应报告“驱动存在，设备访问受限”，不可将其列为可用硬件推理后端。通过公开 NNAPI 只发现 CPU。未找到面向任意第三方应用的玄戒模型编译器及相应的本地推理授权流程。此结论只覆盖这台平板当前固件、此应用身份和下列入口。

| 测试 | 实际结果 | 能说明什么 |
| --- | --- | --- |
| 公开库清单和可见性 | `/vendor/etc/public.libraries.txt` 列出 `libxnn_runtime.so`。同一应用未声明时 `dlopen` 报库不存在，添加可选声明后加载成功 | 缺声明会挡在动态加载阶段 |
| XNN ABI | 运行库 765352 字节，107 个 Xnn_ 导出，`Xnn_GetSdkVersion()` 返回 2.1.7 | 有设备、内存、流和计划反序列化相关接口。未确认任意 ONNX 或 TFLite 模型可直接载入 |
| 两次独立冷启动 | 均创建日志对象，默认设备索引 0。底层日志含 `open hpc-cdev driver failed, error code Permission denied`、UMD 状态 2、XNN 错误 6，返回空设备 | 首轮同一 UID、同一时刻的 AVC 为 `untrusted_app_34 → npu_device` 的字符设备 read 被拒绝，`permissive=0`。失败发生在模型加载之前 |
| Android NNAPI | 每轮仅枚举到 `nnapi-reference`，类型 2（CPU）。指定该设备执行四元素 FP32 ADD，得到 `[3,-2,7,8]`，逐字节核对通过 | 是实际执行的 CPU 基线，未发现可指定的 NPU。没有硬件延迟、吞吐或功耗数据 |
| 设备之后的测试 | 设备创建失败，未进入流同步及 4096 字节缓冲读回 | 这些分支尚未验收，即使读回成功仍须用固定图验证模型执行 |

已核对的运行库 SHA-256 为 `fb7c9eb14927e436ed3f417ca22626a6bad9df0baafc65a6b2535fa48c4613f4`，Build ID 为 `f1830ab866f7787a7cb78634fa065f94`。未声明时的验收 APK SHA-256 为 `0c04446843e2a28a320fb0693eda9c9c5bf7a0f509d50d3092cac1ec17a2bb78`，添加声明的对照包为 `538cc245a88d8194d6bc24781775c8c33e756edae0e66040c65dc7aae48f66bd`。后续集成包的哈希会随其他功能变化。

Android 的[厂商库声明](https://developer.android.com/guide/topics/manifest/uses-native-library-element)和[原生库命名空间](https://source.android.com/docs/core/permissions/namespaces_libraries)决定应用能否加载库。[SELinux 强制访问控制](https://source.android.com/docs/security/features/selinux)独立约束设备节点。客体 root、换发行版、改设备节点名字均不改变宿主应用的 SELinux 身份。[NNAPI 说明](https://developer.android.com/ndk/guides/neuralnetworks)已标注废弃，保留作设备枚举和基线。执行时用[指定设备编译接口](https://developer.android.com/ndk/reference/group/neural-networks)，避免把隐式回退算作 NPU。

## 小爱和系统 AI 服务

只读核对本机安装包的清单、库依赖及与推理相关的接口引用，未读取个人数据、提取认证材料、调用未公开服务或复用厂商模型。

- `com.miui.voiceassist` 8.2.100.12415 的清单及所查 DEX、ARM64 库中能看到 MNN、系统 AI 服务和 AICR 引用，未发现可直接复用的 XNN 入口。动态下载或按需载入的部分不在本次结论内。
- `com.xiaomi.aiservice` 4.2.17_7dc5946_261029_cn 声明可选的 `libxnn_runtime.so` 和 `libxnn.so`。其公开清单含 AI 写作、模型管理和文本能力。清单中的可见服务或普通级别权限不能证明可上传任意计算图，也不能保证某次请求会在本机 NPU 上执行。
- 核对[小米公开系统能力目录](https://dev.mi.com/xiaomihyperos/ability)、[Agent 平台](https://dev.mi.com/xiaomihyperos/announcement/detail?id=41)和[小米 MACE](https://github.com/XiaoMi/mace)。本轮未确认面向普通安装包的玄戒通用张量接口。模型服务、智能助手接入与通用计算驱动分别评估。

## 后续选择与复测

1. 优先争取厂商正式的普通应用 SDK、受支持的系统推理服务、模型转换工具和输出校验样例。核对支持的固件及应用准入，要求有可验证的执行后端。只有文本或图像能力时单独发布该能力。
2. 在条件满足前，ASL 不显示可启用的玄戒 NPU。CPU 或已有 G2 计算能力可单独评估，不能计入 NPU。无需给每个 Linux 空间装一份 Android 运行库。
3. 获得支持后，独立驱动持有设备及运行时。NG 管按空间的发现、能力状态、只读或可写缓冲、同步、取消和回收，ASL 管选择和授权。先验证一张固定计算图的数值、设备执行证据和回退，再测并发和异常退出。
4. 在仓库根目录执行 `ASL-Drivers/npu/build-qa.ps1`。在 ASL2 目录用 `gradlew.bat --offline -PngApplicationId=dev.asl.ng.acceptance :app:assembleDebug` 构建。仅验收包编入探测代码和可选声明。通过 `run-as dev.asl.ng.acceptance` 在应用缓存中创建一次性空文件 `cache/allow-npu-trial`，启动 `dev.asl.ng.acceptance/dev.asl.ng.NpuTrialActivity`，按本次 PID 读取 NGNpuQA 和对应错误。正式应用没有这个入口。新固件须重新核对 ABI 和库哈希，匹配失败只枚举 NNAPI 和测试动态加载。

界面及运行时集成仍排在最后阶段。由于设备创建在 Android 宿主侧失败，本轮未在三个发行版里重复同一个宿主调用。
