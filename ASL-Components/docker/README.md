# ASL 的本机 Docker 组件

## 空间中的快捷安装

在 Ubuntu 26.04、Debian 13 或 Fedora 43 完成初始化后，打开该空间的 Docker 页，点击「安装 Docker」。下载、校验、解包和检测进度按空间保存，切换页面或空间不改变目标。检测通过后可手动启动引擎。安装不会自动启动服务，也不修改已有镜像、卷或发行版的软件包数据库。仅用于可信的本机工作负载。

`ASL2/stage.py` 会调用本组件的 `stage.py`，从 NG 源码交叉编译 `ng-oci`、`ng-network` 和 `ng-compose`。也可单独执行 `python ASL-Components/docker/stage.py --go <Go 可执行文件路径>`。使用支持 Linux ARM64 的 Go SDK，构建过程不下载 Docker。本次生成的 `assets/docker/ng-tools.zip` 约 5.8 MB，随 APK 分发，生成文件不提交。

首次安装从 Docker 官方源或镜像站下载 [ARM64 锁文件](arm64.lock.json) 中的 CLI、引擎、containerd、Compose 和 Buildx 五个包，共 79,130,132 字节。按长度和 SHA-256 验证缓存及每次下载，失败后点击「重试安装」可复用校验通过的包。沿用 `prepare.py` 的可执行文件白名单及 `ui-install` 的目录布局，通过管道发送约 353 MB 文件到客体，预留至少 480 MB 可用存储。与现有文件冲突时保留原件，不接管现有引擎。

NG 通过 ELF 的 `PT_NOTE` 识别 Go 程序。旧打包参数 `-buildid=` 会抹去该标识，导致普通用户调用 CLI 适配器时存在兼容风险。现在构建会检查三个入口均含 ARM64 Go 标识，防止外层解包及摘要核对成功、内层 CLI 执行却未经过预期的兼容路径。安装时仅对新建目录及本次发布的文件显式设置 0755，保留已有文件访问策略。

离线回归可将 `android/dev/asl/components/docker/DockerBundle.kt` 与 `qa/DockerBundleCheck.kt` 一起编译，在 JVM 上使用项目已有的 Commons Compress、XZ 和所需传递依赖。向 `dev.asl.components.docker.DockerBundleCheckKt` 传入适配器 ZIP、`prepare.py` 的 deb 缓存目录及尚不存在的临时 tar 路径。随后执行 `python ASL-Components/docker/qa/install-check.py <临时 tar 路径>`。Windows 可加 `--bash <Git Bash 路径>`。脚本在临时目录检查新装、重复安装、补齐缺失文件和冲突保护，不运行 ARM64 文件。

独立验收包可用 `adb shell am start -W -n dev.asl.ng.acceptance/dev.asl.ng.DockerInstallTrialActivity --es distro ubuntu` 在随机编号的新空间验证快捷安装。Debian 和 Fedora 分别传入 `debian`、`fedora`。通过 `adb logcat -v brief -s NGDockerInstall:I ASLDocker:W` 查看进度。失败时 `CHECK` 输出该临时空间中的权限和插件探测结果。验收流程在普通用户查询版本后主动启动引擎，读取本地 API 的版本和存储驱动，再停止并复查。只有安装结束、引擎已停止、空间标记匹配才清理本轮空间。用户点击页面的「安装 Docker」只完成安装，启动服务另有按钮。

## 双后端 BuildKit 对照

独立验收包使用匹配版本的 NG 与 ng-oci。在 image 验收入口的临时探针中执行 Bash 脚本 `verify-storage-build.sh`，由外层输出 QA-RESULT 返回码。仅在独立验收空间运行。启动 Activity 后立即执行 `./verify-storage-build.ps1 -Serial 设备序列号 -Distro ubuntu -Logs 日志目录`，另两个空间用 debian 和 fedora。采样器每次完成 du 后通知脚本继续，每个检查点最长等约 45 秒。执行 `python verify.py 日志目录 build-storage` 核对两端 RUN 缓存状态和镜像输出。脚本退出时清理临时 native 引擎，VFS 用例结束后在独立空间执行 `docker builder prune -af`。Android 侧 overlay-probe.go 单文件交叉编译为 linux/arm64，仅在独立包 cache 目录运行。

## 存储回归（独立验收包）

三个发行版各自的 Docker 客户端、dockerd 和 containerd 在本空间运行，容器统一使用本地 ARM64 ubuntu:24.04。只在独立验收空间使用。保持原来的 VFS 引擎和数据目录，另起 native 引擎时使用不同的套接字、运行目录和 containerd 命名空间。

