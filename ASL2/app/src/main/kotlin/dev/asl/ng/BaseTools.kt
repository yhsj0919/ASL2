package dev.asl.ng

import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import java.io.IOException

internal object BaseTools {
    fun install(space: LinuxSpace, progress: (String) -> Unit = {}): Boolean {
        // 按镜像自带的 apk 选择安装器。ABI、身份和权限兼容由 NG 负责。
        // APK-02: 合并 /usr 的系统可能只提供 /usr/bin/apk，优先使用镜像实际路径。
        val apkPath = listOf("/usr/bin/apk", "/usr/sbin/apk", "/sbin/apk", "/bin/apk")
            .firstOrNull { space.hasExecutable(it) }
        val apk = apkPath != null
        // ROOTFS-03: opkg 版和 apk 版固件共用架构，按实际工具选择初始化路径。
        val opkg = space.hasExecutable("/bin/opkg")
        val portage = space.hasExecutable("/usr/bin/emerge")
        // GLIBC-ARM64: 启动、线程注册和动态库升级的兼容统一在 NG，
        // 这里仅向各发行版申请基础软件，不插入或覆盖包管理器的版本策略。
        val script = when (when {
            apk -> "apk"
            opkg -> "opkg"
            portage -> "portage"
            else -> space.id().distribution()
        }) {
            "debian", "debian12", "ubuntu24" -> """
                export DEBIAN_FRONTEND=noninteractive
                apt-get -o Acquire::Retries=2 update
                apt-get -o Acquire::Retries=2 install -y --no-install-recommends sudo net-tools iputils-ping dnsutils curl wget tar gzip xz-utils unzip nano less procps
            """
            "kali" -> """
                export DEBIAN_FRONTEND=noninteractive
                apt-get -o Acquire::Retries=2 update
                apt-get install -y --no-install-recommends sudo
            """
            "arch" -> """
                for account in root alarm; do
                    if id "${'$'}account" >/dev/null 2>&1; then usermod -L "${'$'}account"; fi
                done
                if ! command -v sudo >/dev/null; then
                    (
                        conf=$(mktemp)
                        trap 'rm -f "${'$'}conf"; gpgconf --homedir /etc/pacman.d/gnupg --kill gpg-agent || true' EXIT
                        pacman-key --init
                        pacman-key --populate archlinuxarm
                        # Android may lack Landlock. Limit the fallback to this transaction.
                        if ! LC_ALL=C pacman -Sy --noconfirm >"${'$'}conf" 2>&1; then
                            cat "${'$'}conf"
                            grep -q 'Landlock is not supported' "${'$'}conf" || exit 1
                            sed 's/^#DisableSandboxFilesystem/DisableSandboxFilesystem/' /etc/pacman.conf > "${'$'}conf"
                            pacman --config "${'$'}conf" -Sy --noconfirm --needed openssl-3 openssl sudo
                        else
                            pacman -S --noconfirm --needed openssl-3 openssl sudo
                        fi
                    )
                fi
            """
            "suse" -> """
                if ! command -v sudo >/dev/null; then
                    zypper --non-interactive install --no-recommends sudo
                fi
            """
            "void" -> """
                command -v sudo >/dev/null || xbps-install -Sy sudo
            """
            // Portage stage3 可能还没有软件树。按镜像 profile 和签名策略取包，
            // 不改 init、USE 或全局屏蔽。OpenRC 没有匹配的 logger 二进制包时，
            // 让解析器给 virtual/mta 选择另一提供者，不跳过 sudo 的依赖检查。
            "portage" -> """
                command -v useradd
                command -v chpasswd
                if ! command -v sudo >/dev/null; then
                    getuto
                    if ! test -f /var/db/repos/gentoo/profiles/repo_name; then
                        GENTOO_MIRRORS=https://distfiles.gentoo.org emerge-webrsync
                    fi
                    set -- --oneshot --getbinpkgonly --binpkg-respect-use=y
                    if ! plan=$(LC_ALL=C emerge --pretend "$@" app-admin/sudo 2>&1); then
                        case "${'$'}plan" in
                            *virtual/logger*mail-mta/nullmailer*) ;;
                            *) printf '%s\n' "${'$'}plan"; exit 1 ;;
                        esac
                        set -- "$@" --exclude mail-mta/nullmailer
                    fi
                    emerge "$@" app-admin/sudo
                fi
            """
            "opkg" -> """
                # 未运行 init 的镜像不会自动准备包管理器锁目录。
                mkdir -p /var/lock /var/run /var/opkg-lists
                opkg update
                opkg install shadow-useradd shadow-groupadd shadow-usermod shadow-chpasswd sudo
            """
            "apk" -> """
                $apkPath --version
                if command -v doas && command -v useradd && command -v chpasswd && [ -z "$( $apkPath --no-cache search -e sudo )" ]; then
                    echo '当前仓库未提供 sudo，仅创建普通用户'
                elif command -v useradd && command -v chpasswd; then
                    $apkPath add --no-cache sudo
                else
                    $apkPath add --no-cache shadow sudo
                fi
            """
            "rockylinux", "almalinux" -> """
                dnf -y --setopt=install_weak_deps=False install sudo
            """
            "fedora" -> """
                dnf -y --setopt=install_weak_deps=False install sudo net-tools iproute /usr/bin/curl ca-certificates tar gzip xz nano less procps-ng
            """
            else -> error("不支持的发行版")
        }
        val wheel = apk || opkg || portage || space.id().distribution() in setOf("void", "arch", "suse")
        runTools(space, script.trimIndent(), progress)
        if (!apk && !opkg) {
            progress("正在配置中文语言环境")
            runTools(space, ChineseLocale.packages, progress)
            runTools(space, ChineseLocale.configure, progress)
            space.setFallbackLocale(ChineseLocale.DEFAULT)
        }
        val available = SpaceAccounts(space).prepareAdministration(wheel)
        if (!available && !apk && !portage) throw IOException("基础工具安装后未找到 sudo")
        return available
    }

    private fun runTools(space: LinuxSpace, script: String, progress: (String) -> Unit) {
        space.startPackageSetup(script).use { process ->
            val tail = ArrayDeque<String>()
            process.output().bufferedReader().forEachLine {
                progress(it)
                if (tail.size == 10) tail.removeFirst()
                tail.addLast(it)
            }
            if (!process.await().succeeded()) throw IOException("基础工具安装失败\n" + tail.joinToString("\n"))
        }
    }
}
