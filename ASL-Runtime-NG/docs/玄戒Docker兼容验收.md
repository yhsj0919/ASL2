# 玄戒本机 Docker 兼容验收

## 暂停记录

暂停基线为 `e9d870a`。默认保留 VFS，native 作为独立验收后端。三套空间已完成同一 Dockerfile 的冷热构建和产物运行，详见[实测数据](开发进度.md)。恢复开发时按以下顺序推进，其他未验项仍见[阶段 5 清单](开发验收清单.md#docker)。

1. 复现 BuildKit 会话告警 `only one connection allowed`，对齐构建返回、连接关闭和引擎退出时间，检查连续构建和资源回收。
2. 在 native 复测默认网络、Java、Compose、SSH、复杂挂载及异常恢复。此前两端显式传入 `--network=host`，仅默认 VFS 做过完整应用组合回归。
3. 分开计时导出与解包，跟踪快照回收。换序重复测量，比较磁盘峰值和清理后残留。原记录每个空间只测一轮，先 native 后 VFS。
4. overlayfs 在本机免 Root 下挂载受拒，FUSE 不可读。若重启用户态方案，先验证首次写复制、白化删除、目录遮蔽、只读下层和中断恢复，再评估是否值得接入。

复测先用玄戒独立包 Ubuntu 26.04，再回归 Debian 13 和 Fedora 43。按[组件说明](../../ASL-Components/docker/README.md)核对 `build-storage` 与 `image-restart` 日志，结束后清理验收缓存。

## 当前能力边界与验收口径（2026-12-27）

本表汇总本机已检查的路径。下方保留历次实测，冲突项以此表为准。未执行的组合不能从单个成功案例推定通过。

| 范围 | 已实现与实测 | 边界与待测 |
|---|---|---|
| 构建入口 | 本地 Docker 29.9.3、VFS、原版 BuildKit，docker build 和 docker compose build 无需手写网络参数，不使用经典构建器 | 依赖 NG 的 CLI/Compose 入口、监督器、私有 OCI 工作者与网络服务。原版 CLI 直连、buildx 独立构建器、远端、Compose stdin、up --build 和自定义上下文不在本轮保证内 |
| 默认构建网络 | NG 适配入口在本地默认构建时为 BuildKit 选择 host 传输，私有 OCI 父进程为联网的 RUN 注册 NG 默认网桥成员和独立 DNS、路由视图，生命周期跟随子进程。构建内解析 example.com 并连接 TCP 443 | Android 未创建内核网桥。Compose 的网络默认值在内存中的配置副本补入。显式参数和自定义构建器不应被重写。逐条 RUN 网络选择和外部参数的优先级组合尚未全测，隔离要求严格时不使用本地适配 |
| 运行目录 | WORKDIR /sample/work，COPY 相对目标，Java 从工作目录读文件。普通容器继承该工作目录，镜像内查找链接 | 仍需绝对 OCI cwd。已验证相对 PATH、./bin/pwd、readlink 和 find 恢复目录。深层链接、跨挂载 cwd 和复杂脚本未穷尽 |
| 普通只读卷和元数据 | 三套空间验证 Docker -v 卷名:/store:ro，拒写、拒删、拒 chmod，test -w 为假。重挂可写，跨卷 mv 和 sed -i 保留 0640 | 普通目录卷按最长目标匹配。user.* 和 POSIX ACL 由 NG 代理。文件能力仅以客体元数据保留，禁止提升 Android 权限 |
| VFS 属性归档 | NG 适配版 dockerd 29.9.3，带 ACL、security.capability v2 和二进制 user.* 的两层镜像经 save/load 保留各层差异，export/import 保留最终值 | 不对未适配引擎承诺属性保真。SETFCAP 只管理客体属性，no-new-privileges 保持开启。未验 v3 根身份映射和全部写入清除规则 |
| 特殊挂载 | BuildKit 临时文件属性读写、列举、删除，secret 和单文件绑定属性拒写 | tmpfs 属性存于客体内存 inode，单 inode 合计上限 256 KiB。普通容器支持默认 ACL、命名用户和掩码，未穷尽多用户及跨目录组合 |
| 递归传播 | 授权的客体目录绑定支持 rbind、rshared、rslave、rprivate 及卸载，默认容器拒绝 | 同一监督器中对同一目录卷显式设共享的容器也可传播。每容器最多 16 项，未实现跨监督器、宿主传播或 Docker 任意 bind-propagation 组合 |
| 受限目录解包 | Ubuntu 26.04，verify-dir-mode.sh 验证父目录 0000、子目录 0555 导入及导出，dockurr/windows ARM64 各层拉取成功 | 仅覆盖已测解包路径，fchmodat2 其他形式依赖调用方回退 |
| 容器 init 与进程信息 | tini -s 使用内核子回收与自身进程组。容器读同任务树 status，容器外 /proc/1/status 返回 ENOENT。只读 mountinfo、mounts 和 statfs 支持查询普通卷 | 部分字段与文件系统类型，未覆盖所有虚拟挂载。CPU 拓扑仍不全 |
| ARM64 虚拟化（已终止） | 历史实验 以镜像内 QEMU 11.1 TCG 启动 UEFI，QMP running，TianoCore 画面确认 | 未直接获得 KVM。AVF 测试和容器 QEMU 是独立路径。上游 WebSocket 初始化、find 工作目录恢复仍受限 |
| 构建挂载 | 同一 RUN 同时绑定上下文目录并挂载 cache。javac 读取绑定源，Java 对只读挂载新建文件得到 EROFS。CLI 写缓存、Compose 校验内容完全相同 | 完整构建使用本地 VFS。每作业最多 16 个卷，目标短于 128 字节，构建允许目录下嵌套，拒绝重复目标和以文件为父挂载，点开头、空白及特殊路径受限。以下分项沿用这些限制。 |
| 文件 bind | 按 [BuildKit 子路径处理](https://github.com/moby/buildkit/blob/master/executor/oci/spec_linux.go#L306-L345) 保留只读文件引用，核对源码内容与写入拒绝 | 限本机 VFS。未验 rw、复杂符号链接或其他快照后端 |
| secret 与用户 | USER 1011:1012 的属主和主组权限、具名 qauser 的附加组 2020 读取 0040 成功，组 2021 被拒。支持通过受管的可写快照 FD 只读重开账户文件 | NG 构建作业最多 32 个附加组。未覆盖 ACL、所有 FD 接口或镜像层取证，仅用合成凭据 |
| 异常恢复 | 步骤 halt(42) 与独立包进程树强停分别验收。恢复后重新获得 locked 缓存并读回检查点，旧 secret、内存文件不可见。引擎启动时确认旧端点已失效，核对记录与配置摘要，清理该执行器的空根目录、配置和关联 hosts 文件 | 验证应用宿主强停，不等于突然断电。未记录、配置变更、非空根目录保留。未验证磁盘损坏与指令级断点续跑 |
| SSH | Unix socket 转发身份列表和签名，Java 通过公钥验签。测试代理仅用进程内临时 Ed25519 密钥签固定消息 | 未接触用户密钥，未测远程登录、多代理和交互确认 |
| 嵌套挂载 | 只读 /tree 下建可写 cache，内含只读文件与 tmpfs。相对路径和跨卷原子改名拒绝通过 | 未遍历复杂链接与全部目录枚举组合 |
| native 快照 | 独立 containerd 命名空间 prepare、写入、commit、view、只读挂载拒写、卸载回收 | 另起 dockerd 走 native 导入并运行，默认仍为 VFS。三空间通过 native BuildKit 冷热构建和运行读回。显式使用 host 传输，未验 native 全量 Compose 和中断恢复。overlayfs 挂载受限，详见[开发进度](开发进度.md) |
| tmpfs 数据页 | 64 KiB 跨文件限额。写入前用 KEEP_SIZE 预分配，4 个线程写不同文件争用 64 KiB，连续 6 轮每轮仅一次成功。共享可写映射触碰首尾字节，读回末字节，另一个文件新增页得到 ENOSPC | ARM64 glibc 普通共享映射通过 userfaultfd WP 按首次写页计费。静态、直接系统调用、特殊映射或缺少内核特性时仍保守预留。未覆盖映射后提权写入、存活映射被打洞、已删除仍打开的文件、短写回退或所有竞态。失败的系统调用可能留下预分配页 |
| tmpfs inode 与目录 | 256 个 inode 包含根目录、一个子目录、一条符号链接和 253 个文件，满额 ENOSPC，删链接后能新建。两路目录流各读 80 个长名称 | OCI 支持 nr_inodes。实测走 NG 空间默认值，未把它作为 Dockerfile 新参数。按可见目录项计数，硬链接及打开后删除的生命周期未完整覆盖 |
| 掉电恢复模拟 | 写临时记录、同步、改名发布，同步执行配置和父目录。强停验收包后注入未完成的临时记录与清理到一半的空执行目录，重启后回收，原缓存可重用 | 未对平板物理断电。依赖引擎归属记录可读、旧端点失效，保留无法确认归属的目录。不会修复损坏的 BuildKit 数据库 |
| 并发缓存 | 两个构建同时使用 shared、private 和 locked，分别检查对方可见、私有文件互不覆盖和串行计数 | 调度由 BuildKit 负责。未验断电恢复、缓存驱逐和多守护进程 |
| 跨挂载路径 | tmpfs 内相对和绝对链接串联、readlink、先展开链接再处理 ..、跳至文件 bind、链接环 ELOOP。跨卷原子移动 EXDEV 且源保留 | 未覆盖所有目录 bind 内部链接、嵌套挂载或并发改名竞态 |
| 网络与数据库 | IPv4-only 网桥为本容器提供 IPv6 回环及通配监听，不向其他成员发布 IPv6 地址。双栈桥另测独立 psql 以数据库 IPv6 地址执行 SQL，family(inet_server_addr())=6 且计数为 2。Java 按 db 服务名连续写入两次 | 非真实网卡。每容器至多 8 张网桥，IPAM 每网最多 8 个池，路由表、FD 和宿主可用端口受限。公网 IPv6 入站、复杂 DNS 记录、真实内核路由和防火墙未验证 |
| 镜像与执行 | 本轮使用预置 ARM64 Java 21、JDBC 和 PostgreSQL 16，核对实际启动镜像 ID。NG 支持受管的 ARM64 可执行程序，动态加载器按 glibc 处理 | 其他架构、musl、完整 registry 认证和远端拉取、多平台导出、其他存储后端、任意 OCI hooks 与特权作业不在本轮结论内 |
| 安全和资源 | 免 Root，工作进程使用 NG 身份、路径视图、受管 FD 及 seccomp。SIGURG 激活回滚探针随每次验收执行 | 共享 Android 应用 UID 和内核，不提供完整内核 namespace、cgroup 配额、冻结、全局 CPU/PSI 统计或通用 rootless 隔离。仅运行可信负载。异常断电和所有竞态没有穷尽 |

复验见 [Docker 组件说明](../../ASL-Components/docker/README.md) 和 [独立包脚本](../../ASL-Components/docker/qa-assets/container/net-image.sh)。每次变更按此表关联验证，新增边界同步写回这里。

## 2026-12-27 BuildKit 执行器与激活回滚

- Ubuntu 26.04 先测 RUN --network=none。绑定 VFS 可写层后，原版 runc 在 cgroup.freeze 被拒。BuildKit 独立查找 runc，不使用普通容器的默认运行时设置。现在只给 dockerd 增加私有运行时目录，NG OCI 识别本地 executor/<步骤 ID>/rootfs，核对 O_PATH 引用指向的 VFS 层，执行同一套身份绑定、权限限制、系统调用过滤及 exec。系统 runc 和 Docker 二进制保持原样。无宿主构建 cgroup，相关统计按缺失处理。
- 只允许指定执行器目录使用可写绑定。上下文仍只读，重挂只允许降到只读。没有创建 Android 内核挂载。此兼容视图用于可信本地构建，不承诺内核级隔离。
- Ubuntu 离线步骤编译 Java 21 成功，按类名启动。联网验收用 docker build --network=host 和 Compose build.network: host，Compose 另加 --no-cache。第一条 RUN 在 /sample 生成 BuildWeb.class，第二条 RUN 用编译好的类解析 example.com 并连接 TCP 443。启动镜像时以 1000:1000 执行 BuildWeb 类，检查 Compose 实际镜像和两次数据库写入。连接测试不涵盖 TLS 或完整软件包下载。
- 三套空间均完成两次 PostgreSQL 写入。日志中均有 IPv6 通配地址绑定权限提示，本次仅验收 IPv4 业务。
- 默认引擎配置 --bridge=none，未指定网络的 RUN 仍可能找不到 bridge。不能自动放宽隔离改用 host。host 在此覆盖了 NG 的出站通路。其他 WORKDIR、特权构建、自定义挂载和完整 cgroup 统计未覆盖。
- 偶发激活 EPERM 的一条可复现路径是 Go 线程在 NG_GUEST_EXEC_VIEW 期间收到 SIGURG。监督器此前先修改线程状态，若 seccomp 回执失效，重试会撞上已绑定的 anchor 或非零 euid。用 500 条路由扩大时间窗口，定向发送 20 次 SIGURG。修复前 Ubuntu 报 interrupted activation: operation not permitted。现对发送失败的首次激活回滚身份、挂载、网络和 FD，再允许正常重试。已有绑定和真实权限错误仍拒绝。该对照不能证明历史上每次失败都由同一原因造成。

## 2026-12-27 BuildKit 本地 VFS 只读快照

使用独立包 dev.asl.ng.acceptance。Docker CLI 不再为本机构建注入 DOCKER_BUILDKIT=0。验收脚本清除构建器环境覆盖，用原版 Docker 及 Compose 默认选择，核对 BuildKit 的 COPY --chmod、两次命名和两个不同的镜像 ID。

- 仅在 NG 私有监督树内处理 Docker VFS 层到临时 buildkit-mount 数字目录的绑定。验证目录并持有源 FD，跟踪只读重挂与卸载。处理 O_PATH 后通过调用方 /proc/self/fd 只读重开、属性查询及写入拒绝。不会在 Android 上执行挂载。
- 探针读回 snapshot，写入、建目录、删除均须返回 EROFS，卸载后目标不再显示源文件。只覆盖受管调用。相对 FD 根据源路径归属判断，挂载期间可能限制通过原始源目录 FD 的写入。未实现任意挂载、完整跨挂载路径解析或卸载后所有已打开 FD 的挂载属性。不能作为安全边界。
- Android 拒绝全局统计时，私有引擎的 /proc/stat 只给出请求进程的用户和系统 CPU ticks。不可读的 CPU、内存和 IO 压力文件按缺失处理。不能据此计算整机 CPU 利用率。
- 首次尝试原始 RUN 遇到 network bridge not found。改为 RUN --network=none 后，执行器的可写 rootfs 绑定返回 EPERM。保留 NG_QA_BUILD_RUN=1 复测。主用例改为 Java 21 源文件运行，构建时复制源码，容器启动时编译。下方经典构建器结果仅为历史记录。
- 开发过程中两次 CLI 容器激活返回 guest execution view EPERM，后续重测成功，尚未确定偶发原因。PostgreSQL 的 IPv6 通配监听出现权限提示，业务链路按 IPv4 核验。


## 2026-12-27 Dockerfile 编译 Java Web 与 PostgreSQL

玄戒 M367FC 独立验收包，Docker 客户端和引擎 29.9.3、Compose 5.8.1、Buildx 0.39.1。两种默认构建最初均在读取 Dockerfile 时因 BuildKit 的只读递归绑定挂载返回 EPERM。NG 入口在本机选择经典构建器，原版 CLI 和 Compose 仍负责解析和执行。测试前清除终端的构建器环境变量。另有四项 Compose 单测通过，覆盖远程上下文和显式选择。

| 空间 | CLI 镜像 ID 前缀 | Compose 镜像 ID 前缀 | HTTP 触发的 SQL 写入编号 |
| --- | --- | --- | --- |
| Ubuntu 26.04 | 51589b88a015 | b771e78739a0 | 1、2 |
| Debian 13 | a81b00d1b1ea | 7a81d76381ee | 1、2 |
| Fedora 43 | 328cd56d2a61 | 942ef8b45593 | 1、2 |

每轮以本地 localhost/asl-ng-jdbc:1 提供 Java 和 JDBC，向新的 BuildWeb.java 加入本轮标识后执行 COPY 和 RUN 编译。CLI 镜像运行输出 CLI-CLASS-cli。Compose 通过 ARG 区分构建结果，可复用编译层。执行 up --no-build --pull never 后比对 Web 容器实际镜像 ID，经 127.0.0.1:18763/sql 访问，应用按服务名 db 连接 postgres:16-bookworm，执行 INSERT RETURNING。各轮清理项目卷、容器、网络与两个测试标签。未执行全局清理。

验收范围限于可信的本地 ARM64 上下文和已导入基础镜像。未覆盖镜像仓库拉取、跨架构构建、BuildKit 缓存挂载或密钥挂载。公网 IPv6 入站继续延后。[复测入口](../../ASL-Components/docker/README.md)

## 2026-12-27 动态监听数量和生命周期

玄戒独立包使用 ubuntu:24.04 ARM64 客体镜像、不指定发布端口，监听 19000 至 19095。每轮通过重复描述符继续接受连接，关闭最后一个监听描述符后，已接受的连接仍能读写。另用 19400 验证父进程关闭后子进程继续持有、子进程退出后释放。最后在同一容器重新打开 96 个端口并发送 SIGKILL，网关视图消失。

| 空间 | 两轮峰值 | 全关后 | 128 次重绑后 | 继承期间及退出后 | 强杀回收 |
| --- | --- | --- | --- | --- | --- |
| Ubuntu 26.04 | 96 / 96 | 0 | 0 | 1 → 0 | 通过 |
| Debian 13 | 96 / 96 | 0 | 0 | 1 → 0 | 通过 |
| Fedora 43 | 96 / 96 | 0 | 0 | 1 → 0 | 通过 |

三套空间峰值路由文件均为 17,311 字节。最终包 128 次重绑阶段的外层检查间隔依次为 0.835、0.824、0.889 秒，包含脚本轮询，不代表单次 close 延迟。独立单测还核对转发器停止后 TCP 和 UDP 宿主端口均能立即重新绑定。

NG 使用动态表和已提交路由快照。监督器跟踪绑定套接字的 inode，在 close、dup3 覆盖、exec 和退出时检查同一作业内是否仍有引用。动态端口的最后一个引用消失后通知网关撤销路由。网关按端口号合并协议与地址族，同号的其他绑定仍在时保留端口记录。显式 -p 和 -P 由 Docker 管理到容器停止。已接入的 TCP 流保留至关闭，断网或容器退出仍会中止连接。

当前仍受宿主可用 FD、后端端口、内存和 8 MiB 路由视图保护上限影响。96 为本次实测值。网关正常工作时等待撤销确认，超时后由网关继续处理，不能承诺故障下同步完成。暂未覆盖通过 SCM_RIGHTS 在途传递的最后一个引用。公网 IPv6 入站继续延后。

## 2026-12-27 IPv6 UDP、未声明端口与跨设备发布

独立包使用两个 Ubuntu 24.04 ARM64 容器。一个服务同时绑定六个端口。客户端在同一自定义双栈桥访问 18200、18201、18202、18203，分别验证 IPv6 TCP、IPv6 UDP、IPv4 TCP、IPv4 UDP。四个端口没有 EXPOSE 或 -p。Docker inspect 仅显示显式发布的 `[::]:38204:18204/tcp` 与 `[::]:38205:18205/udp`。

Windows 客户端通过平板 wlan0 的稳定 fd00 地址请求两次 TCP 和两次 UDP。初测 UDP 已收到数据，但回复来自平板的临时 IPv6 地址，已连接客户端超时。NG 现在使用 IPV6_RECVPKTINFO 获取目标和接口，用 IPV6_PKTINFO 回发，按客户端及目标地址区分会话。未连接套接字仅用于定位，验收使用已连接客户端。

NG 监督器通过固定的容器目录通知网关动态分配端口。旧版 16 个端口和停止时回收的限制已在后续动态监听验收中处理。IPv6 UDP 转发用宿主回环地址和限时回包记录，重新注册时清除旧记录。端口占用探测与实际投递存在竞争窗口，仅适用于可信作业。这里没有验证任意端口数量、原始源地址透传、端口 0 或独立内核网卡。

平板只有 fd00 唯一本地地址和 fe80 链路本地地址。显式 IPv6 发布已支持外部接口，端到端公网入站仍需可路由前缀或已授权的上游转发，以及独立外网客户端。没有修改路由器和宿主防火墙。[复测步骤](../../ASL-Components/docker/README.md)

## 2026-12-27 IPv6 服务与宿主强停

| NG 空间 | 强停前后跨容器 TCP | 回环自测与跨容器拒读 | 公网 IPv6 | 恢复对象 |
| --- | --- | --- | --- | --- |
| Ubuntu 26.04 | 两次 native6 | 通过 | 两次 HTTP 301 | six-c45f66c6-d |
| Debian 13 | 两次 native6 | 通过 | 两次 HTTP 301 | six-579df8a7-6 |
| Fedora 43 | 两次 native6 | 通过 | 两次 HTTP 301 | six-0c6f6683-c |

服务使用 AF_INET6、IPV6_V6ONLY 和监听端口 18181。动态接入第二张网桥后，客户端在 hosts 中核对 sixhost，使用 fd42:85::41 取回 native6。18182 只绑定 ::1，服务自己收发成功，对端未读到私有数据。转发层可能先完成 TCP 握手后关闭，不能据此宣称客户端 connect 一定返回 ECONNREFUSED。公网请求直连 [2606:4700:4700::1111]:80，不依赖 DNS 或 IPv4 回退。

对 dev.asl.ng.acceptance 执行 force-stop，重新打开引擎，按默认重启策略对停止的原容器执行 docker start。没有重建容器或重新 connect。NG 记录四个 Unix 套接字的设备、inode、修改时间。恢复只处理身份一致且明确拒绝连接的旧套接字，遇到活跃服务、链接或身份不符时停止。归属记录写入前发生中断、整机断电和原 TCP 会话续传均未覆盖。

当前仅面向可信容器。已声明端口由 NG 转到宿主回环高端口，分配到应用绑定之间存在竞争窗口。IPv6 客户端优先访问指定地址和通配监听，均拒绝连接后保留旧 IPv4 服务兼容路径。公网出站仅放行具备出站权限且不属于受管前缀的 2000::/3 目的地址。宿主内核 IPv4 forwarding 仍关闭。独立 ARM64 构建环境的九项网络单测通过，Debug、Release 构建通过。

## 2026-12-27 动态网络重启恢复、断开长连接与多池双栈

独立包用 [net-dual.sh](../../ASL-Components/docker/qa-assets/container/net-dual.sh) 在同一个客户端容器上依次执行六步，三份分进程日志均通过 `verify.py` 校验。

| 空间 | 原容器重启 | 引擎重启 | IPv4、IPv6 旧连接结束 | 另一网桥原连接 | 断开后重启及重新挂接 |
| --- | --- | --- | --- | --- | --- |
| Ubuntu 26.04 | 通过 | 通过 | 通过 | HTTP 200 | 通过 |
| Debian 13 | 通过 | 通过 | 通过 | HTTP 200 | 通过 |
| Fedora 43 | 通过 | 通过 | 通过 | HTTP 200 | 通过 |

- 网桥 A 用 172.30.80.0/24。网桥 B 同时用 172.30.81.0/24、172.30.82.0/24、fd42:81::/64、fd42:82::/64。服务端选择第二组的 .41 和 ::41，客户端动态挂接时指定 .26 和 ::26，别名 visitor。三次 inspect 核对地址、网关与别名，客户端直接查询 ledger 的 A 和 AAAA 记录。
- NG 将动态配置写入该容器目录的 ng-links.json。重启时按容器 ID 恢复挂接列表和指定地址，自动地址重新分配。测试先执行 docker restart，再停止两个容器，重启空间内的 Docker 引擎并启动原容器。断开 B 后再次重启，确认 B 不会重新出现。删除重建产生的新容器 ID 不继承这些动态配置。
- 在网桥 B 的两条 TCP 连接上各连续完成两次 HTTP 请求，保留网桥 A 的第三条连接。断开 B 后，前两条连接的读取退出码均为 1，超时会判失败。A 上保留的描述符再次请求成功。重新挂接后双栈访问恢复。
- 地址池上限为每网八个，支持自动选择、指定地址和冲突检测。网络单测还覆盖 IPv4 首池耗尽、IPv6 重复地址和网段重叠。

本次验收中，客体使用 IPv6 套接字和 AAAA 查询，NG 经本机 IPv6 回环中继接入现有 IPv4 服务端。未验证原生 IPv6 监听、外网 IPv6、物理网桥、强制结束宿主进程或断电恢复。长连接断开结论仅覆盖经 NG 网桥中继的容器间 TCP 连接。以下各节为历史记录。

## 2026-12-27 运行中切换网络、DNS 和 IPv4 地址分配

玄戒独立包使用 [switch 用例](../../ASL-Components/docker/qa-assets/container/net-switch.sh)。一个持续运行的 Ubuntu 24.04 ARM64 客户端分四步访问 Java Web。客户端先加入 172.29.74.0/24，指定网关 .1、分配范围 .16/28 并保留 .16，实际获得 .17。Java 服务端在另一张网桥上指定 172.29.75.41，别名 ledger，端口 18080。

| 操作 | 名称查询和新建 TCP 连接 |
| --- | --- |
| 接入前 | 查不到 ledger，直连服务 IP 被拒绝 |
| 接入第二张网桥 | 指定 .41 冲突被拒绝，改用 .22 后 inspect 一致，ledger 返回 .41，HTTP 200 |
| 断开第二张网桥 | 查不到 ledger，直连原 IP 被拒绝 |
| 重新接入 | .22 可复用，原客户端再次解析 ledger 并收到 HTTP 200 |

Ubuntu 26.04、Debian 13、Fedora 43 均退出 0，独立日志校验通过。客户端检查 /etc/hosts 之外的 DNS 路径，分别执行 getent -s dns 及设置 RES_OPTIONS=use-vc 的查询，最后验证 example.com 外部解析。另在 ARM64 测试地址池重叠、网关、网络地址、广播地址、越界与重复分配。

NG 网络服务随容器租约维护可见端点，将 IPv4 客体地址映射到用户态回环后端。容器使用 127.0.0.11 查询，内部 IPv4 A 记录 TTL 为零。每网支持一个 /8 至 /30 的 IPv4 子网，每容器最多八张网络。网关地址用于预留和展示。未提供内核网卡或独立网络命名空间，仅供可信工作负载使用。断开验证覆盖新连接，已建立连接的强制中止、动态挂接跨容器重启保留、IPv6 和完整 DNS 记录类型未覆盖。

## 2026-12-27 多网桥、Compose 别名与数据库异常恢复

| 测试空间 | 原 Web 恢复访问 | 整组重建、读回、清理 | 最终退出码 |
| --- | --- | --- | --- |
| Ubuntu 26.04 | 12:31:21 | 12:31:54 | 0 |
| Debian 13 | 12:32:53 | 12:33:24 | 0 |
| Fedora 43 | 12:35:47 | 12:36:21 | 0 |

表中为设备本地日志时刻。三个空间的最终日志均通过 `verify.py` 独立校验。退出后查验三个空间的 ng-live、网络定义和 ports-* 均无残留文件。

在独立包中执行 [native-pg.yaml](../../ASL-Components/docker/qa-assets/container/native-pg.yaml)。终端通过原版 Compose 处理 YAML。NG 的本地 Docker API 适配服务读取网络端点、别名和服务名，按项目过滤网络列表。OCI 进程为每个加入的网络固定单独目录，按网络发布记录。客体读 hosts 时合并可见名称并去重，同一别名不会因多个端口重复出现。

| 查询位置 | 应能解析 | 不应解析 |
| --- | --- | --- |
| frontend | web、portal | api-internal、db、pg-data |
| backend | web、api-internal、db、pg-data | portal |
| backend，强制结束数据库后 | api-internal | db、pg-data |

1. 运行一个 Java Web 容器接入前后端，PostgreSQL 16 只接入后端。通过安卓回环 18763 和 18764 读取同一实例的健康标记，检查出站 HTTP 和三个并发 JDBC 后端。由独立 Ubuntu 24.04 客户端在两张网络分别核对名称。
2. 写入测试数据，执行 `docker compose kill -s SIGKILL db`。检查数据库端点撤销后 Web 仍可访问。通过 `docker compose up -d --no-deps --force-recreate --pull never --no-build db` 单独重建数据库，检查 WAL 自动恢复日志，核对数据库 ID 已变、Web ID 和健康标记未变。通过原 Web 读回数据库、记录卷和审计卷的同一批内容。
3. 整组 down，保留五个卷。整组 up 后再读回，最后 down -v，确认本次项目卷归零。按进程分别导出 NGDockerQA 日志为 native-ubuntu.log、native-debian.log 和 native-fedora.log，执行 `python ASL-Components/docker/verify.py 日志目录 native`。

边界：单容器在创建时可加入最多八个用户态网络，实测两个。服务发现依赖客体 hosts 刷新，应用自身的 DNS 缓存可能延迟重连。验证的是名称可见性和已声明端口的路由，不能据此认定内核级隔离。异常恢复需要显式重建容器，本轮未测守护进程或安卓断电恢复、运行中热插拔网桥和内置 DNS 服务。下文为历史记录。

## 2026-12-27 命名网桥、动态服务发现与端口回收

| 空间 | 两轮 TCP | 两轮 UDP | 旧客户端读取新标记 | 退出码 |
| --- | ---: | ---: | --- | ---: |
| Ubuntu 26.04 | 44535 | 42699 | 通过 | 0 |
| Debian 13 | 43155 | 40903 | 通过 | 0 |
| Fedora 43 | 39427 | 49416 | 通过 | 0 |

第二轮结束后，独立 ARM64 进程同时绑定上述六个回环端口成功。三个空间的服务记录目录和端口映射文件均已清空。验收覆盖正常退出，未模拟宿主进程被强制终止。

独立包的 live 用例通过 Docker CLI 创建并查询自定义 bridge。先在网络内运行一个持续等待的 Ubuntu 24.04 ARM64 客户端，再创建同网服务端。客户端按容器名读取内部 TCP 18081。安卓通过 docker port 查询系统分配的回环端口，分别核对 TCP 和 UDP 18080 的标记。服务端正常退出并自动删除后，用同名新容器显式绑定原来的两个端口。客户端进程保持运行，重新解析并读取第二轮标记。最后退出客户端并删除网络。

NG 将每个网络的服务记录放入单独目录，客体访问 /etc/hosts 和建立新连接时刷新。动态发布由内核分配空闲端口，转发进程持有监听描述符并跟踪容器 PID 和启动时间，删除任务时等待转发进程退出。Ubuntu 的服务地址从 127.173.131.109 变为 127.233.142.18。

当前仅覆盖可信空间内的单个用户态 IPv4 网络、容器名称及声明端口。程序需重新解析名称并建立新连接。未实现跨重建保留 TCP 连接、任意 DNS 查询、多网卡、独立网络命名空间或完整内核桥接。部分 Docker 网络元数据仍反映底层默认网络。以下为历史记录。

## 2026-12-27 默认桥接网络、UDP 与局域网

独立包的 lan 用例在每个空间启动两个官方 Ubuntu 24.04 ARM64 容器。服务端使用 --expose 18081，客户端按容器名读取该内部端口的随机标记。服务端另将 18080/tcp 和 18080/udp 映射到同一个 Wi-Fi 高位端口。局域网电脑依次核对 TCP 和 UDP 标记，容器日志同时记录 UDP 请求。三个用例均退出 0。

| 空间 | 内部 TCP | Wi-Fi 端口 | 电脑 TCP | 电脑 UDP |
| --- | --- | ---: | --- | --- |
| Ubuntu 26.04 | 通过 | 37949 | 通过 | 通过 |
| Debian 13 | 通过 | 36127 | 通过 | 通过 |
| Fedora 43 | 通过 | 36177 | 通过 | 通过 |

重测时给独立包 ContainerTrialActivity 传入 test=lan、distro 和 address（平板实际 Wi-Fi IPv4）。看到 LAN_READY 后，在同网段另一台设备执行 `python runtime/oci/lan_check.py <地址> <端口> <随机标记>`。必须同时核对外部客户端结果和设备端退出码。

限制如下。

- 仅适用于可信工作负载。内部端点复用宿主回环地址，未提供内核网桥隔离或原始源地址透传。容器名路由在客户端创建时生成，服务端重建后需重建客户端才能刷新。
- 默认网络支持固定 IPv4 高位发布端口。省略宿主 IP 时监听所有 IPv4 接口，仅本机使用应显式指定 127.0.0.1。每个端点最多 128 条活动转发，UDP 对端闲置 30 秒回收。当前绑定表最多 16 个内部端口和 64 条对端路由。
- 未开启安卓内核转发。未验证自定义网桥、IPv6、任意未声明端口和动态发布。下方各节保留之前版本的测试范围。

## 2026-12-27 官方 Ubuntu 24.04 ARM64 三空间复测

玄戒独立验收包运行 ContainerTrialActivity 的 noble 用例。三个空间均复用已导入的官方 ubuntu:24.04 镜像，使用 --pull never。下表端口由测试程序选定后显式传给 Docker。

| NG 空间 | 安卓回环 TCP → 容器 | 随机标记读回 | 用例退出码 |
| --- | --- | --- | --- |
| Ubuntu 26.04 | 42535 → 18080 | 一致 | 0 |
| Debian 13 | 38429 → 18080 | 一致 | 0 |
| Fedora 43 | 38393 → 18080 | 一致 | 0 |

三轮均在带 TTY 的容器内用 script 再分配 PTY，运行 apt-get update 并安装 hello 和 netcat-traditional，执行 hello，再从安卓连接容器监听端口。另起无 TTY 容器执行 getent ahostsv4 example.com。绑定目录内普通文件为 0644，目录为 0755，改为 umask 077 后新文件为 0600，空间侧读数相同。

本轮验证显式 127.0.0.1 高位 TCP 端口映射和用户态出站。安卓内核 IPv4 转发未开启，Docker 仍会发出告警。未验证通用三层转发、自动分配宿主端口、UDP 发布和局域网入站。

## 2026-12-27 官方 Ubuntu 24.04 ARM64 交互容器（早期记录，权限和 PTY 见上）

在玄戒独立验收包 dev.asl.ng.acceptance 使用 Docker Official Images 的 library/ubuntu:24.04。ARM64 清单为 sha256:90aa95dc2dc1c90f4757324b71c82f19bcafc69e46b22ac44fa3aeef7541a563。按清单校验原始配置和层摘要，封装为 Docker 可加载归档。三个空间均从 Docker 页通过 Android 文件选择器导入下载目录中的 ng-ubuntu24-90aa95dc.tar。镜像内显示 Ubuntu 24.04.5 LTS。

| 空间 | 默认网络交互 Bash 和客体 0:0 | 域名解析 | 挂载双向读写、退出重进 | 软件安装 |
| --- | --- | --- | --- | --- |
| Ubuntu 26.04 | 通过 | 通过 | 通过 | 官方源 apt update 和 apt install -y hello 通过 |
| Debian 13 | 通过 | 通过 | 通过 | 短回归未重复安装 |
| Fedora 43 | 通过 | 通过 | 通过 | 短回归未重复安装 |

空间终端操作示例，目录须位于当前空间的 /home/用户名 下。主测分别使用 ngnoble25 和 noble-bind 核对软件及挂载，短回归使用 noble24。

```sh
mkdir -p "$HOME/noble-data"
echo outside > "$HOME/noble-data/a"
docker run -it --name noble24 -v "$HOME/noble-data:/data" ubuntu:24.04
id
cat /data/a
echo inside >/data/b
chmod 644 /data/b
echo persisted >/root/keep
getent ahostsv4 example.com
exit
cat "$HOME/noble-data/b"
docker start -ai noble24
cat /root/keep /data/b
exit
```

Ubuntu 主测保留 _apt 降权及签名验证。重进后 hello 输出 Hello, world!，dpkg-query -W hello 返回 2.10-3build1。日志提示 posix_openpt 无法分配第二个 PTY，安装命令返回成功。Docker 提示 IPv4 forwarding 关闭，默认交互容器实际走 NG 的 IPv4 出站，已验证 DNS 和 HTTP 下载，未验证通用内核网桥。

NG 的 OCI 运行时向 containerd 交接主 PTY，在容器进程内使用从端。独立包引擎在已安装 ng-oci 时设为默认运行时，开启 no-new-privileges。镜像写入限制在 VFS 层，另允许具名卷及指定的空间家目录子目录。新文件继承较严格的权限，容器 root 写入后显式 chmod 644 才验证空间普通用户读取。只运行可信镜像。客体身份、进程和文件视图不提供独立内核命名空间的安全保证，默认 capability 名称也不代表具备对应的 Android 权限。独立空间已更新配套 ng-oci，旧组件需同步更新。

## 原版 PostgreSQL 多进程服务

2026-12-27 玄戒独立包按下表顺序执行。每轮均验证 db:5432、两个回环端口、三个不同的数据库后端 PID、强杀数据库后重建及已提交数据读回。五个卷在重建时保留，最后通过 down -v 清理。

| 测试空间 | 设备结束时间 | 项目标识 | 日志复核 |
| --- | --- | --- | --- |
| Ubuntu 26.04 | 10:10:22 | asl-fd5c1106233c40fa | 通过 |
| Debian 13 | 10:13:23 | asl-c058535b464344d4 | 通过 |
| Fedora 43 | 10:16:14 | asl-b36a63eb81bd41cf | 通过 |

本次覆盖数据库进程异常退出，未模拟设备断电。IPC_STAT 的附加计数、时间字段仍未完整实现。

2026-12-27，玄戒 M367FC，独立包 dev.asl.ng.acceptance。使用 [native-pg.yaml](../../ASL-Components/docker/qa-assets/container/native-pg.yaml) 和 [镜像归档脚本](../../ASL-Components/docker/postgres-image.py)。官方 postgres:16-bookworm 的 ARM64 清单为 `sha256:5ed4c76b6cf3d3e56b8f2472a25d1313f73cf4465ec22ddb0cc1033264cadacd`。镜像内 PostgreSQL 为 16.16，原始入口、启动命令和各层未改。没有指定共享内存类型，没有禁用 fsync。Web 镜像使用 OpenJDK 21 和 JDBC 42.7.7，不含 Node 或 PGlite。旧的 PGlite 用例仍可单独运行。

### 兼容处理

1. NG 处理 Docker 解包中的符号链接自身操作、O_PATH、预打开的 proc FD 目录、托管 inode 和权限变更。镜像根内解析相对和绝对链接，跨入卷时切换到对应的固定目录。支持从卷内 cwd 和目录 FD 读写。
2. NG 的 OCI 运行时按镜像 PATH 找入口，解析脚本和 ARM64 ELF。监督器接管后续 exec 的路径和解释器交接。官方入口实际经过 bash、initdb、pg_ctl、Perl 包装的 psql 和 postgres。
3. NG 允许受管服务使用指定 fork 和 vfork 标志、等待子进程、signalfd 和父进程退出通知。kill 目标按同一作业和用户核对，主进程结束时清理同一进程树。支持卷内 Unix 套接字和连接后的无目标地址发送。数据恢复使用内核 sync_file_range 和 msync。
4. NG 的 glibc 适配库将 shmget、shmat、shmdt 和部分 shmctl 交给监督器。每个作业独立保存共享段键和 memfd，内核 MAP_SHARED 提供共享映射，移除键后已有映射仍可用。上限为每作业 16 个已登记段、累计 256 MiB，每进程 64 个显式附加。IPC_STAT 提供段大小和客体属主，附加计数、时间和其他字段未完整实现。暂不宣称通用 SysV IPC 或静态程序支持。

### 验收判据

在空间内用 bash 直接运行 Compose。Android 访问 127.0.0.1 的 18763 和 18764，服务端口分别为 18080 和 18081。Java 通过 db:5432 同时持有三条 JDBC 连接，查询三个不同的 pg_backend_pid()，提交随机 UUID。只对 db 执行 SIGKILL，再访问原 Web 实例。down 不删卷，重建两容器，核对两个容器 ID 都变化、PostgreSQL 日志出现自动恢复、SQL 和业务及审计文件读回同一个 UUID。最后 down -v 并核对项目卷数量从 5 到 5 再到 0。使用 `python ASL-Components/docker/verify.py 日志目录 native` 复核。

仅验收可信服务在非 root 用户、只读根、固定 TCP 端口、五个命名卷下运行。没有验证宿主断电、任意 OCI 镜像、跨主机网络或内核级容器安全隔离。下文历史用例的限制按各自测试版本理解。


## 终端原始 Compose 文件与 PostgreSQL

最终镜像归档 SHA256 为 `19d04df3767757bdb5468024181fa77df00872cce4965b351d369ae959eaefd5`。三份日志均通过 verify.py 的 pg 检查。

| 发行版 | 真机结束时间 | 公网 HTTP | JDBC 读回及双端口 | 项目剩余卷 |
| --- | --- | --- | --- | --- |
| Ubuntu 26.04 | 09:24:19 | 200 | 通过 | 0 |
| Debian 13 | 09:24:53 | 200 | 通过 | 0 |
| Fedora 43 | 09:25:26 | 200 | 通过 | 0 |

命令入口在 [NG Compose 插件](../runtime/compose/main.go)。Docker CLI 加载它，插件用独立存放的上游 Compose 解析原始 YAML、变量和项目名。NG 读取标准化结果，为同网络服务建立路由，再通过内存管道交还上游 Compose。卷仍由本机 Docker 管理。此路径不调用 ASL 的预览或配置转换，ASL 验收入口仅启动本机引擎、导入离线镜像、运行 bash 和检查结果。

- [测试配置](../../ASL-Components/docker/qa-assets/container/pg.yaml) 使用共享 YAML 锚点、runtime ng、用户 1000、只读镜像、固定 TCP 端口和三份命名卷。命令用空间内的管理用户执行，未测试普通用户直接访问引擎套接字。每次命令前后校验原文件。
- 独立 Web 容器用 OpenJDK 21 和 JDBC 42.7.7 连接 db:5432，创建表并用预编译语句插入随机 UUID。安卓从 18763 和 18764 访问同一 Web 实例，容器解析 example.com 并发送 HTTP HEAD。网络由 NG 在本机回环地址实现，没有创建宿主内核网桥。
- 独立数据库容器使用 Node 22.16.0、PGlite 0.6.4 的 PostgreSQL 19.0 和 pglite-socket 0.3.5。NG 把 Android 拒绝的 io_uring_setup 探测映射为 ENOSYS，让 libuv 使用常规 I/O。首次直接使用数据目录时，WAL 文件 chmod 返回 EPERM。现在只允许在固定可写卷内通过已打开的文件描述符处理 fchmodat 和 utimensat。保留镜像只读限制，排除符号链接和多硬链接文件。启动握手改用十秒上限并检测进程退出。
- 执行 down 保留卷，再 up。两个容器 ID 和 Web 启动标识都必须变化。确认 PG_VERSION 已存在、SQL 读回 UUID、/data 与 /audit 内容一致。没有使用快照、手动复制数据或复用旧进程。最后 down -v，核对项目卷数量由 3 到 3 再到 0。
- 单进程 PostgreSQL 走真实 SQL 和 PostgreSQL 协议。原生 ARM64 PostgreSQL 16.9 仅在临时编译环境完成构建和 initdb，尚未通过 NG 容器多进程验收。仍需补齐受控 fork、子进程信号与共享内存。未覆盖 stock postgres 镜像、崩溃断电恢复和多客户端并发。仅用于独立可信测试。

[镜像构建和日志复核方法](../../ASL-Components/docker/README.md)。
2026-12-27，玄戒 M367FC，Android 17 / SDK 37，ARM64。机上只使用独立包 `dev.asl.ng.acceptance` 的 Ubuntu 26.04 测试空间 51、Debian 13 与 Fedora 43 测试空间。未修改旧 ASL 或正式环境，不要求 Android root。三个系统复用同一套上游二进制和同一批离线镜像。

## 第三轮 · Compose 网桥和多卷

[验收配置](../../ASL-Components/docker/qa-assets/container/bridge.yaml)包含两个服务。两者使用同一份 ARM64 镜像，分别启动 OpenJDK 21 HttpServer 和链接 SQLite 3.46.1 的 [TCP 适配器](../../ASL-Components/docker/qa/database.c)。数据库端执行建表、SQL 写入和查询。Java 不直接打开数据库文件。该测试覆盖 SQLite 单进程服务，不推断 PostgreSQL、MySQL 或通用数据库镜像兼容性。

| 验收点 | 通过条件 |
| --- | --- |
| 标准 ports | 短写 18763 → 18080、长写 18764 → 18081，两次安卓 HTTP 请求返回同一 JVM 标识 |
| 同网通信 | web 通过 db:19442 写入随机 UUID 并从 SQLite 查回 |
| 同容器多卷 | Web 写 /data/record、/audit/record，内容使用不同前缀。跨卷原子改名必须失败 |
| 默认复制 | audit:/audit 使用默认卷复制。NG 补齐 llistxattr 的客体路径查询，避免 Docker 复制安卓标签和内部元数据 |
| 重建 | down 保留三个命名卷，再 up。两个容器 ID 与 JVM 标识改变，三个值全部匹配 |
| 分网 | web 改接 frontend，db 保持 backend。名称不再解析，已知目标地址的 TCP 连接返回权限拒绝 |
| 回收 | 按项目标签执行 docker volume ls，验证保留和清理。验收只对随机项目执行 down -v |

### 玄戒独立包实测

2026-12-27，使用最终同一版 NG、ng-oci 和 Compose 项目。表内为前后两次容器 ID 的前八位。卷数分别在初次启动、down 保留卷之后和最终 down -v 之后直接从 Docker API 查询。

| 发行版 | Web 重建 | 数据库重建 | 卷数 | 双端口、同网读写、分网拒绝 |
| --- | --- | --- | --- | --- |
| Ubuntu 26.04 | 2595e4ff → 07e46c29 | 8683d627 → d1452f03 | 3 → 3 → 0 | 通过 |
| Debian 13 | 3a7ab1da → b9cb0049 | 5507b7ff → 85a0b7df | 3 → 3 → 0 | 通过 |
| Fedora 43 | 3f0ed796 → b3ac06d1 | b467ca97 → c00f254a | 3 → 3 → 0 | 通过 |

另起的分网对照项目也分别确认三个卷创建后全部清理。Debian 第一轮日志缺少移除卷进度行，最终版本改为直接查询项目卷名并校验集合。三发行版均以独立包自动调用项目预览和 Compose 命令，未手动操作系统文件选择器。

最终 bridge 日志核验三套系统全部通过。额外使用同一 NG 版本在 Ubuntu 回归第二轮单服务配置，公网 HTTP/1.1 200、安卓回连、单卷重建读回、主进程采样均通过。Release 离线构建通过，未安装到正式环境。

### 实现和适用范围

ASL 的导入入口先调用 Compose config，NG 从标准化配置生成项目路由和客体 hosts 视图。实际由 Docker Compose 执行 up、ps、logs、down。NG 在启动前按目标目录固定卷的文件描述符，线程复用同一份引用表，最后一个引用退出后回收。网络通过 IPv4 回环承载，监督器按服务的网络交集检查 TCP 连接，并执行监听端口映射。

使用该入口时不需要手写 NG 端口注解。适用范围为单实例、固定 TCP 端口、本地命名卷。每个服务至多 16 个监听端口、64 条对端路由和 16 个互不嵌套的卷。未接入原生 Linux 二层网桥、veth、外部网络、UDP、IPv6、动态地址池、Docker 内置 DNS 或独立网络命名空间。直接执行原始 YAML 的 CLI 不会经过 ASL 导入转换。服务地址在宿主回环上，宿主其他进程可能直接访问，不能视为安全隔离。

复建步骤见 [Docker 组件说明](../../ASL-Components/docker/README.md)。验收镜像 SHA-256 为 `91e4fbcbf1ee8c34058d7b7959ae8073ef37239851b527f3a5d568b62c541367`，ng-oci 为 `733b296487af15af3629d1c2ba3982846f1326e50cef8ef007783f541fe8c9eb`。只提交源码和构建说明。

## 第二轮 · Java Web、命名卷和资源监控

独立包运行 [Compose 配置](../../ASL-Components/docker/qa-assets/container/web.yaml)，以 UID/GID 1000 在只读根上启动 OpenJDK 21 内置 HttpServer。安卓端通过 127.0.0.1:18763 写入随机 UUID，客体请求监听 18080。服务在 /data 创建临时文件并原子替换记录。先 down 保留卷，再 up 验证新容器 ID、新 JVM 启动标识和原始记录。Java 主动连回安卓随机端口读回另一组随机值。最后 down -v，仅清理该随机项目。

| 空间 | 容器 ID 前缀变化 | RSS（KiB） | 线程 | 累计 CPU（ms） |
| --- | --- | ---: | ---: | ---: |
| Ubuntu 26.04 | 2d5c2710 → bdff041b | 53976 | 22 | 9190 |
| Debian 13 | a80b04cb → ebc0e063 | 53724 | 22 | 9150 |
| Fedora 43 | 31efd380 → 08f21815 | 54016 | 22 | 9270 |

三套空间本机双向 TCP、持久卷、项目清理和主进程采样均通过。数据为各自一次采样，不能推断性能差异。Docker 页可按空间选择监控关闭或 5、15、60 秒刷新，移除项目时可等待 5、15、30 秒。设置控件已编译，尚未逐项点按验证。

第一次收连接时，ARM64 accept（202）触发 SIGSYS，退出码 159。NG 为动态发布端口的作业配套加载 ng-accept.so，调用 accept4 并传零标志。JDK 本身未改。仅支持一个回环映射和一个 /data 命名卷。网络需要显式授权 IPv4，局域网和本机都在可达范围内。仍不支持 Docker 网桥、任意 bind mount、完整 cgroup 或不可信镜像隔离。

休眠时系统对验收包标记 APP_BACKGROUND，直接向 DNS 发送 UDP 报文返回 EPERM，Java 报 UnknownHostException。不能用本机请求替代公网验收。执行 `python verify.py 日志目录 web-local` 检查本机部分，`web` 还要求外部 HTTP 响应和整轮退出成功。

最终用独立包的 shortService 覆盖本次导入、重建和清理。Ubuntu 运行期间系统记录 FGS、effective=NONE。三套空间内 Java 均通过空间 IPv4 DNS 解析 example.com，向 80 端口发出 HEAD 请求，收到 HTTP/1.1 200。三轮 web code=0，完整 web 日志校验通过。没有调整设备锁或省电策略。该服务只在独立包存在，正式环境长期后台联网仍需单独设计。

镜像归档 SHA-256 为 `93a2517e5abd9a4013fc14629765bb748bc9e980f40cc8f4d311d2b64c81d2b9`，ng-oci 为 `484ddd86a943b78c9dd728c148b0081387d6285ee4838fb8f0d5bdf6460553c6`。以下为第一轮的离线验收记录。

## 第一轮结论

原版 Docker CLI、dockerd 和 containerd 在本机提供服务。用 Docker [备用运行时接口](https://docs.docker.com/reference/cli/dockerd/)显式注册 NG，可以执行下列受信任的只读作业和本机 HTTP 示例。标准 runc 仍被内核拒绝。当前不能把不可信镜像交给该后端，不能按完整 Linux 容器隔离宣传。

| 项目 | Ubuntu 26.04 | Debian 13 | Fedora 43 |
| --- | --- | --- | --- |
| Docker 客户端、Compose 和 Buildx | 10 轮通过 | 10 轮通过 | 10 轮通过 |
| 本机服务 API，VFS 引擎，停止返回 0 | 通过 | 通过 | 通过 |
| 本地镜像加载、保存、删除、重新导入核对 ID | 通过 | 通过 | 通过 |
| Docker 启动、inspect、logs、退出码及清理 | 通过 | 通过 | 通过 |
| Compose 解析、启动、HTTP 请求和移除 | 通过 | 通过 | 通过 |
| C、C++、Lua、Go、Python 3.14、Perl、OpenJDK 21 | 全部执行并返回 0 | 同一镜像通过 | 同一镜像通过 |
| 非 root 身份、拒绝出站新建套接字 | 通过 | 通过 | 通过 |
| 原生 runc、RootlessKit、委派 cgroup | 受限 | 受限 | 受限 |
| 普通用户直接执行七个样例、应用内 Docker 管理 | 通过 | 未复测该界面 | 未复测该界面 |

### 如何区分启动、运行和管理

- 客户端实测创建、选择、导出、重新导入和删除本地 context。无服务时 version 的服务端检查按预期失败。Compose config 和 Buildx bake --print 验证解析，不代表执行过 build。RootlessKit 3.3.0 创建子进程失败。远程引擎按要求暂缓。
- 先导入已知 OCI 样例并逐一核对三个内容摘要。Docker 重新导入镜像后的 ID 与原值相同，为 `sha256:478f1304788d0309e8fdbecca76262b4482722e84607f8d782e0507ca13f97d9`。NG 启动后 stdout 和 docker logs 都得到 `ASL-NG-OCI-OK-1`，inspect 显示 exited 0。单独在 Linux 空间里执行同一 ELF 的结果不计入 Docker。
- 取 [Debian BusyBox 1.37.0 静态包](https://packages.debian.org/trixie/arm64/busybox-static/download) 的原始可执行文件。镜像内用户及组为 1000，读样例文件得到 `NG-BUSYBOX-READ-OK`。Shell 执行 exit 37，Docker 同样返回 37。wget 创建出站套接字时得到 EPERM。
- 三个系统分别通过 docker run 和 [Compose 文件](../../ASL-Components/docker/qa-assets/container/compose.yaml) 启动 BusyBox httpd。NG 只在 127.0.0.1:18761 监听，交给 httpd 的是已连接的标准输入和标准输出。Android 和客体 Bash 都拿到 HTTP 200 并核对正文。每个系统两轮停服后 Android 再连接均收到 ConnectException。监听仅限可信本机任务。端口由宿主共用，不能把回环地址当作单空间私有地址。
- Ubuntu 另测 ASL2 服务组件。使用普通用户 ngfusionqa，经本空间 /run/docker.sock 管理客体 root 启动的服务，镜像流导入、项目预览、启动、停止、重新启动、重启、读回 HTTP 和移除项目通过。引擎独立使用 /var/lib/asl-docker/engine 与 /var/lib/asl-docker/ctr。用户的 [Docker 客户端配置目录](https://docs.docker.com/reference/cli/docker/#environment-variables) 与[引擎数据目录](https://docs.docker.com/engine/daemon/#daemon-data-directory) 各自独立。
- Android 普通空间和托管 Docker 进程分开处理。服务经本地输入管道保活。托管者退出时停止服务，当前不承诺 Android 杀进程后自动恢复。查看已有服务不取得停止该服务的所有权。停止、重启项目按空间、用户、当前套接字和容器 ID 核对。

### 从安卓文件选择器启动服务

在独立包首页选 Ubuntu 51，点击 Docker，启动本机引擎。实测使用 ASL2 本机组件的输入流接口导入镜像。另从系统文件选择器在下载目录中选取实际的 YAML 文件，经预览确认后启动。页面出现容器 `asl-4a6033c1f0f16fdf-web-1`，Android 通过本机回环收到 HTTP 200 和准确正文。再次选择同一个 YAML，确认移除后列表归零。点停止引擎，页面回到未启动，dockerd 日志记录 Daemon shutdown complete。文件选择器手动覆盖了 YAML，镜像 tar 由同一个导入组件自动验收。

清理时按标记释放三个空间的临时工作目录，按哈希逐一移除 54 个测试文件，移除设备上的编译暂存目录与下载目录样例。保留 Ubuntu 51 中的一套已验证组件和引擎内的 BusyBox 示例，方便终端复验。引擎已停止。独立验收 APK 的 SHA-256 为 `021538b02bc77ab7bf7ea6afb1c8373e0a27ed32afcf24a9106aff23c5176794`。正式包只构建和检查，未装到设备。

### 普通 Ubuntu 与容器的语言对照

| 实测 | 普通用户会话 | 受限镜像 |
| --- | --- | --- |
| C | uid 与 gid 都是 1001 | uid 与 gid 都是 1000 |
| C++ | 求和 29 | 求和 29 |
| Lua 5.4.8 | 执行 6 × 7 得 42 | 42 |
| Go | NG-GO-OK | NG-GO-OK |
| Python 3.14 | NG-PYTHON-OK | NG-PYTHON-OK |
| Perl | NG-PERL-OK | NG-PERL-OK |
| OpenJDK 21.0.13.1+2 | NG-JAVA-OK aarch64 | NG-JAVA-OK aarch64 |
| JVM 最终参数 | UseSVE=2，MaxVectorSize=16 | 三发行版均为 2 和 16 |

用 [Debian OpenJDK 21](https://packages.debian.org/trixie/arm64/openjdk-21-jre-headless/download) 执行相同的 NgCheck.class。原版 JVM、Go 和解释器未改。普通会话和 Docker 各自遇到了问题。

1. 普通用户创建的程序可能由 NG inode 对象承载，原先加载器按原始文件名查找会报找不到文件。对托管动态 ELF 通过 NG 文件视图加载程序和库。小型托管静态 ELF 在核对客体执行权后交给加载器只读快照，Go 文件保持原字节。当前静态快照大小上限为 16 MiB。大型二进制另验。
2. 容器原来只接受静态 ELF。现在核对镜像内 ARM64 glibc 加载器并从已固定的作业根目录加载依赖，拒绝跨根路径、链接及 setid 入口。样例镜像包含实际依赖和 Python 启动用的标准库。只支持当前已验的加载器布局，尚未覆盖任意发行版的符号链接布局。
3. Go 创建系统线程时曾收到 EPERM。NG 只允许共享同一地址空间的指定线程标志组合。glibc 的线程接口也可工作。Perl 所需的 /dev/null 使用内核提供的真实描述符，保留只读根限制。没有开放任意设备节点。
4. JVM 从缺少 libjli.so、尝试二次启动，到进入初始化后要求 getcpu。调整镜像库目录，NG 接通查询。SVE 最初产生长度不可用警告，原因是作业过滤器未放行 PR_SVE_GET_VL。按操作码允许查询当前线程，保留其他 prctl 限制。用 -XX:+PrintFlagsFinal 实测上表结果。未强制写入 JVM 参数，也未测 SVE 运算吞吐。
5. VFS 复制时曾偶发 .dockerenv 或编码库文件已存在。对托管的 Go 服务采用协作调度进行对照，最终三发行版同批验收未复现。该现象与异步抢占是否有直接因果关系仍需压力测试确认。

## 早期能力边界（以文首矩阵为准）

| 能力 | 真机证据及后续 |
| --- | --- |
| 系统命名空间与权限 | user namespace 返回 EINVAL，PID、网络、挂载等原生路径被拒绝。CLONE_FS 支持，seccomp 过滤可用。NG 用客体身份、固定根、受控 FD 和进程跟踪维持这一子集。没有取得宿主管理员权限。 |
| runc 与资源控制 | 原版 runc 创建时读取 cgroup.freeze 得到权限拒绝。无可委派 cgroup。ctr 另有 /proc/进程号/ns/pid 不可访问的诊断。CPU、内存配额、冻结和通用 rootless 尚不成立。参照 [Docker rootless 条件](https://docs.docker.com/engine/security/rootless/)。 |
| 网络 | 内核 netlink 路由 bind、协议 6 与 12 的 socket 返回 EACCES。NG 提供私有回环信息。Docker 关闭网桥和转发配置，显式使用 network_mode host 避免请求独立网络。NG 作业仍受套接字过滤。未支持任意 TCP 服务、出站路由、独立子网、端口映射或容器 DNS。 |
| 存储 | VFS 能持久管理镜像，卷的创建、查询和删除已验。未验证容器挂卷读写、overlay、写入层、设备映射和数据迁移。卸载未挂载的 IPC 路径有权限警告，不把它计为挂载成功。 |
| OCI | 同一空间的 Docker 引擎显式选用 ng 运行时。要求 ARM64、绝对入口、只读根、非 root UID 与 GID、丢弃全部能力、no-new-privileges、工作目录 /、不申请 TTY。当前未实现完整 OCI 语义、独立 cgroup 和对抗恶意任务的安全边界。 |
| 上层应用 | 七项覆盖启动、简单计算、输出和退出，网络应用另测 BusyBox httpd。尚未用通用 JDK 镜像、Spring、完整 Node.js 发行版或数据库负载做生产验收。 |

## 复验入口

[组件材料与执行方式](../../ASL-Components/docker/README.md)提供构建及操作说明。上游 Docker CE 29.9.3，客户端 5457199，引擎 70efc0e，containerd 2.4.3，runc 1.5.3，Compose 5.8.1，Buildx 0.39.1。在三发行版使用同一批 ARM64 工具，来源为锁定的 Noble 包。ABI 与发布范围不能从包名推断。上游程序归档 SHA-256 为 `c50268ab84504a96fed114ec80c119ff94c22d3b1a6474ad19710c1bbc1d2b23`。本轮 ng-oci 为 `7897a99eeb7a37ab12b7025e9215b27f4f2a564d5517cb420e90b50568cd527f`。本机日志使用 final、sve33 两个批次标识，[核验脚本](../../ASL-Components/docker/verify.py)逐条核对内层命令。测试日志、APK、镜像、工具链和备份不提交到 Git。