1. 用 Linux ARM64 的 gcc 编译 `verify-attrs.c`，把结果放到验收空间的 `/home/ng-attr-qa/bin/attr`。启动同版本 NG 监督器和 ng-oci，使用客体管理终端运行以下 Bash 脚本。脚本需要本地 Docker socket。
2. `verify-extra.sh` 测试 SETFCAP 授权及撤权、tmpfs 默认 ACL 继承、UID 1234 权限、只读挂载和两个容器间的挂载与卸载。仅发送端挂载新卷，接收端通过共享目录确认文件出现和消失。
3. `verify-propagation.sh` 验证默认拒绝、递归绑定、从属及私有传播。 `verify-layer.sh` 验证两层 VFS 镜像和扁平归档，比较客体文件能力、ACL 和二进制用户属性。脚本清理本次生成的卷、容器和标签。
4. `verify-native.sh` 用临时 dockerd 指向本空间 containerd 的 native 快照器，检查实际驱动名，再导入、运行、写入和读回。临时目录需要能容纳镜像及其解包内容。退出时移除临时镜像、停止引擎并尝试清理命名空间及临时目录。
5. 自动验收日志按 `extra`、`prop`、`layer`、`native2` 加 `-ubuntu.log`、`-debian.log`、`-fedora.log` 命名。独立包日志须包含每项的 NGDockerQA IMAGE 标记和脚本返回码 QA-RESULT。执行 `python verify.py 日志目录 storage` 核对。另用 `image-restart` 核对 BuildKit 中断恢复。不得用单条 Loaded image 作为后端验收依据。

## 本机 Dockerfile 构建

在 ARM64 Ubuntu 中从仓库根构建配额辅助库，随 NG 钩子、ng-oci、ng-bk-probe 和验收 APK 同步更新每套验收空间。

```sh
gcc -std=gnu11 -fPIC -shared -O2 -Wall -Wextra -Wl,-z,max-page-size=16384 -pthread ASL-Runtime-NG/runtime/inode/build-pages.c -o libng-pages.so
install -m755 libng-pages.so /usr/local/lib/libng-pages.so
```

带限额的 tmpfs 构建通过 glibc 加载器预载 /run/ng-build-pages.so，支持写保护通知时按首次写页预留，特殊映射保留整段预留策略。


强停恢复专测需要先同步 NG hook、ng-oci、ng-network、ng-bk-probe 和独立包。仅对 dev.asl.ng.acceptance 使用，关闭其中其他任务后运行。脚本会强停整个验收包，不影响正式包。每个发行版单独运行一轮，Distro 取 ubuntu、debian 或 fedora。

```powershell
.\verify-build-restart.ps1 -Serial $serial -Logs $logs -Distro ubuntu
python -B verify.py $logs image-restart
```

第二行用于三轮全部结束后统一复核。每轮保存中断前和重启后的日志，检查 PID 变化、相同缓存 ID、检查点命中、原执行目录消失和后续服务可用。脚本另注入两个独立残留项，模拟记录写到一半和清理中断。测试完成后在各独立测试空间执行 `docker builder prune --all --force` 回收闲置缓存，不对正式空间执行。

NG 的 tmpfs 支持 OCI 数字选项 `size` 和 `nr_inodes`。未给出 inode 上限时读取本空间可选的 `/run/asl-docker/tmpfs-nr-inodes` 十进制值，缺省或 0 不另设上限。验收脚本临时设置 256，请勿在已有此配置的空间运行。共享可写映射按文件内映射范围预留，范围和已知差异详见中文矩阵。

NG 使用同一个 `ng-compose` 二进制提供两个入口。安装到 `/usr/local/bin/docker` 和 `/usr/local/lib/docker/cli-plugins/docker-compose`，相应的原版程序保存在 `/usr/local/libexec/ng-upstream/docker` 和 `/usr/local/libexec/ng-upstream/docker-compose`。独立验收安装流程见 [trial.sh](qa-assets/container/trial.sh)。已有空间升级要保留原版程序，不能把适配入口自身再次复制到上游目录。

同步更新 NG hook、ng-oci、ng-network、ng-compose 和独立包。ng-compose 的两个安装位置都要更新。适用范围是本机受管 Docker 29.9.3、VFS、默认 Docker 构建器与可信项目。ASL 页面无需转换 Dockerfile。

```sh
docker build -t local-web:dev .
docker compose build
docker compose up -d --no-build
```

本机适配入口在构建未指定网络时使用 BuildKit 的 host 传输选项，交给私有 OCI 工作进程申请 NG 默认桥接网络租约。每个联网步骤有自己的名称、地址、路由视图和 DNS。内核 bridge 和 iptables 仍禁用。显式离线构建可用 docker build --network=none，Compose 使用 build.network: none。不要据此假定 Dockerfile 中逐条网络指令与命令行覆盖组合均已验证。远端、独立 buildx 和其他构建器不在本机验收范围。

