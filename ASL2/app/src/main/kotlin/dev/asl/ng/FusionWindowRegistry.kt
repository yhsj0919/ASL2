package dev.asl.ng

import android.content.Context
import android.util.AtomicFile
import dev.asl.ng.runtime.LinuxSpace
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption

/** Each Android fusion window runs in a separate process. A dead process releases its slot lock. */
internal object FusionWindowRegistry {
    // Debian、Fedora 和首个 Ubuntu 都可能是 1 号。跨进程恢复和停止时必须校验完整 ID。
    data class Window(val space: Int, val args: List<String>, val uid: Long, val desktopId: String? = null,
                      val distribution: String = "ubuntu", val title: String? = null) {
        val id get() = LinuxSpace.Id(distribution, space)
    }

    val slots = listOf(FusionActivity::class.java, FusionActivity.SecondWindow::class.java)
    const val DESKTOP_SLOT = 2

    private fun channel(context: Context, slot: Int) = FileChannel.open(
        File(context.filesDir, ".fusion-window-$slot.lock").toPath(),
        StandardOpenOption.CREATE, StandardOpenOption.WRITE,
    )

    private fun record(context: Context, slot: Int) =
        AtomicFile(File(context.filesDir, ".fusion-window-$slot.json"))

    fun claim(context: Context, slot: Int, window: Window): AutoCloseable {
        val channel = channel(context, slot)
        try {
            val guard = channel.tryLock() ?: throw java.io.IOException("融合窗口已被使用")
            val target = record(context, slot)
            val output = target.startWrite()
            try {
                output.write(JSONObject().put("space", window.space).put("args", JSONArray(window.args)).put("uid", window.uid)
                    .put("desktopId", window.desktopId).put("distribution", window.distribution).put("title", window.title)
                    .toString().toByteArray(Charsets.UTF_8))
                target.finishWrite(output)
            } catch (failure: Exception) {
                target.failWrite(output)
                throw failure
            }
            return AutoCloseable {
                try {
                    target.delete()
                    guard.close()
                } finally {
                    channel.close()
                }
            }
        } catch (failure: Exception) {
            channel.close()
            throw failure
        }
    }

    fun active(context: Context, withDesktop: Boolean = false): Map<Int, Window?> = buildMap {
        val indices = if (withDesktop) 0..DESKTOP_SLOT else slots.indices
        for (slot in indices) {
            val busy = channel(context, slot).use { channel ->
                val guard = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                if (guard == null) true else {
                    guard.close()
                    false
                }
            }
            if (busy) put(slot, runCatching {
                val json = JSONObject(record(context, slot).readFully().toString(Charsets.UTF_8))
                val args = json.getJSONArray("args")
                Window(json.getInt("space"), List(args.length()) { args.getString(it) }, json.optLong("uid", -1),
                    json.optString("desktopId").takeIf { it.isNotBlank() }, json.optString("distribution", "ubuntu"),
                    json.optString("title").takeIf { it.isNotBlank() })
            }.getOrNull())
        }
    }
}
