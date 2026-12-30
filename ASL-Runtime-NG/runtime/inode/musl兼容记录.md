# NG 用户态兼容记录

## 本轮范围

玄戒 ARM64 独立体验包，Alpine 3.25.1，musl 1.2.6，BusyBox 1.38，apk-tools 3.0.12。发行版名只用于选择镜像、版本和图标。兼容路径由解释器、目录布局、文件属性和调用类型决定。出现冲突先按下表定位条件，保留其他系统的原路径。

| 编号 | 何时使用及原因 | 入口 | 回归要点 |
|---|---|---|---|
| MUSL-01 | ARM64 ELF 声明 musl 时不能预加载 glibc 钩子。只有 musl 的空间单独准备 NG 启动桥 | MuslBridge.java、LinuxSpace.java、go-guest.c、integrate.py | 混合 ABI 按 ELF 选择，普通 glibc 保持原入口 |
| MUSL-02 | 包脚本通过相对路径启动并含解释器参数，需按客体工作目录解析 | go-exec.c | BusyBox 安装触发器、绝对路径和参数顺序 |
| MUSL-03 | BusyBox 执行子命令先调用 setgid 再调用 setuid。玄戒应用内实测首个 SIGSYS 编号 144，退出 159 | go-exec.c | 仅真实、有效、目标 ID 三者一致时允许普通固定身份自降权，其他请求拒绝。容器继续使用独立身份表 |
| MUSL-04 | 特权程序需要可处理受保护进程的进程内 ABI | integrate.py、go-guest.c、build-musl.sh | 原版 sudo 正反密码与身份恢复，其他 set-id 继续拒绝 |
| MUSL-09 | 终端执行普通 musl 程序会过滤 glibc 预加载链，导致服务入口能创建网卡，终端却打不开设备 | go-guest.c、go-exec.c、static-ng.c | 同一终端重复创建和释放同名 TUN，普通用户核对 UID 并验证 EPERM |
| FS-01 | 普通监督任务的托管目录尚不能经调用者的 /proc/self/fd 发布匿名文件 | static-ng.c | 对可发布 O_TMPFILE 返回 EOPNOTSUPP，apk 自行回退到具名文件后原子改名。未实现完整匿名发布 |
| FS-02 | 解包 chown 后需要以 nofollow 重设 SGID | static-ng.c | linux-pam 的 unix_chkpwd 应为 0:42、02755，客体链接仍遵守 nofollow |
| FS-03 | 安装器临时修改 umask，监督器需采用调用者掩码 | static-ng.c | sudoers 0440、visudo -c、创建后恢复掩码 |
| PATH-01 | /bin 和 /usr/bin 分离时不能在 stat 时虚报另一个目录的可执行文件 | integrate.py | grep、apk 的 PATH 查找和已合并目录的发行版 |

## 体积与验收边界

镜像为 4,209,212 字节。NG 的 glibc 启动桥另取 SHA256 固定的 Debian 12 slim 层，未缓存时另下载约 26.8 MiB。仅提取 Bash、加载器、libc 和 libtinfo 至 .ng-bridge，不引用其他已安装空间，不覆盖客体 /lib。终端入口使用桥内 Bash，账号登录 shell 为 /bin/sh。软件包还要联网下载。

### MUSL-04 进程内兼容与验收

早期监督器读取受保护进程的系统调用参数时遇到 EPERM，导致 sudo 还没认证就无法加载策略插件。现在根据 ARM64 ELF 的 musl 解释器和已有的 set-id 授权策略分流。仅对通过路径、属主、模式及执行权限检查的 /usr/bin/sudo 加载 APK 内的同 ABI 模块，清除调用者 LD_*，再由主映像和 inode 复核身份。直接启动加载器时 AT_PHDR 可能指向加载器，因此通过 dl_iterate_phdr 获取主程序映射。密码、用户组策略及缓存仍由发行版 sudo 处理。客体 root 不改变 Android 身份。

构建时使用 prepare-qa.py 生成的同一批 /qa 归档，按 build-musl.sh 头部说明准备 /qa/musl-dev.deb。在 ARM64 Ubuntu 执行 bash /qa/build-musl.sh，校验通过后将 /qa/ng-musl.so 作为 jniLibs/arm64-v8a/libng-musl.so 与同批 hook 一起打包。仅在临时目录处理 ABI 差异。

玄戒体验包存量空间和独立包 dev.asl.ng.muslqa 全新空间均在应用终端验证。新包在线下载、导入、安装工具、创建普通用户一次完成，无需手动 apk fix。系统版本 3.25.1。普通用户 UID/GID 1000，属于 wheel。sudo -k id 首次输入错误密码提示 Sorry, try again，重试创建时的密码得到 UID/GID 0。随后 id 恢复 1000，sudo -k 后 sudo -n id 拒绝无密码执行。

范围限于 NG 默认终端。普通 musl 程序仍走监督器，未放开任意 set-id 文件。嵌套 BusyBox shell、非管理组、其他 musl 系统尚未完成同等验收。

### MUSL-09 普通终端的 TUN 兼容

