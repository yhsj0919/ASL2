package dev.asl.ng

import android.util.Log
import dev.asl.ng.runtime.DesktopSession
import dev.asl.ng.runtime.Fusion
import dev.asl.ng.runtime.GuestExecution

import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap

// Keep Plasma on its own D-Bus and give the browser its scoped NG process tree.
internal class KdeBrowser(private val dir: File, private val runtime: Fusion, private val dpi: Int,
                         private val uid: Long, private val pulse: String?,
                         private val video: Map<String, String>, private val token: String,
                         private val trace: Boolean) : AutoCloseable {
    companion object {
        fun prepare(context: android.content.Context, dir: File, runtime: Fusion): String? {
            val entries = try { runtime.embeddedLaunchers() } catch (_: IOException) { emptyMap() }
            File(dir, "embedded.list").writeText(entries.entries.joinToString("\n") { "${it.key}\t${it.value}" })
            // 桌面启动后才安装浏览器也要走同一条受监督启动路径。
            context.assets.open("kde/browser-entry.py").use { input ->
                File(dir, "browser-entry.py").outputStream().use { input.copyTo(it) }
            }
            val token = java.util.UUID.randomUUID().toString()
            File(dir, "kde-browser").writeText("""
                set -eu
                printf 'ASL_KDE_BROWSER_$token:%s\n' "$(printf '%s\n' "${'$'}XDG_RUNTIME_DIR/${'$'}WAYLAND_DISPLAY" "${'$'}{DBUS_SESSION_BUS_ADDRESS:-}" "${'$'}{DISPLAY:-}" "${'$'}{XAUTHORITY:-}" "${'$'}@" | base64 -w 0)" >&2
            """.trimIndent())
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
        if (lines.size < 4) return
        val desktop = DesktopSession.environment(lines[0], lines[1], lines[2], lines[3])
        if (desktop.isEmpty()) return
        val entry = lines.getOrNull(4)?.takeIf { it.startsWith("desktop:") }
        val binary = if (entry == null) "/usr/bin/google-chrome-stable"
            else runtime.embeddedLaunchers()[entry.removePrefix("desktop:")] ?: return
        val args = listOf(binary) + lines.drop(if (entry == null) 4 else 5).filter {
            it == "--incognito" || it.startsWith("https://") || it.startsWith("http://") || it.startsWith("file://")
        }
        val child = runtime.start(args, dir, trace, false, null, dpi, uid) {
            buildMap {
                putAll(desktop)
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
