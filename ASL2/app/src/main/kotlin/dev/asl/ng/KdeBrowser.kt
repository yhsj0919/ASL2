package dev.asl.ng

import android.util.Log
import dev.asl.ng.runtime.Fusion
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.LinuxSpace
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap

// Keep Plasma on its own D-Bus and give the browser its scoped NG process tree.
internal class KdeBrowser(private val dir: File, private val runtime: Fusion, private val dpi: Int,
                         private val uid: Long, private val pulse: String?,
                         private val video: Map<String, String>, private val token: String,
                         private val trace: Boolean) : AutoCloseable {
    companion object {
        fun prepare(space: LinuxSpace, dir: File): String? {
            // 旧空间副本可能留下指向原空间的绝对链接。可选的浏览器启动器不能
            // 跨根目录读取，也不能因为文件缺失或不可读而中断整个桌面登录。
            if (!space.hasExecutable("/usr/bin/google-chrome-stable")) return null
            val desktop = "google-chrome.desktop"
            val entry = try {
                space.readTextLines("/usr/share/applications/$desktop", 262144).joinToString("\n", postfix = "\n")
            } catch (_: java.io.IOException) {
                return null
            }
            val token = java.util.UUID.randomUUID().toString()
            File(dir, "kde-browser").writeText("""
                set -eu
                printf 'ASL_KDE_BROWSER_$token:%s\n' "$(printf '%s\n' "${'$'}XDG_RUNTIME_DIR/${'$'}WAYLAND_DISPLAY" "${'$'}@" | base64 -w 0)" >&2
            """.trimIndent())
            val apps = File(dir, "kde-data/applications")
            apps.mkdirs()
            File(apps, desktop).writeText(entry.replace(
                "Exec=/usr/bin/google-chrome-stable", "Exec=/bin/bash /run/ng-display/kde-browser"))
            return token
        }
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val clients = ConcurrentHashMap.newKeySet<GuestExecution.Command>()
    @Volatile private var closed = false
    fun consume(line: String): Boolean {
        if (!line.startsWith("ASL_KDE_BROWSER_$token:")) return false
        // 仅计时，启动消息可带网址，不能把原文写入日志。
        val received = android.os.SystemClock.elapsedRealtimeNanos()
        if (!closed && line.length < 4096) executor.execute {
            try {
                val entered = android.os.SystemClock.elapsedRealtimeNanos()
                val bytes = android.util.Base64.decode(line.substringAfter(':'), android.util.Base64.DEFAULT)
                launch(bytes.toString(Charsets.UTF_8).lines())
                if (trace) Log.i("NGStartTiming", "KDE receivedMs=${received / 1000000} " +
                    "queueUs=${(entered - received) / 1000} launchUs=${(android.os.SystemClock.elapsedRealtimeNanos() - entered) / 1000}")
            } catch (e: Exception) { Log.e("NGKde", "Browser launch failed", e) }
        }
        return true
    }

    private fun launch(lines: List<String>) {
        if (closed) return
        val display = lines.firstOrNull() ?: return
        if (!display.matches(Regex("/tmp/asl-kde\\.[a-zA-Z0-9]{8}/wayland-[0-9]+"))) return
        val args = listOf("/usr/bin/google-chrome-stable") + lines.drop(1).filter {
            it == "--incognito" || it.startsWith("https://") || it.startsWith("http://") || it.startsWith("file://")
        }
        val child = runtime.start(args, dir, trace, false, null, dpi, uid) {
            buildMap {
                put("WAYLAND_DISPLAY", display)
                put("NG_SESSION_BIN", "1")
                put("XDG_CURRENT_DESKTOP", "KDE")
                put("KDE_FULL_SESSION", "true")
                put("KDE_SESSION_VERSION", "6")
                put("XDG_CONFIG_DIRS", "/opt/asl-kde/defaults:/etc/xdg")
                pulse?.let { put("PULSE_SERVER", it) }
                putAll(video)
            }
        }
        clients.add(child)
        if (closed) child.stop()
        Thread({
            try {
                child.use {
                    it.output().bufferedReader().useLines { lines -> lines.forEach { line ->
                        // 动态加载器可在浏览器创建窗口前直接退出，单记 127 看不到缺失的依赖。
                        if ("FATAL:" in line || "error while loading shared libraries:" in line ||
                            "vkCreateInstance failed" in line || "EGL_NOT_INITIALIZED" in line)
                            Log.e("NGKde", line.take(256))
                    } }
                    Log.i("NGKde", it.await().toString())
                }
            } catch (e: Exception) { Log.w("NGKde", "Browser stopped", e) }
            finally { clients.remove(child) }
        }, "kde-browser").start()
    }

    override fun close() {
        closed = true
        executor.shutdown()
        clients.forEach { it.stop() }
    }
}