WORKDIR 在镜像根内解析。RUN --mount 已测试 VFS 目录 bind 只读、文件只读绑定、内存文件、临时 secret、SSH 临时签名验签和三种缓存策略。独立验收包的 image 用例自动运行 `build-mounts.sh`，需要同步重编下述探针。步骤异常恢复用例先确认退出码 42，再以同一个 cache ID 重试。每轮使用独立标记使 RUN 实际执行，恢复用例不能用 `--no-cache` 重置缓存。仅使用合成标记和进程内临时密钥，不要传入真实凭据。未覆盖的挂载和运行条件集中见[当前能力边界](../../ASL-Runtime-NG/docs/玄戒Docker兼容验收.md)。

验收前执行 `GOOS=linux GOARCH=arm64 CGO_ENABLED=0 go build -o ng-bk-probe qa-assets/container/snapshot.go`，在独立空间安装到 /usr/local/bin/ng-bk-probe。脚本核对只读挂载、SIGURG 中断激活、构建期 javac、工作目录、只读错误、缓存读回、DNS/TCP 和跨容器 IPv6 数据库查询。构建时连接 example.com 的 443 端口，不发送业务数据。

独立包用例 `image` 使用本地 `localhost/asl-ng-jdbc:1` 和 `postgres:16-bookworm`。见 [Java 源码、Dockerfile 和构建脚本](qa-assets/container/net-image.sh) 及 [基础 Compose 配置](qa-assets/container/native-pg.yaml)。需空闲的宿主回环端口 18763 和 18764。每轮生成独立项目和标签，清理仅针对本轮资源。按进程保存 image-ubuntu.log、image-debian.log、image-fedora.log，执行 `python verify.py 日志目录 image`。

## 动态监听回收验收

在独立验收空间同步 ng-oci、ng-network 和 NG hook。使用 Ubuntu 24.04 兼容的 ARM64 工具链执行 `gcc qa-ports.c -o ngports`，将结果放到空间内的 `/tmp/ngports`。准备 ubuntu:24.04 以及空闲的 172.30.87.0/24 和 fd42:87::/64，通过独立包一次性授权运行 `ports`。服务不使用 EXPOSE 或 -p。

用例在服务仍运行时从网关的已提交视图核对端口数，依次为 96、0、0、1、0、96，最后执行 docker kill 并检查视图消失。按验收进程保存 ports-ubuntu.log、ports-debian.log、ports-fedora.log，执行 `python verify.py 日志目录 ports`。

## IPv6 UDP、未声明端口和跨设备入站

1. 同步当前 NG hook、ng-network 和 ng-oci，使用独立验收包。用 ARM64 Ubuntu 24.04 兼容工具链执行 `gcc qa-packet.c -o ng6packet`，放到空间的 `/tmp/ng6packet`。准备 ubuntu:24.04 和空闲的 172.30.86.0/24、fd42:86::/64。
2. 用一次性授权运行 ContainerTrialActivity 的 `packet`。测试仅发布 IPv6 TCP 38204 和 UDP 38205，短时间监听全部 IPv6 接口，仅在可信测试网络运行。18200 至 18203 不声明也不发布，用第二个容器分别核对两种地址族的 TCP 和 UDP。
3. 在四个 PASS undeclared 出现后，从另一台机器执行 `python qa-packet-client.py 平板IPv6地址`。客户端使用已连接 UDP 套接字，源地址不匹配会超时。四次 pong 都成功后，在服务空间的 `/home/测试用户/packet-本轮编号/` 创建 done 空文件。脚本约 60 秒后超时清理。使用独立客户端日志作为入站依据。
4. 按进程保存 packet-ubuntu.log、packet-debian.log、packet-fedora.log，运行 `python verify.py 日志目录 packet` 校验容器结果、发布记录和宿主确认。公网入站还应从不同网络用可路由 IPv6 地址重复第 3 步，局域网测试不能替代。

## IPv6 与异常退出验收

1. 仅在独立验收空间准备同版 ng-network、NG hook 和 ubuntu:24.04。用 ARM64 Ubuntu 24.04 兼容工具链执行 `gcc qa-ipv6.c -o ng6probe`，将结果放到空间的 `/tmp/ng6probe`。
2. 通过 ContainerTrialActivity 的一次性授权运行 `v6`。使用 172.30.84.0/24、172.30.85.0/24、fd42:84::/64 和 fd42:85::/64，需具备公网 IPv6 出站条件。
3. 收到 READY_FOR_FORCE_STOP 后在 120 秒内仅强停 dev.asl.ng.acceptance。保留应用数据，在同一空间以新的一次性授权运行 `resume6`，无需重新安装。
4. 分进程保存 NGDockerQA 日志为 `v6-ubuntu.log`、`resume6-ubuntu.log`，另两组使用 debian 和 fedora 后缀。执行 `python verify.py 日志目录 v6`。验收边界见 [真机记录](../../ASL-Runtime-NG/docs/玄戒Docker兼容验收.md)。


