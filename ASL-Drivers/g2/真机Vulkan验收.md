# 玄戒 Vulkan 提交验收

玄戒 M367FC，NG Ubuntu 26.04.1 ARM64，独立验收包空间 29。使用归档中的 G2 和 Manet 预编译 ICD，从 ADB run-as 通过 NG 加载器执行。探针独立编译，依赖放在验收空间的临时目录。

每轮提交 120 次 1 MiB vkCmdFillBuffer，逐次等待 fence、失效映射缓存并核对全部 262144 个字。前 20 次预热，记录后 100 次提交到 fence 完成的平均耗时。此时间包括驱动和线程调度开销。

| 顺序 | ICD | 设备 | 平均耗时 | 数据核对 |
| --- | --- | --- | ---: | --- |
| 预跑 | G2 | Mali-G2-Ultra-NX MC16 | 3.205 ms | 通过 |
| 1 | G2 | Mali-G2-Ultra-NX MC16 | 2.491 ms | 通过 |
| 2 | Manet | Mali-G2-Ultra MC16 | 2.788 ms | 通过 |
| 3 | Manet | Mali-G2-Ultra MC16 | 2.677 ms | 通过 |
| 4 | G2 | Mali-G2-Ultra-NX MC16 | 2.804 ms | 通过 |

Manet 两轮均记录 CS_QUEUE_GROUP_CREATE 返回 ENOTTY，仍完成全部提交。此负载的耗时接近，桌面渲染、上屏和 DMA-BUF 需另测。G2 为玄戒主线，Manet 保留同条件对照，Venus 保留为兼容备选。
