package dev.asl.ng

// dpkg 在维护脚本失败后仍会运行触发器。单独保留首个具体原因，避免首页
// 把“命令不存在”截掉，只剩 APT 的通用失败码或读取数据库的进度。
internal class PackageOutput {
    private val tail = ArrayDeque<String>()
    private val errors = linkedSetOf<String>()
    private var reason: String? = null

    fun add(line: String) {
        val text = line.trim()
        if (text.isEmpty() || text.startsWith("(Reading database")) return
        if (reason == null) {
            val missing = missingCommand.find(text)?.groupValues?.get(1)
            reason = when {
                missing != null -> "缺少命令 $missing"
                text.contains("Permission denied") || text.contains("No space left on device") ||
                    text.contains("dependency problems prevent configuration") ||
                    text.contains("No such file or directory") -> text
                else -> null
            }
        }
        if (errors.size < 5 && (text.startsWith("Exception:") || text.startsWith("dpkg: error") ||
                text.startsWith("E:") || text.startsWith("error running ") ||
                text.endsWith("command not found") || text.endsWith(": not found") ||
                text.contains("failed with exit status"))) errors.add(text)
        if (tail.size == 20) tail.removeFirst()
        tail.addLast(text)
    }

    // 调用方已 join 输出线程，避免失败时再读 APT 日志或跨空间读取历史记录。
    fun details(root: String): String {
        val dir = root.trimEnd('/')
        // Android 主用户的两种私有路径指向同一位置。按完整目录名匹配，
        // 避免将另一个编号相近的空间误报为当前客体根目录。
        val aliases = when {
            dir.startsWith("/data/data/") -> listOf(dir, dir.replaceFirst("/data/data/", "/data/user/0/"))
            dir.startsWith("/data/user/0/") -> listOf(dir, dir.replaceFirst("/data/user/0/", "/data/data/"))
            else -> listOf(dir)
        }
        val rootPath = Regex(aliases.joinToString("|", "(?:", ")") { Regex.escape(it) } +
            """(?:/|(?=$|[\s'":,)]))""")
        return (listOfNotNull(reason) + errors + tail)
            .map { if (dir.isEmpty()) it else rootPath.replace(it, "/") }
            .distinct().joinToString("\n")
    }

    private companion object {
        val missingCommand = Regex("""(?:^|: )([^\s:]+): (?:command )?not found$""")
    }
}