## 原生 PostgreSQL 验收

[原配置](qa-assets/container/native-pg.yaml) 使用 Docker Official Images 的 ARM64 postgres:16-bookworm。固定清单 sha256:5ed4c76b6cf3d3e56b8f2472a25d1313f73cf4465ec22ddb0cc1033264cadacd。镜像不修改入口、二进制和镜像层。Web 镜像只包含 Java 应用、JRE、运行库和 JDBC 驱动。测试密码按项目随机生成，只在两容器的环境中使用。

```sh
python3 ASL-Components/docker/postgres-image.py "$D/registry" "$D/native-pg.tar"
python3 ASL-Components/docker/java-smoke.py --jdbc "$PG/jdbc.jar" "$D/openjdk21-arm64.deb" "$D/ubuntu.tar.gz" "$D/jdbc.tar"
```

在各独立测试空间的 /tmp 放置这两份归档。先安装配套 ng-oci、ng-compose、ng-accept.so 和 NG 监督器，用例名为 native-pg。每个项目用独立的数据库、Unix 套接字、临时目录、业务和审计卷。原生数据库进程按镜像内 postgres 用户 999:999 运行。只在可信工作负载使用，受管进程共享 Android 内核和应用 UID。此处为本机用户态兼容，不能据此推断内核命名空间隔离。

## 终端直接运行 Compose

在独立空间安装 ng-compose、ng-oci 和上游 Docker 工具，启动本机引擎。安装脚本把原版插件保存在 /usr/local/libexec/ng-upstream/docker-compose。进入放有 [pg.yaml](qa-assets/container/pg.yaml) 的目录，已导入对应本地镜像后执行以下命令。

```sh
export DOCKER_HOST=unix:///run/docker.sock
docker compose -p trial -f pg.yaml up -d
docker compose -p trial -f pg.yaml ps
docker compose -p trial -f pg.yaml logs db
docker compose -p trial -f pg.yaml down
```

原文件也可以命名为 compose.yaml，省略 -f。NG 插件用上游 config 读取项目，在内存中生成路由，再交给原版 Compose 执行。没有 ASL 界面转换。只验证本机固定 TCP 端口、同网服务名、命名卷和单实例 runtime ng。交互式附加、构建、远端上下文和任意第三方配置未验收。特殊网络、混合模式和冲突端口会报错。ng-compose 的 -f - 输入保留上游行为，以兼容已准备好的配置。

独立测试镜像使用 OpenJDK 21、PostgreSQL JDBC 42.7.7 和单进程 PGlite。把 JDBC 驱动放在 $PG/jdbc.jar，SHA1 为 67f8093e8d8104c74bbf588392ac3229803f5d17。构建机上 $PG 是专用空目录。ARM64 Node 只作为镜像文件，构建机不用执行。

```sh
npm install --prefix "$PG" --ignore-scripts --legacy-peer-deps --force node-linux-arm64@22.16.0 @electric-sql/pglite@0.6.4 @electric-sql/pglite-socket@0.3.5
python3 ASL-Components/docker/java-smoke.py --pg "$PG" "$D/openjdk21-arm64.deb" "$D/ubuntu.tar.gz" "$D/pg.tar"
python3 ASL-Components/docker/verify.py "$D" pg
```

最后一条在运行独立包 pg 用例后执行。把 pg.tar 放到测试空间 /tmp，按 web 用例方式授权 pg，保留 pg-ubuntu.log、pg-debian.log、pg-fedora.log。用例在空间内通过 bash 启动 CLI，每次检查 compose.yaml 校验和。仅使用随机测试项目，结束时删除本项目卷。
[玄戒验收结果与能力边界](../../ASL-Runtime-NG/docs/玄戒Docker兼容验收.md) · [NG OCI 接口](../../ASL-Runtime-NG/runtime/oci/main.go) · [可运行的 Compose 配置](qa-assets/container/compose.yaml)

## 分工

- Docker CE、containerd、Compose 和 Buildx 是独立组件。安装在选定的 Linux 空间里。ASL2 APK 不包含 Docker 的大文件。ASL 的 Docker 页检测本空间的安装状态，识别普通用户及已有的 Unix 套接字，托管自己启动的服务。切换空间时不会连接另一空间或远端。
- 普通用户需要能够访问引擎套接字。服务进程的客体 root 和 Android 应用 UID 分开。能操作 Docker 套接字的用户具备管理该引擎的能力。只向可信用户开放。
- NG 承担文件和进程兼容、客体回环接口以及 OCI 生命周期，保持上游程序原样。NG 运行时仅用于本机受信任的测试镜像。Docker 产品入口不自动开启该后端，镜像或配置必须明确选择 `ng`。