早期验收通过 `startMuslService` 启动探针，遗漏了从终端执行程序的路径。终端的 Bash 使用 glibc，不能把它的预加载库原样交给 musl。普通 musl ELF 仍由原监督器处理文件、进程及身份。只有带空间网络端点的常规会话，才给 musl 加载器追加独立的 `libngtun.so`。监督器将客体只读名称 `/run/asl-runtime/libngtun.so` 映射到 APK 启动器旁的同名库，不向根镜像写入文件。再次执行 ELF 或带解释器的脚本时，保留原始参数和 BusyBox 子命令名。

网卡申请沿用客体 `geteuid()`。此处不授予用户新权限，不改变 Android 的 UID、网络或 VPN 设置。容器网络、独立挂载视图及受限进程沿用各自原有处理。验证时分别使用普通账号和管理终端，核对打开设备时服务仍空闲、普通账号申请失败、管理终端在复制描述符后保留网卡、最后一个描述符关闭后回收并可重建。测试入口位于独立验收包的 `TunTrialActivity`，不能以单独服务启动的结果代替真实终端。

## 下一批兼容验收

- [x] NixOS，已核对 ARM64 镜像和 Nix store 链接，系统激活待实现
- [ ] Gentoo，验证 stage3、工具链和包管理，区分 libc 类型
- [x] Chimera Linux，已复测 musl 和非 BusyBox 工具链，仓库缺 sudo
- [x] OpenWrt，用户空间、opkg、普通用户与 sudo 通过
- [ ] 后期单独调研 OpenHarmony 的系统服务及 ABI 需求，暂不列入 Linux 镜像安装清单

## 第二批 ARM64 真机记录

在玄戒 M367FC 使用独立包 dev.asl.ng.muslqa 和 dev.asl.ng.rootfsqa。列表中的容量只计压缩根镜像。以下没有桌面验收。

- MUSL-05：Chimera 和 OpenWrt 的 shadow-utils 通过外部监督器写回 passwd 或 group 时失败。对照试验中相同工具走进程内 ABI 能正常写回。LinuxSpace.startAccountTool 仅供账号管理使用，保留原版命令和密码管道。其余进程分派不变。OpenWrt 使用此路径创建 wheel；无 sudo 的新空间不自动授予其他工具的管理权限。
- Chimera Linux 20261103 full：下载、导入、创建普通用户和终端通过。进程内测试账号已占用 1000，第二个普通账号实际 UID 1001，家目录 /home/ngtrial。主仓库及 user 查询未发现 sudo，终端返回 command not found。未将 doas 冒充 sudo。
- Gentoo arm64 stage3 OpenRC 20261227 使用 glibc，加载器及 libc 位于 usr/lib64。首轮下载、导入、UID 1000 和终端通过，镜像未预装 sudo。2026-12-29 已改用通用 glibc 启动流程，Portage 签名二进制包和普通用户 sudo 正误密码均已复测，详见[扩展回归](三发行版回归.md)。
- ROOTFS-02：仅新镜像且 /var 为指向 /tmp 的链接时将其物化为持久目录，避免元数据随临时目录丢失。此布局下 /var 与 /tmp 不再互为别名。备份恢复不走此分支。
- OpenWrt 24.10.5 armsr armv8：第二个独立包冷装完成。opkg 先建立锁目录，签名校验保留。UID 1000，wheel 999，sudo -k id 错误密码拒绝，正确密码得到 UID/GID 0。
- LuCI 探索：独立包在回环地址启动 ubusd、rpcd、uhttpd，电脑通过 ADB 转发验证。无 procd 时模板读取 system.board 返回空对象，页面 HTTP 500。临时 rpcd 只读脚本从 uname 与 UCI 读取信息后，登录页返回 HTTP 403，CSS 200，Edge 能显示登录框，但有 SessionError。没有验证登录后的管理功能或局域网访问，不默认启动服务。
- NixOS 26.05：在平板下载 Linux Containers ARM64 20261228_01:02 rootfs.squashfs，280981504 字节，SHA256 为 6ef7ad67bccde1526eb52926c640070f660087bb1285ee164096b31a57a17fb1。rdsquashfs 确认 /sbin/init 指向 Nix store 的系统闭包，无预建 /etc、/bin。需要独立的 SquashFS 导入及激活流程，暂只预览。未将 Nix 包管理器环境标为 NixOS。

## OpenWrt 24.10.5 正式包局域网复测

- MUSL-07 使用 accept4 零标志接收连接。MUSL-08 将 musl 1.2.5 的 glob 和 globfree 一起编入桥，确保 rpcd 枚举客体 ACL。构建时按 build-musl.sh 内的地址与校验值准备 /qa/musl125.tar.gz。
- ASL2 用常驻线程创建受监督服务，避免启动任务结束时触发 SIGHUP。当前服务仅加载 file 和 ucode 插件，避免无路由器邻居表时 getHostHints 导致 rpcd 崩溃。部分系统指标和网络功能不可用。
- 看板首次启动在 root 密码为空时要求设密，已有密码直接启动，锁定账号不自动解锁。改密使用 LuCI 管理页面。仅可信 Wi-Fi 使用 HTTP 18080，保留 HTTPS 18443。
- 玄戒正式包已有密码空间通过电脑 Edge 直连 HTTP 登录、刷新、进入管理设置和注销。看板停止后三个服务均退出，重新启动后使用原密码重新登录成功。未使用 ADB 转发。本轮未重建空密码空间。
