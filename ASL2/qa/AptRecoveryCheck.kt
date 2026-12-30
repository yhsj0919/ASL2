package dev.asl.ng

// 单独编译 AptRecovery.kt 和本文件。测试只调用内存中的 Bash 模拟函数，
// 不读写真实包数据库，不调用本机 apt、dpkg 或设备。
fun main(args: Array<String>) {
    val shell = args.singleOrNull() ?: "bash"
    val mock = """
        set -eu
        scenario=${'$'}1
        shift
        doneInstall=no
        query() {
            if [ "${'$'}#" = 3 ]; then
                if [ "${'$'}scenario" = race ]; then echo installed; else return 1; fi
                return
            fi
            if [ "${'$'}scenario" = healthy ] || [ "${'$'}doneInstall" = yes ]; then
                echo 'install ok installed app'
            elif [ "${'$'}scenario" = interrupted-remove ]; then
                echo 'deinstall ok half-configured app'
            elif [ "${'$'}scenario" = damaged ]; then
                echo 'install reinstreq half-installed app'
            else
                echo 'install ok unpacked app'
                echo 'install ok half-configured lib'
            fi
        }
        audit() {
            [ "${'$'}1" = --audit ] || exit 34
            if [ "${'$'}scenario" = bad-audit ]; then echo corrupt; fi
        }
        deb() { echo missing; }
        apt() {
            printf 'apt %s\n' "${'$'}1" >&2
            case "${'$'}1/${'$'}{2:-}" in
                -s/check) [ "${'$'}scenario" = deferred ] ;;
                -s/--no-remove)
                    case "${'$'}scenario" in
                        remove) echo 'Remv app [1.0]' ;;
                        upgrade) echo 'Inst lib [1.0] (2.0 stable [arm64])' ;;
                        plan-failed) return 12 ;;
                        *) echo 'Inst missing (1.0 stable [arm64])'; echo 'Conf lib (1.0 stable [arm64])' ;;
                    esac ;;
                -y/--no-remove)
                    local hook=''
                    for arg do
                        case "${'$'}arg" in DPkg::Pre-Install-Pkgs::=*) hook=${'$'}{arg#*=} ;; esac
                    done
                    [ -n "${'$'}hook" ] || exit 28
                    (eval "${'$'}hook" <<< 'missing file.deb')
                    doneInstall=yes
                    echo 'applied' ;;
                check/*) [ "${'$'}doneInstall" = yes ] ;;
                *) exit 25 ;;
            esac
        }
    """.trimIndent()
    fun verify(scenario: String, mode: AptRecovery.Mode, expected: Boolean, applied: Boolean) {
        val command = AptRecovery.command(listOf("/usr/bin/apt-get"), mode)
        val script = command[2]
            .replace("/usr/bin/dpkg-query", "query")
            .replace("/usr/bin/dpkg-deb", "deb")
            .replace("/usr/bin/dpkg", "audit")
            .replace("/var/lib/dpkg/updates/", "/nonexistent-asl-qa/")
        val task = ProcessBuilder(shell, "-s", "--", scenario, mode.name, "apt")
            .redirectErrorStream(true).start()
        task.outputStream.bufferedWriter().use { it.write(mock + "\n" + script + "\n") }
        val output = task.inputStream.bufferedReader().readText()
        val result = task.waitFor()
        check((result == 0) == expected && ("applied" in output) == applied) { "$scenario $result $output" }
        if (scenario == "healthy") check("apt " !in output)
    }
    verify("healthy", AptRecovery.Mode.AUTO, expected = true, applied = false)
    verify("deferred", AptRecovery.Mode.AUTO, expected = true, applied = false)
    verify("missing", AptRecovery.Mode.AUTO, expected = true, applied = true)
    verify("missing", AptRecovery.Mode.PLAN, expected = true, applied = false)
    verify("missing", AptRecovery.Mode.REPAIR, expected = true, applied = true)
    verify("bad-audit", AptRecovery.Mode.REPAIR, expected = false, applied = true)
    for (scenario in listOf("upgrade", "remove", "race", "damaged", "interrupted-remove", "plan-failed"))
        verify(scenario, AptRecovery.Mode.REPAIR, expected = false, applied = false)
    println("AptRecovery PASS")
}
