package dev.asl.ng

/** 独立包只运行发行版自己的包管理器。记录升级前后实际版本，仓库已最新时
 * 不把空事务当成换过版本。正式包不包含这些联网验收命令。 */
internal object GlibcUpgrade {
    fun info(distro: String): String {
        val version = when (distro) {
            "ubuntu24", "debian", "debian12", "kali" -> "dpkg-query -W libc6"
            "arch" -> "pacman -Q glibc"
            "void" -> "xbps-query -p pkgver glibc"
            "gentoo" -> "portageq best_version / sys-libs/glibc"
            else -> "rpm -q glibc"
        }
        return """
            test ! -e /etc/apt/preferences.d/00-ng-loader.pref
            if test -L /etc/mtab; then
                head -n 1 /etc/mtab | grep -q ' / '
                echo NG_MTAB_LINK_OK
            fi
            v=$($version)
            echo NG_VERSION "${'$'}v"
            getconf GNU_LIBC_VERSION
            grep ^Seccomp: /proc/self/status
        """.trimIndent()
    }

    fun command(distro: String): String? = when (distro) {
        "ubuntu24", "debian", "debian12", "kali" -> """
            export DEBIAN_FRONTEND=noninteractive
            apt-get -y --no-install-recommends --only-upgrade --reinstall install libc6 libc-bin
            dpkg --audit
            apt-get check
            cd /
            grep -E '(libc\.so\.6|ld-linux-aarch64\.so\.1)$' /var/lib/dpkg/info/libc6:arm64.md5sums | md5sum -c -
        """
        "almalinux", "rockylinux", "fedora" -> """
            dnf -y --setopt=install_weak_deps=False upgrade 'glibc*'
            report=$(rpm -V glibc || test "$?" = 1)
            if echo "${'$'}report" | grep -E '(libc\.so\.6|ld-linux-aarch64\.so\.1)$'; then exit 51; fi
        """
        "arch" -> """
            # 和基础初始化相同，只在明确缺少 Landlock 时对本事务降级。
            conf=$(mktemp)
            trap 'rm -f "${'$'}conf"; gpgconf --homedir /etc/pacman.d/gnupg --kill gpg-agent || true' EXIT
            if ! pacman -Sy --noconfirm >"${'$'}conf" 2>&1; then
                grep -q 'Landlock is not supported' "${'$'}conf" || { cat "${'$'}conf"; exit 1; }
                sed 's/^#DisableSandboxFilesystem/DisableSandboxFilesystem/' /etc/pacman.conf > "${'$'}conf"
                pacman --config "${'$'}conf" -Syu --noconfirm
            else
                pacman -Su --noconfirm
            fi
        """
        "suse" -> "zypper --non-interactive update --no-recommends glibc"
        "void" -> """
            xbps-install -Sy xbps
            xbps-install -Sy glibc sudo
        """
        "gentoo" -> """
            export GENTOO_MIRRORS=https://distfiles.gentoo.org
            python3 -c 'import os,termios; m,s=os.openpty(); t=termios.tcgetattr(s); termios.tcsetattr(s,0,t); print("NG_PTY_ATTRIBUTES_OK")'
            test -f /var/db/repos/gentoo/profiles/repo_name
            emerge --update --oneshot --getbinpkgonly --binpkg-respect-use=y sys-libs/glibc
            echo NG_LIBC_OK
        """
        else -> null
    }
}
