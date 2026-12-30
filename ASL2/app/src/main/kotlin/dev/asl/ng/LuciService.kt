package dev.asl.ng

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.LinuxSpace
import java.net.Inet4Address
import dev.asl.ng.runtime.SpaceServices

// 无 procd 的空间仅启动管理页所需的三个进程。不运行路由器启动脚本，避免修改宿主网络。
internal object LuciService {
    private fun run(space: LinuxSpace, args: List<String>, input: ByteArray? = null) {
        space.startMuslService(args).use { cmd ->
            cmd.input().use { if (input != null) it.write(input) }
            // ubus 握手也可能阻塞，此处为短命令限定等待，避免占住整个看板。
            repeat(100) { if (cmd.isAlive) Thread.sleep(100) }
            check(!cmd.isAlive) { args.first() + " 等待服务超时" }
            val msg = cmd.output().bufferedReader().readText()
            check(cmd.await().succeeded()) { args.first() + " 失败 " + if (input == null) msg.takeLast(180) else "" }
        }
    }

    private fun SpaceServices.Group.daemon(space: LinuxSpace, vararg args: String) {
        // Android 应用无法提供路由器的邻居表。24.10 的 luci.so 在 netlink
        // 失败时仍访问未初始化的 AVL 树。仅此管理会话加载文件与 UCI 相关插件。
        val plugins = if (args.first() == "/sbin/rpcd")
            java.util.Map.entry("/usr/lib/rpcd", listOf("file.so", "ucode.so")) else null
        val cmd = launch { space.startMuslService(args.toList(), plugins) }
        Thread.sleep(450)
        check(cmd.isAlive) { args.first() + " 启动失败" }
    }

    const val NAME = "LuCI"
    @Synchronized fun start(context: Context, space: LinuxSpace, password: String?): String? {
        val services = SpaceServices.forSpace(space.id())
        services.active.value[NAME]?.let { return it }
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val ip = cm.allNetworks.firstNotNullOfOrNull { net ->
            if (cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) null
            else cm.getLinkProperties(net)?.linkAddresses?.map { it.address }
                ?.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
        } ?: error("请连接可信局域网 Wi-Fi")
        space.prepare()
        // 只以空间内的账号为准，备份恢复和 LuCI 自行改密都无需同步应用偏好。
        fun configured(): Boolean = space.guestPath("/etc/shadow").useLines { lines ->
            val entry = lines.firstOrNull { it.startsWith("root:") }?.split(':', limit = 3)
            check(entry != null && entry.size == 3) { "无法读取管理账号" }
            val field = entry[1]
            check(!field.startsWith('!') && !field.startsWith('*')) { "root 账号已锁定，请先在终端解锁" }
            field.isNotEmpty()
        }
        if (!configured()) {
            if (password == null) {
                return null
            }
            require(password.length >= 12 && password.none { it in "\n\r:\u0000" }) { "密码至少 12 位，不能包含冒号或换行" }
            // 密码仅通过 stdin 交给原版 chpasswd。失败时不开放监听，不向日志写入输入。
            val line = "root:$password\n".toByteArray()
            try { run(space, listOf("/usr/sbin/chpasswd", "-c", "SHA512"), line) }
            finally { line.fill(0) }
            check(configured()) { "管理密码未生效" }
        }
        val board = space.guestPath("/usr/share/rpcd/ucode/asl-board")
        if (!board.exists()) {
            java.nio.file.Files.newOutputStream(board.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW).use { out ->
                context.assets.open("luci-ng-board.uc").use { it.copyTo(out) }
            }
        }
        android.system.Os.chmod(board.path, 420)
        val cert = "/etc/asl-luci.crt"
        val key = "/etc/asl-luci.key"
        if (!space.guestPath(key).exists() || !space.guestPath(cert).exists()) {
            run(space, listOf("/usr/sbin/px5g", "selfsigned", "-newkey", "rsa:2048",
                "-keyout", key, "-out", cert, "-days", "365", "-subj", "/CN=$ip"))
            android.system.Os.chmod(space.guestPath(key).path, 384)
        }
        return services.start(NAME) {
            run(space, listOf("/bin/busybox", "mkdir", "-p", "/var/run/ubus", "/var/state"))
            daemon(space, "/sbin/ubusd")
            // 验证 ubusd 真正返回欢迎消息，不只检查 socket 节点。
            android.net.LocalSocket().use { socket ->
                socket.connect(android.net.LocalSocketAddress(space.guestPath("/var/run/ubus/ubus.sock").path,
                    android.net.LocalSocketAddress.Namespace.FILESYSTEM))
                socket.soTimeout = 2500
                check(socket.inputStream.read() >= 0) { "ubusd 未响应" }
            }
            daemon(space, "/sbin/rpcd")
            run(space, listOf("/bin/ubus", "-t", "3", "call", "system", "board", "{}"))
            run(space, listOf("/bin/ubus", "list", "session"))
            daemon(space, "/usr/sbin/uhttpd", "-f", "-p", "$ip:18080", "-s", "$ip:18443", "-C", cert, "-K", key,
                "-h", "/www", "-x", "/cgi-bin", "-u", "/ubus")
            "http://$ip:18080/cgi-bin/luci/"
        }
    }
}