## 准备 ARM64 材料

以下命令在仓库根目录运行。示例使用 POSIX shell，输入和输出都放在工作目录以外的临时构建目录。Windows 下可按同一参数调用 Python 和 Go 工具链。缓存缺包时给 prepare.py 加 `--download`，下载后逐个核对 [ARM64 锁文件](arm64.lock.json) 的长度和 SHA-256。Docker 源和密钥说明见[官方 Ubuntu 安装文档](https://docs.docker.com/engine/install/ubuntu/)。

```sh
D=/path/to/disposable-build
python3 ASL-Components/docker/prepare.py "$D" "$D/bin.tar"
export GOOS=linux GOARCH=arm64 CGO_ENABLED=0 GOPROXY=off
go build -trimpath -buildvcs=false -o "$D/ng-compose" ASL-Runtime-NG/runtime/compose/main.go
go build -trimpath -buildvcs=false -ldflags='-s -w -buildid=' -o "$D/ng-oci" ASL-Runtime-NG/runtime/oci/main.go
go build -trimpath -buildvcs=false -ldflags='-s -w -buildid=' -o "$D/netcheck" ASL-Components/docker/qa/netcheck.go
go build -trimpath -buildvcs=false -ldflags='-s -w -buildid=' -o "$D/ng-go" ASL-Components/docker/qa/hello.go
python3 ASL-Components/docker/fixture.py "$D/hello.oci.tar"
python3 ASL-Components/docker/busybox.py "$D/busybox-static.deb" "$D/busybox.tar"
python3 ASL-Components/docker/java-smoke.py "$D/openjdk21-arm64.deb" "$D/ubuntu.tar.gz" "$D/java.tar"
python3 ASL-Components/docker/languages.py "$D" "$D/languages.tar" "$D/ubuntu.tar.gz"
```

- 使用 Go 1.27.5、Android NDK 29.0.14206865、支持 `--release 17` 的 javac 和 Ubuntu 26.04 ARM64 镜像。生成归档要求目标不存在。BusyBox 与 JRE 的 Debian 下载地址及摘要固定在各脚本内。Java 测试从 Debian 包提取 JVM，编译独立测试类。镜像只为执行该类准备，未打包完整 JDK 和所有 Java 配置。
- [多语言构建脚本](qa/build-languages.sh) 在一次性 ARM64 构建环境执行，构建目录映射到 `/qa`，先放入 [Lua 5.4.8 源码](https://www.lua.org/ftp/)。从同一 Ubuntu 测试空间的 `/usr/bin` 复制 python3.14、perl 和解析后的 libexpat.so.1，在空间根目录打包 `usr/lib/python3.14` 为 stdlib.tar。脚本只挑选启动所需的标准库，未测试 pip 或第三方扩展。
- 将 bin.tar 的程序和 netcheck、ng-oci 和 ng-compose 放到一次性测试空间的 `/tmp/ng-container16/bin`，四份样例归档放上一级。只在独立包预设测试空间使用 [验收入口](../../ASL2/app/src/acceptance/kotlin/dev/asl/ng/ContainerTrialActivity.kt)。每项需要由验收端在 cache 目录创建一次性同名授权标记。独立包以外不应安装验收入口。
- 运行 `client`、`caps`、`rootless`、`repeat`、`engine`。普通 Ubuntu 另有 `linux-languages`。将 NGDockerQA 的日志分别保存为 `发行版-批次-用例.log`。使用 `python3 ASL-Components/docker/verify.py 目录 客户端批次 引擎批次` 核对内部命令、服务回应和预期拒绝。应用组件另测 `ui-install`、`ui-config`。后者需要独立、空闲的引擎，加载本地镜像，解析项目，启停服务并请求 HTTP，再移除项目。验收后分别执行 `cleanup` 和 `cleanup-engine`，仅移除本轮准备的测试材料。
- 安装在测试空间的 CLI、dockerd、containerd、containerd-shim-runc-v2、ctr、runc、docker-proxy 和 ng-oci 位于 `/usr/local/bin`，Compose 与 Buildx 放在 `/usr/local/lib/docker/cli-plugins`。只有验收包提供受限试装用例。正常用户界面不从未知来源下载可执行文件。

## 从配置启动本地示例

在 ASL2 选择已安装组件的测试空间，进入 Docker 页启动本机引擎，先导入 busybox.tar，再选 compose.yaml，核对镜像和服务后启动。重新选择同一份文件可更新或移除项目。文件标识用于生成当前空间里的项目名。离线入口不自动拉取或构建缺失的镜像，不接受设备、额外能力、特权模式、宿主卷和端口映射。只使用可信、自包含的 Compose 文档。终端等效验收如下。

```sh
docker image load -i busybox.tar
docker compose -p ng-local-demo -f compose.yaml config
docker compose -p ng-local-demo -f compose.yaml up --pull never --no-build -d
curl http://127.0.0.1:18761/sample.txt
docker compose -p ng-local-demo -f compose.yaml down --timeout 5
```

预期响应正文为 `NG-BUSYBOX-READ-OK`。端口仅监听本机回环。由 NG 接收连接并把已连接的流交给 BusyBox httpd，受限任务仍然不能自行联网。该模式不具备独立的容器网络或对不可信代码的强隔离。

## Compose 多容器和网桥（早期 ASL 导入路径）

以下限制仅描述旧导入路径。使用配套的 NG 网络组件和终端 Compose 时，参见本文末尾的用户态网络组件说明。

在 ASL 的 Compose 入口选择 [bridge.yaml](qa-assets/container/bridge.yaml)。独立组件调用 Docker Compose 的 config，NG 的 [GuestBridge](../../ASL-Runtime-NG/runtime/android/dev/asl/ng/runtime/GuestBridge.kt) 读取标准化配置，编排项目地址、同网服务名、TCP 转发和卷。Docker 按转换后的配置创建容器，NG 监督器固定卷目录并执行路由检查。ASL 展示发布范围和卷路径。

- 支持短写和长写 ports，固定宿主 TCP 端口 1024 至 65535。省略 IP 也仅绑定 IPv4 回环。旧导入路径受 16 KiB 静态启动清单总容量限制，不能重复发布同一个目标端口。expose 用于内部服务，要求端口至少 1024。
- 每个项目按服务名生成独立的 127/8 地址。只有共享网络且显式声明端口的服务进入对端表，每个服务最多 64 条。通过客体 /etc/hosts 提供名称。当前只支持单实例和静态地址表，不支持独立网卡、网桥广播、动态 DNS、IPAM、UDP、IPv6 或外部网络。不要对不可信任务使用。宿主本机仍可能访问对应回环地址。
- 兼容范围是经 ASL 导入的 Compose 项目。直接在终端将原文件交给未适配的 CLI 不经过此转换。实际使用 host 网络承载，docker port 和 docker network 不显示 NG 的映射和虚拟网桥。
- 一个容器最多 16 个本地命名卷，使用互不嵌套的绝对路径。支持默认复制和显式 nocopy。拒绝只读卷、宿主绑定、自定义卷驱动、外部卷和子路径。Docker down 保留数据，down -v 删除项目卷。

### 复建验收镜像

在 ARM64 Linux 编译环境中使用 SQLite 3.46.1，然后在具备 javac 的构建机执行 Python 打包。将 database、libsqlite3.so.0 与原有 JRE 材料放在同一目录。两服务共享镜像，分别以 Java 和 SQLite TCP 适配器为入口，不共享进程或数据库文件。

```sh
gcc -O2 -Wall -Werror ASL-Components/docker/qa/database.c -l:libsqlite3.so.0 -o "$D/database"
cp -L /usr/lib/aarch64-linux-gnu/libsqlite3.so.0 "$D/libsqlite3.so.0"
python3 ASL-Components/docker/java-smoke.py --bridge "$D" "$D/openjdk21-arm64.deb" "$D/ubuntu.tar.gz" "$D/bridge.tar"
```

将配套 ng-oci 和 ng-accept.so 部署至独立测试空间。按下节方式放置 /tmp/bridge.tar 并使用 bridge 验收用例。完整日志分别命名为 bridge-ubuntu.log、bridge-debian.log、bridge-fedora.log，执行 `python ASL-Components/docker/verify.py 日志目录 bridge`。检查两个端口、容器替换、数据回读、网络分离和卷回收。

## 早期单卷示例 · Compose 运行 Java Web

[示例配置](qa-assets/container/web.yaml)使用原版 OpenJDK 21 和 [HTTP 服务](qa/VolumeWeb.java)。在仓库根目录重建 ng-oci 后，用 ARM64 Linux 编译器构建 NG 的动态链接适配库。镜像构建机需要 JDK 17 以上的 javac。

```sh
gcc -shared -fPIC -O2 -mno-outline-atomics -nostdlib -Wl,-z,max-page-size=16384 ASL-Runtime-NG/runtime/oci/compat/accept.c -o "$D/ng-accept.so"
python3 ASL-Components/docker/java-smoke.py --web "$D/openjdk21-arm64.deb" "$D/ubuntu.tar.gz" "$D/web.tar"
```

仅在独立测试空间部署。将 ng-accept.so 与对应的 ng-oci 配套放在 /usr/local/lib 和 /usr/local/bin。将 web.tar 放在客体 /tmp 下。独立包的 ContainerTrialActivity 用例名为 web，每次需要 cache/allow-container-发行版-web 一次性授权标记。它会更新本地测试镜像标签，创建随机项目，测试完成后移除这个项目及其测试卷。

- `dev.asl.ng.publish` 指定宿主端口和客体端口，两端均为 1024 至 65535。只接收单个 IPv4 回环映射。服务内部查询实际监听端口会看到宿主端口。标准 Docker 网桥和 ports 发布未接入。
- `dev.asl.ng.outbound: ipv4` 允许访问宿主可达的 IPv4 网络，包含局域网和本机地址。只对可信镜像启用。没有独立子网、服务发现或防火墙。
- 本机 VFS 卷限定一个项目命名卷，以 nocopy 挂到 /data。使用绝对路径。普通 down 保留卷，down -v 会删除数据。不能用该入口绑定安卓路径。
- 主进程 RSS、线程数和累计 CPU 用时取自 Docker 返回的 PID。没有进行 cgroup 计费或限额。页面采样间隔按空间保存，离开页面后停止采样。

验收专用短时前台服务仅在用户发起的本轮导入和重建期间运行。安卓可能限制休眠中普通后台进程的出站访问。不要把一次前台验收推断为永久后台联网。锁屏策略不做修改。服务和对应权限只在独立验收包中声明。

每个发行版单独保存当次 NGDockerQA 日志为 web-ubuntu.log、web-debian.log、web-fedora.log。在本目录执行 `python verify.py 日志目录 web`，分别核对两个容器 ID、主进程采样、卷生命周期、HTTP 读写、回连、公网响应和最终状态。`web-local` 仅用于本机诊断。回连随机端口由验收入口注入。
## NG 用户态网络组件

在仓库根目录设置 `CGO_ENABLED=0`、`GOOS=linux`、`GOARCH=arm64` 后执行以下命令。

```sh
go build -trimpath -buildvcs=false -o ng-network ASL-Runtime-NG/runtime/network/main.go ASL-Runtime-NG/runtime/network/endpoints.go ASL-Runtime-NG/runtime/network/dual.go
go build -trimpath -buildvcs=false -o ng-oci ASL-Runtime-NG/runtime/oci/main.go
go build -trimpath -buildvcs=false -o ng-compose ASL-Runtime-NG/runtime/compose/main.go
```

将 ng-network 和 ng-oci 放入测试空间的 `/usr/local/bin`，使用同一提交的 NG 监督器。SpaceEngine 在两个文件都可执行时启动本地网络适配服务。Docker 客户端仍连接 `/run/docker.sock`，守护进程使用 `/run/asl-docker/daemon.sock`。仅限可信空间使用，避免向其他设备开放 Docker API。

将 ng-compose 作为 `/usr/local/lib/docker/cli-plugins/docker-compose`，原版 Compose 位于 `/usr/local/libexec/ng-upstream/docker-compose`。检测到本机网络适配服务时，容器操作交给原版 Compose 处理原始 YAML。独立 build 子命令按文首规则为缺少 network 的构建补入默认传输。NG 从容器创建请求读取各网络的别名和 Compose 服务名。缺少该套接字时保留旧版本兼容逻辑。

用例 `native-pg` 需要 Java JDBC 测试镜像、postgres:16-bookworm、ubuntu:24.04 及 ng-accept.so。Ubuntu 容器用于分别在两个网络检查别名。验收会强制结束本次创建的 PostgreSQL 服务，再单独重建数据库和整组重建。只对独立测试包内随机生成的项目运行。

用独立验收包运行 ContainerTrialActivity 的 `live` 用例。预先导入官方 ARM64 Ubuntu 24.04 镜像，允许访问 Ubuntu 软件源。测试使用随机命名的网络并在结束时删除。具体范围见 [玄戒本机 Docker 兼容验收](../../ASL-Runtime-NG/docs/玄戒Docker兼容验收.md)。

运行中切换网络使用 `switch` 用例和 [net-switch.sh](qa-assets/container/net-switch.sh)。空间需已有 ubuntu:24.04 和 localhost/asl-ng-jdbc:1 两份 ARM64 镜像。使用两个无冲突的测试子网 172.29.74.0/24、172.29.75.0/24。按独立包进程导出 NGDockerQA 日志，分别保存为 switch-ubuntu.log、switch-debian.log、switch-fedora.log。在本目录执行 `python verify.py 日志目录 switch`。

双栈和重启使用 `dual` 用例及 [net-dual.sh](qa-assets/container/net-dual.sh)，镜像同上。该用例会停止自己的测试容器并重启当前空间的 Docker 引擎，只能在独立验收空间执行。测试使用 172.30.80.0/24 到 172.30.82.0/24，以及 fd42:81::/64 和 fd42:82::/64。按进程保存 dual-ubuntu.log、dual-debian.log 和 dual-fedora.log，运行 `python verify.py 日志目录 dual`。

## Linux 容器目录与卷验收

在独立测试空间预置 ARM64 的 `ubuntu:24.04`，执行 `bash verify-linux-volume.sh`。脚本使用断网容器，检查相对 PATH、链接、工作目录恢复、跨卷移动及只读卷。每次创建两个临时卷并在退出时回收。预期输出 `NG-LINUX-OK`，中途对只读卷写入、删除和改权限报错是预期行为。此项使用 docker run，未验证旧版 Compose 导入转换。

NG 的 OCI 组件和文件系统钩子需要配套更新。旧监督器缺少属性代理时返回 EOPNOTSUPP。新监督器支持普通文件和目录的 user.* 二进制属性、POSIX 访问 ACL 和目录默认 ACL。客体属性使用单独前缀，列表不返回宿主标签和 NG 内部属性。security.*、trusted.* 和文件能力不在通用代理范围内。特殊挂载与镜像层的具体边界见下文。

### 原生 Docker 属性和嵌套挂载回归

- 只使用独立验收包。将 verify-attrs.c 编译为兼容 Ubuntu 24.04 的 ARM64 可执行文件，放在测试空间 /home/ng-attr-qa/bin/attr。用 bash verify-attrs.sh 运行。脚本创建三个临时卷，结束时删除。
- 普通目录挂载按目标路径从长到短匹配，允许只读父卷、可写子卷和只读孙卷组合。目标重复仍拒绝。上文旧 Compose 导入器的语法限制单独适用。
- verify-build-restart.ps1 使用本轮独立包私有日志，并保留 .logcat 用于比对。嵌套 RUN 仅在断言完成后创建本轮缓存凭据，下一步必须校验内容并删除。即使首条进度消息丢失，也不能仅靠构建退出码判定通过。

## 镜像解包验收

在独立验收空间运行 bash verify-dir-mode.sh 检查受限目录的导入与导出。Docker 面向共享宿主内核的 Linux 容器，不集成 Windows 虚拟机、QEMU 或 AVF。

### Docker 29.9.3 的 NG 镜像属性适配

原版 VFS 文件复制和 go-archive 的打包逻辑只主动读取特定属性。内核接口支持 user.* 并不能使它们自动进入 tar。用 NG 的 moby-overlay.py 在编译时覆盖 VFS 复制、差异检测和 PAX 归档三个入口。解包仍使用原有的 lsetxattr。使用未经适配的 dockerd 不能保证属性往返。

独立验收使用 [Moby docker-v29.9.3 源码](https://codeload.github.com/moby/moby/tar.gz/refs/tags/docker-v29.9.3)，本次下载的 tar.gz SHA-256 为 cd6ce54e46ac19f5dd0b5226a9b292965ba542bc16bdf9edbbca946da8930b15，Go 1.27.5。以下命令从仓库根目录运行，MOBY 指向解压目录，OUT 指向外部构建目录，两者均用绝对路径。

```sh
python3 ASL-Runtime-NG/runtime/oci/moby-overlay.py "$MOBY" "$OUT/overlay"
(
  cd "$MOBY" || exit 1
  GOOS=linux GOARCH=arm64 CGO_ENABLED=0 GOTOOLCHAIN=local GOPROXY=off go build \
    -mod=vendor -buildvcs=false -trimpath -overlay "$OUT/overlay/overlay.json" \
    -ldflags '-s -w -X github.com/moby/moby/v2/dockerversion.Version=29.9.3 -X github.com/moby/moby/v2/dockerversion.GitCommit=ng-attrs' \
    -o "$OUT/dockerd-ng" ./cmd/dockerd
)
```

只在独立验收空间停服后配套更新 dockerd、ng-oci 和监督器。编译 verify-attrs.c 并按前述位置存放。运行 bash verify-layer.sh、bash verify-propagation.sh 和 verify-build-restart.ps1。前两个脚本使用本地 ubuntu:24.04，创建并清理本轮测试资源。不要对生产引擎做中断测试。

传播用例显式请求客体 SYS_ADMIN，只向当前 OCI 任务树提供目录绑定和传播操作。NG 使用已验证的目录 FD，不把这个能力授予 Android 进程。没有实现通用 SYS_ADMIN。默认容器仍拒绝挂载。测试使用已有卷根和已存在的空目标目录，最多 16 个挂载条目。跨客体、跨容器和 Android 挂载树的实时传播不在该实现内。
