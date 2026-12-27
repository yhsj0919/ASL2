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
                         private val video: Map<String, String>, private val token: String) : AutoCloseable {
    companion object {
        fun prepare(space: LinuxSpace, dir: File): String? {
            val desktop = space.guestPath("/usr/share/applications/google-chrome.desktop")
            if (!desktop.isFile || !space.guestPath("/usr/bin/google-chrome-stable").exists()) return null
            val token = java.util.UUID.randomUUID().toString()
            File(dir, "kde-browser").writeText("""
                set -eu
                printf 'ASL_KDE_BROWSER_$token:%s\n' "$(printf '%s\n' "${'$'}XDG_RUNTIME_DIR/${'$'}WAYLAND_DISPLAY" "${'$'}@" | base64 -w 0)" >&2
            """.trimIndent())
            val apps = File(dir, "kde-data/applications")
            apps.mkdirs()
            File(apps, desktop.name).writeText(desktop.readText().replace(
                "Exec=/usr/bin/google-chrome-stable", "Exec=/bin/bash /run/ng-display/kde-browser"))
            return token
        }
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val clients = ConcurrentHashMap.newKeySet<GuestExecution.Command>()
    @Volatile private var closed = false
    fun consume(line: String): Boolean {
        if (!line.startsWith("ASL_KDE_BROWSER_$token:")) return false
        if (!closed && line.length < 4096) executor.execute {
            try {
                val bytes = android.util.Base64.decode(line.substringAfter(':'), android.util.Base64.DEFAULT)
                launch(bytes.toString(Charsets.UTF_8).lines())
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
        val child = runtime.start(args, dir, false, false, null, dpi, uid) {
            buildMap {
                put("WAYLAND_DISPLAY", display)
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
                    it.output().bufferedReader().useLines { lines -> lines.forEach { line -> if (line.contains("FATAL:")) Log.e("NGKde", line.take(256)) } }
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
