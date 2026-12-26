# ASL Runtime NG 文档中心

**玄戒 Ubuntu 26.04 的空间管理、融合窗口和可选 KDE 已有真机验收。** 目标是通过共享 Android 内核的原生 Linux 空间，让平板承担日常生产力工作。首发以玄戒真机为基准，高通和联发科后续扩展。

日常跟进可直接勾选[开发验收清单](docs/开发验收清单.md)。开发总纲见[完整开发计划](docs/完整开发计划.md)，阶段验收条件见[分阶段执行计划](docs/分阶段执行计划.md)，真机记录见[开发进度](docs/开发进度.md)。

## 文档导航

- **产品与架构**　[产品定位与总体规划](docs/产品定位与总体规划.md) · [核心架构设计](docs/核心架构设计.md) · [Runtime接口规范](docs/Runtime接口规范.md) · [驱动与组件规范](docs/驱动与组件规范.md) · [Linux空间管理](docs/Linux空间管理.md) · [多空间首页](docs/ASL首页和多空间交互.md)
- **玄戒实测**　[本机 Docker、Compose 和 JVM](docs/玄戒Docker兼容验收.md) · [Docker 组件材料](../ASL-Components/docker/README.md) · [浏览器播放与启动](docs/玄戒浏览器视频帧率.md) · [NPU 可行性](docs/玄戒NPU可行性.md)
- **来源与迁移**　[上游依赖清单](docs/上游依赖清单.md) · [补丁迁移台账](docs/补丁迁移台账.md) · [可复用资产清单](docs/可复用资产清单.md) · [缺失的构建材料](docs/缺失的构建材料.md)
- **设备与验收**　[硬件兼容矩阵](docs/硬件兼容矩阵.md) · [性能基准规范](docs/性能基准规范.md) · [应用兼容测试](docs/应用兼容测试.md) · [历史问题与回归](docs/历史问题与回归.md)
- **交付与维护**　[构建与发布规范](docs/构建与发布规范.md) · [架构决策记录](docs/架构决策记录.md) · [开发进度](docs/开发进度.md)

## 历史材料与现有入口

- [ASL2 功能迁移清单](archive/ASL2/MIGRATION.md) 继续记录现有产品。NG 状态仅在开发进度中维护。
- ASL2 组件说明　[Shroot](archive/ASL2/dependencies/shroot/README.md) · [XWayland](archive/ASL2/dependencies/xwayland/README.md) · [Venus](archive/ASL2/dependencies/gpu/VENUS.md) · [PulseAudio](archive/ASL2/dependencies/pulseaudio/README.md) · [mpv](archive/ASL2/dependencies/media-codec/mpv/README.md) · [Chromium X11 实验](archive/ASL2/dependencies/chromium-x11/README.md)
- 旧 ASL　[项目说明](archive/ASL/README.md) · [迁移记录](archive/ASL/docs/alr-migration.md) · [依赖](archive/ASL/docs/dependencies-and-patches.md) · [旧补丁索引](archive/ASL/docs/patch-index.md) · [图形](archive/ASL/docs/graphics-validation.md) · [视频](archive/ASL/docs/video-driver-checklist.md) · [容器](archive/ASL/docs/docker-compatibility.md) · [CLI](archive/ASL/docs/codex-cli-compatibility.md)

本页及专题的本地材料链接均指向 NG 内部。迁移时连同 archive 一起复制并校验。历史成绩只能作为对照。方案变化更新决策记录，技术细节维护在对应专题。
