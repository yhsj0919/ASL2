package dev.asl.ng

import dev.asl.ng.runtime.GuestLocales

/**
 * 初始化只负责选择语言。使用镜像自己的语言包、localedef 和源文件，
 * 不复制其他空间的二进制语言数据，也不让 musl 的引导工具误触发 glibc 安装。
 */
internal object ChineseLocale {
    private const val REGION = "zh_CN"
    const val DEFAULT = "$REGION.UTF-8"
    val configure = GuestLocales.generate(REGION)

    // 使用基础安装已更新过的仓库。安装完毕后必须另启客体命令，以便 NG
    // 重新检查包管理器可能已替换的 locale-archive 与 glibc。
    val packages = GuestLocales.probe(REGION) + """
        export LC_ALL=C
        if ! ng_has_locale && [ ! -f /usr/share/i18n/locales/zh_CN ]; then
            if command -v apt-get >/dev/null; then
                DEBIAN_FRONTEND=noninteractive apt-get -y --no-install-recommends install locales
            elif command -v zypper >/dev/null; then
                zypper --non-interactive install --no-recommends glibc-locale
            elif command -v dnf >/dev/null; then
                dnf -y --setopt=install_weak_deps=False install glibc-langpack-zh
            fi
        fi
    """.trimIndent()
}
