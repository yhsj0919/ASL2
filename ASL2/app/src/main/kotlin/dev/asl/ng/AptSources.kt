package dev.asl.ng

import android.content.Context
import dev.asl.ng.runtime.LinuxSpace
import java.io.IOException
import java.net.URI

internal enum class UbuntuMirror(val label: String, val uri: String) {
    SNAPSHOT("ASL 快照（默认）", "https://snapshot.ubuntu.com/ubuntu/20261222T000000Z/"),
    OFFICIAL("Ubuntu 官方", "https://ports.ubuntu.com/ubuntu-ports/"),
    USTC("中国科大镜像", "https://mirrors.ustc.edu.cn/ubuntu-ports/"),
    TUNA("清华大学镜像", "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports/"),
}

internal class AptSources(private val context: Context, private val space: LinuxSpace) {
    private fun <T> transaction(block: UbuntuPackages.() -> T) =
        UbuntuPackages.transact(context, space, {}, block)

    fun read() = transaction {
        val config = readSources()
        listOf(config.mirror.uri) to config.custom
    }

    fun select(mirror: UbuntuMirror) = transaction {
        val config = readSources()
        replaceSourceFile(AptConfig.UBUNTU, config.switched(mirror))
    }

    fun add(input: String) = transaction {
        val config = readSources()
        val line = AptConfig.validate(input)
        require(line !in config.custom) { "此软件源已添加" }
        val key = line.substringAfter("signed-by=").substringBefore(']')
        run(listOf("/usr/bin/test", "-s", key))
        replaceSourceFile(AptConfig.EXTRA, config.extra.trimEnd().let {
            if (it.isEmpty()) "$line\n" else "$it\n$line\n"
        })
    }

    fun remove(line: String) = transaction {
        val config = readSources()
        require(line in config.custom) { "此软件源已移除" }
        replaceSourceFile(AptConfig.EXTRA, config.extra.lineSequence()
            .filterNot { it.trim() == line }.joinToString("\n"))
    }

    fun refresh() = transaction { this.refresh() }
}

/** The primary stanza stays in the guest. An unconfigured space keeps the pinned ASL snapshot. */
internal class AptConfig(ubuntu: String, val extra: String) {
    private val newline = if ("\r\n" in ubuntu) "\r\n" else "\n"
    private val source = ubuntu.replace("\r\n", "\n")
    val custom = extra.lineSequence().map(String::trim).filter { it.startsWith("deb ") }.toList()
    val mirror = if (!source.startsWith(TAG)) UbuntuMirror.SNAPSHOT else {
        val uris = uriField.findAll(source).map { it.value.substringAfter(':').trim().trimEnd('/') }.toList()
        UbuntuMirror.entries.firstOrNull { it.uri.trimEnd('/') in uris }
            ?: throw IOException("当前空间的 Ubuntu 镜像配置已变更，请检查 $UBUNTU")
    }

    fun primary(mirror: UbuntuMirror = this.mirror): String = """
        Types: deb
        URIs: ${mirror.uri}
        Suites: resolute resolute-updates resolute-security
        Components: main universe restricted multiverse
        Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg
    """.trimIndent() + "\n" + if (mirror == UbuntuMirror.SNAPSHOT) "$validity\n" else ""

    fun switched(next: UbuntuMirror): String {
        if (source.isBlank()) return TAG + primary(next)
        var count = 0
        val updated = stanzas.replace(source.removePrefix(TAG)) { part ->
            // Group continuation lines with their field, including inline signing keys.
            val fields = part.value.removeSuffix("\n").split(fieldBreak)
            val targets = fields.filter { uriField.matches(it) && official.matches(it.substringAfter(':').trim()) }
            if (targets.isEmpty()) return@replace part.value
            count++
            val snapshot = next == UbuntuMirror.SNAPSHOT
            val previouslySnapshot = targets.any {
                it.substringAfter(':').trim().trimEnd('/') == UbuntuMirror.SNAPSHOT.uri.trimEnd('/')
            }
            val rewritten = fields.filterNot {
                (snapshot || previouslySnapshot) && it.substringBefore(':').equals("Check-Valid-Until", ignoreCase = true)
            }.map { if (it in targets) "URIs: ${next.uri}" else it }.toMutableList()
            if (snapshot) rewritten.add(validity)
            rewritten.joinToString("\n") + if (part.value.endsWith('\n')) "\n" else ""
        }
        require(count > 0) { "未找到可切换的 Ubuntu 镜像，原文件未修改" }
        return (TAG + updated).replace("\n", newline)
    }

    companion object {
        const val UBUNTU = "/etc/apt/sources.list.d/ubuntu.sources"
        const val EXTRA = "/etc/apt/sources.list.d/asl-custom.list"
        private const val TAG = "# ASL Ubuntu ARM64\n"
        private const val validity = "Check-Valid-Until: no"
        private val official = Regex("""https?://(?:(?:archive\.ubuntu\.com|security\.ubuntu\.com|ports\.ubuntu\.com|mirrors\.ustc\.edu\.cn|mirrors\.tuna\.tsinghua\.edu\.cn)/ubuntu(?:-ports)?/?|snapshot\.ubuntu\.com/ubuntu/20261222T000000Z/?)""")
        private val uriField = Regex("""(?im)^URIs:[^\n]*(?:\n[ \t]+[^\n]+)*""")
        private val stanzas = Regex("""(?m)^[^\n]+(?:\n(?![ \t]*(?:\n|\z))[^\n]+)*\n?""")
        private val fieldBreak = Regex("""\n(?![ \t])""")

        fun validate(input: String): String {
            val line = input.trim()
            val fields = Regex("""deb \[(?:arch=arm64 )?signed-by=/(?:etc/apt/keyrings|usr/share/keyrings)/[A-Za-z0-9_.+-]+\.(?:asc|gpg)\] (\S+) ([A-Za-z0-9_.+/-]+)(?: ([A-Za-z0-9_.+-]+(?: [A-Za-z0-9_.+-]+)*))?""").matchEntire(line)
            require(fields != null) { "请输入含 signed-by 密钥路径的单行 deb 源" }
            val url = URI(fields.groupValues[1])
            require(url.scheme in listOf("http", "https") && url.host != null && url.userInfo == null && url.fragment == null) {
                "请输入有效的 HTTP 或 HTTPS 仓库地址"
            }
            require(fields.groupValues[2].endsWith("/") == fields.groupValues[3].isEmpty()) {
                "普通仓库须填写组件，平面仓库须以 / 结束发行套件"
            }
            require(line.length <= 4096) { "软件源太长" }
            return line
        }
    }
}
