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

最初只读核对本机安装包的清单、库依赖及与推理相关的接口引用。随后在独立包里追加了系统类可见性检查和对外导出服务的绑定验证。未读取个人数据、提取认证材料、提交推理请求或复用厂商模型。

- `com.miui.voiceassist` 8.2.100.12415 的清单及所查 DEX、ARM64 库中能看到 MNN、系统 AI 服务和 AICR 引用，未发现可直接复用的 XNN 入口。动态下载或按需载入的部分不在本次结论内。
- `com.xiaomi.aiservice` 4.2.17_7dc5946_261029_cn 声明可选的 `libxnn_runtime.so` 和 `libxnn.so`。其公开清单含 AI 写作、模型管理和文本能力。清单中的可见服务或普通级别权限不能证明可上传任意计算图，也不能保证某次请求会在本机 NPU 上执行。
- 核对[小米公开系统能力目录](https://dev.mi.com/xiaomihyperos/ability)、[Agent 平台](https://dev.mi.com/xiaomihyperos/announcement/detail?id=41)和[小米 MACE](https://github.com/XiaoMi/mace)。本轮未确认面向普通安装包的玄戒通用张量接口。模型服务、智能助手接入与通用计算驱动分别评估。

## 反射和服务连接复查

普通应用能反射看到 Android 的 `OnDeviceIntelligenceManager` 类和查询版本、列举功能、处理请求等方法。平台的 `USE_ON_DEVICE_INTELLIGENCE` 属于签名或特权权限，当前包未获得。Android 34 至 37.2 的本机公开 SDK 桩中均未找到该类。验收只读取类和权限信息，不调用受保护的方法。参见 [Android 非 SDK 接口说明](https://developer.android.com/guide/app-compatibility/restrictions-non-sdk-interfaces)。

独立包曾按系统清单申请普通权限 `AI_ABILITY`，授权状态从未授予变为已授予。用真实应用身份对系统公开声明的服务做了绑定测试，未发送业务事务。核心与模型管理的回调均为 [onNullBinding](https://developer.android.com/reference/android/content/ServiceConnection#onNullBinding(android.content.ComponentName))，没有可用的 Binder。第三个服务在系统创建实例时抛出 `InstantiationException`。真机时间 01:36:40 和 01:36:42 记录到小米 AI 服务两个进程退出，后一次为系统自动重试。测试进程超时后解除绑定。不能把绑定请求被接受算作模型接口可用，也不能仅凭这条异常推断访问控制原因。

已移除主动绑定代码及相关权限。复测的只读验收包 SHA-256 为 `da4dd4864757cbd2919c94bd501ce52eb0ab3918e52f25e295193de4e80db77e`。复测时该权限为未授予，未见新的服务崩溃。现有验收入口用一次性标记 `cache/allow-npu-discovery` 和布尔参数 `discovery=true` 只检查系统类、权限、已知包清单和可选库，不会启动厂商服务或创建 XNN 设备。原来的直接探测单独保留。

收尾时只读查询 `pidof com.xiaomi.aiservice` 两次均返回 5323，服务进程已再次运行。未再次绑定，未调用业务接口，未验证全部功能是否恢复。已从后续验收包撤去临时申请及绑定操作。

## GitHub 项目与不同芯片的边界

| 路线 | 可借鉴的部分 | 这台玄戒 O3 的判断 |
| --- | --- | --- |
| [玄戒 O1 的普通应用测试](https://github.com/FPR0411/xring-o1-npu-call-path/tree/d85153929f64de44b397a361e5222bd5b9f7877a) | 固定输入、逐次核对输出、明确硬件归属证据 | O1 报告使用的 `libxnn.so` 和 `libSEGModel.so` 在当前 O3 普通应用中即使声明为可选也均加载失败。前者存在于 vendor 分区，公开列表中可见的是另一个库 `libxnn_runtime.so`。 |
| [燿识 O3 实验](https://github.com/wdmhydw/yaoshi-android/blob/431efa8195b0c30b713944978dcfe696329d7db7/docs/research/xring-o3.md) | 对比同一层的 CPU、NPU 数值和含打包、同步、读回的总耗时 | 项目要求测试 shell 已具备相应访问权，不能据此认定普通 APK 可用。其单层数据不能代替 ASL 真机整模型测试。 |
| [LiteRT 的 NPU 后端](https://ai.google.dev/edge/litert/next/npu) | 固定模型、编译和调度分开，核对实际执行后端 | 当前支持列表未给出玄戒的通用编译和调度入口，不能用 CPU 或 Vulkan 的耗时推算。 |
| [高通 AI Engine Direct](https://www.qualcomm.com/developer/software/qualcomm-ai-engine-direct-sdk) | QNN 提供模型图、设备、后端、上下文与执行接口 | 高通分支可单独验证 HTP，须实测目标机的 [FastRPC、系统驱动与固件](https://www.qualcomm.com/developer/blog/2026/10/how-ai-models-reach-hexagon-npu-qairt-fastrpc-hexagon-explained) 是否支持普通应用。不能把高通支持结论套到玄戒。 |

## 后续选择与复测

1. 优先争取厂商正式的普通应用 SDK、受支持的系统推理服务、模型转换工具和输出校验样例。核对支持的固件及应用准入，要求有可验证的执行后端。只有文本或图像能力时单独发布该能力。
2. 在条件满足前，ASL 不显示可启用的玄戒 NPU。CPU 或已有 G2 计算能力可单独评估，不能计入 NPU。无需给每个 Linux 空间装一份 Android 运行库。
3. 获得支持后，独立驱动持有设备及运行时。NG 管按空间的发现、能力状态、只读或可写缓冲、同步、取消和回收，ASL 管选择和授权。先验证一张固定计算图的数值、设备执行证据和回退，再测并发和异常退出。
4. 在仓库根目录执行 `ASL-Drivers/npu/build-qa.ps1`。在 ASL2 目录用 `gradlew.bat --offline -PngApplicationId=dev.asl.ng.acceptance :app:assembleDebug` 构建。仅验收包编入探测代码和可选声明。通过 `run-as dev.asl.ng.acceptance` 在应用缓存中创建一次性空文件 `cache/allow-npu-trial`，启动 `dev.asl.ng.acceptance/dev.asl.ng.NpuTrialActivity`，按本次 PID 读取 NGNpuQA 和对应错误。正式应用没有这个入口。新固件须重新核对 ABI 和库哈希，匹配失败只枚举 NNAPI 和测试动态加载。

界面及运行时集成仍排在最后阶段。由于设备创建在 Android 宿主侧失败，本轮未在三个发行版里重复同一个宿主调用。
