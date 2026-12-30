package dev.asl.ng

/**
 * 旧空间可能只解包了一批软件，缺失的强依赖使后续每次 apt install 都在求解前退出。
 * 在原空间的包事务锁内先用 APT 模拟，保持同一套源、缓存和代理；不删除锁、手改
 * status 或直接解开归档。只恢复未完成的事务，升级、降级和移除都交给用户决定。
 */
internal object AptRecovery {
    enum class Mode { AUTO, PLAN, REPAIR }

    fun command(apt: List<String>, mode: Mode): List<String> {
        require(apt.first() == "/usr/bin/apt-get")
        return listOf("/usr/bin/bash", "-ec", script, "asl-apt-recovery", mode.name) + apt
    }

    // APT 的 --no-upgrade 只保护命令行直接点名的包。模拟后终端仍可能修改数据库，
    // 因而在 APT 持锁交付实际文件时再核对一次，拒绝替换任何已安装的软件包。
    private val script = """
        set -eu
        action=${'$'}1
        shift
        pending() {
            local states
            states=${'$'}(/usr/bin/dpkg-query -W -f='${'$'}{db:Status-Want} ${'$'}{db:Status-Eflag} ${'$'}{db:Status-Status} ${'$'}{binary:Package}\n') || return 1
            while read -r want error state package; do
                case "${'$'}error:${'$'}state" in
                    ok:installed|ok:config-files|ok:not-installed) continue ;;
                    ok:unpacked|ok:half-configured|ok:triggers-pending|ok:triggers-awaited)
                        case "${'$'}want" in install|hold) ;; *) echo "E: 软件包 ${'$'}package 存在未完成的移除请求" >&2; return 1 ;; esac ;;
                    *) echo "E: 请手动检查软件包 ${'$'}package (${'$'}error ${'$'}state)" >&2; return 1 ;;
                esac
                printf '%s %s\n' "${'$'}package" "${'$'}state"
            done <<< "${'$'}states"
        }
        interrupted() {
            local f
            for f in /var/lib/dpkg/updates/[0-9]*; do [ ! -f "${'$'}f" ] || return 0; done
            return 1
        }
        dirty=${'$'}(pending)
        if interrupted; then
            echo '检测到未完成的 dpkg 日志'
            [ "${'$'}action" != PLAN ] || exit 1
            /usr/bin/dpkg --force-confold --configure --pending || {
                interrupted && exit 1
                echo '正在检查未完成配置的依赖'
            }
            dirty=${'$'}(pending)
        fi
        if [ "${'$'}action" = AUTO ]; then
            [ -n "${'$'}dirty" ] || exit 0
            # 若仅等待配置且依赖齐全，交给原安装事务统一处理。新请求可能正要安装
            # 上一次维护脚本缺的工具，提前强制执行脚本会反过来阻止修复。
            if "${'$'}@" -s check >/dev/null 2>&1; then exit 0; fi
        fi
        if [ -n "${'$'}dirty" ]; then printf '待配置的软件包\n%s\n' "${'$'}dirty"; fi
        options=(--no-remove --no-upgrade --no-install-recommends --fix-broken -o DPkg::Options::=--force-confold)
        plan=${'$'}("${'$'}@" -s "${'$'}{options[@]}" install) || { printf '%s\n' "${'$'}plan"; exit 1; }
        printf '%s\n' "${'$'}plan"
        while read -r step package rest; do
            case "${'$'}step" in
                Remv|Purg) echo "E: 处理依赖需要移除 ${'$'}package，已停止" >&2; exit 1 ;;
                Inst) case "${'$'}rest" in
                    '('* ) ;;
                    *) echo "E: 处理依赖需要替换 ${'$'}package，已停止" >&2; exit 1 ;;
                esac ;;
            esac
        done <<< "${'$'}plan"
        [ "${'$'}action" != PLAN ] || exit 0
        guard='set -eu
        while IFS= read -r deb; do
            name=${'$'}(/usr/bin/dpkg-deb -f "${'$'}deb" Package)
            [ -n "${'$'}name" ] || exit 1
            if state=${'$'}(/usr/bin/dpkg-query -W -f="\${'$'}{db:Status-Status}" "${'$'}name" 2>/dev/null); then
                case "${'$'}state" in
                    not-installed|config-files) ;;
                    *) echo "E: 恢复事务不能替换 ${'$'}name" >&2; exit 1 ;;
                esac
            else
                [ "${'$'}?" = 1 ] || exit 1
            fi
        done'
        echo '正在补齐缺失依赖并继续配置软件包'
        "${'$'}@" -y "${'$'}{options[@]}" -o "DPkg::Pre-Install-Pkgs::=${'$'}guard" install
        "${'$'}@" check
        dirty=${'$'}(pending)
        if [ -n "${'$'}dirty" ]; then printf 'E: 仍有软件包尚未配置\n%s\n' "${'$'}dirty" >&2; exit 1; fi
        if [ "${'$'}action" = REPAIR ]; then
            audit=${'$'}(/usr/bin/dpkg --audit)
            if [ -n "${'$'}audit" ]; then printf 'E: dpkg 审计未通过\n%s\n' "${'$'}audit" >&2; exit 1; fi
        fi
    """.trimIndent()
}
