package dev.asl.ng

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import dev.asl.ng.runtime.ComponentVersions
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.util.UUID

/** 仅独立包。两个普通空间在真实图形入口交错运行。原设置在首次选择前保存，
 * 重启仍可恢复，不覆盖已有可执行文件，不接收外部命令或路径。 */
class VenusTrialActivity : Activity() {
    @Suppress("DEPRECATION")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (state != null || packageName != "dev.asl.ng.acceptance" ||
            packageManager.getActivityInfo(componentName, 0).permission != Manifest.permission.DUMP) return finish()
        val n = intent.getIntExtra("space", -1)
        val test = intent.getStringExtra("test")
        if (n < 1) return finish()
        Thread({
            try {
                val space = LinuxSpace(this, n)
                check(space.isReady)
                val id = space.id()
                val state = getSharedPreferences("venus-qa-$n", MODE_PRIVATE)
                val available = ComponentVersions.availableDrivers(this)
                val key = "renderer-ubuntu-$n"
                val original = noBackupFilesDir.resolve(key)
                fun snapshot() {
                    if (state.contains("saved")) return
                    check(state.edit().putBoolean("saved", true)
                        .putString("renderer", original.takeIf { it.isFile }?.readText()).commit())
                }
                when (test) {
                    "select" -> {
                        val driver = intent.getStringExtra("driver") ?: "venus"
                        require(driver in available)
                        snapshot()
                        ComponentVersions.selectGraphics(this, id, driver)
                        check(graphicsMode(this, space) == driver)
                    }
                    "probe" -> {
                        check(FusionWindowRegistry.active(this).isEmpty())
                        val uid = checkNotNull(SpaceAccounts(space).selected()).uid()
                        val bytes = assets.open("ng-vulkan-transfer").use { it.readBytes() }
                        val token = UUID.randomUUID().toString()
                        val path = "/tmp/ng-venus-$token"
                        val file = space.guestPath(path)
                        Files.write(file.toPath(), bytes, CREATE_NEW)
                        check(state.edit().putBoolean(token, true).commit())
                        check(file.setReadable(true, false) && file.setExecutable(true, false))
                        runOnUiThread {
                            startActivity(Intent(this, FusionActivity::class.java)
                                .putExtra("space", n).putExtra("accountUid", uid)
                                .putExtra("title", "Vulkan 传输验证").putExtra("args", arrayOf(path))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    }
                    "bench", "score", "offscreen" -> {
                        // 复用 DesktopTrialActivity 临时解包的发行版原生工具。固定场景与
                        // 输出尺寸，让三个后端在同一普通用户下运行，不改桌面分辨率。
                        check(FusionWindowRegistry.active(this, withDesktop = true).isEmpty())
                        val folder = checkNotNull(intent.getStringExtra("bench"))
                        require(folder.matches(Regex("ngbench[.][A-Za-z0-9]{8}")))
                        val prefix = "/tmp/$folder/usr"
                        val binary = "$prefix/bin/glmark2-es2-wayland"
                        check(Files.isRegularFile(space.guestPath(binary).toPath(), NOFOLLOW_LINKS))
                        val args = mutableListOf(binary, "--data-path", "$prefix/share/glmark2", "--size", "1920x1080")
                        if (test == "bench") args.addAll(listOf("-b", "build:use-vbo=true:duration=24"))
                        if (test == "offscreen") args.add("--off-screen")
                        val uid = checkNotNull(SpaceAccounts(space).selected()).uid()
                        runOnUiThread {
                            startActivity(Intent(this, FusionActivity::class.java)
                                .putExtra("space", n).putExtra("accountUid", uid)
                                .putExtra("qaBenchmarkOutput", true)
                                .putExtra("title", "glmark2 ES 2.0").putExtra("args", args.toTypedArray())
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    }
                    "desktop" -> {
                        check(FusionWindowRegistry.active(this, withDesktop = true).isEmpty())
                        check(KdeDesktopActivity.missingPrograms(space).isEmpty())
                        check(state.edit().putBoolean("desktop", true).commit())
                        runOnUiThread { KdeDesktopActivity.open(this, space, android.widget.TextView(this)) }
                    }
                    "stop" -> {
                        check(state.getBoolean("desktop", false))
                        check(FusionWindowRegistry.active(this, withDesktop = true).values.any { it?.id == id })
                        KdeDesktopActivity.stop(this, id)
                        state.edit().remove("desktop").commit()
                    }
                    "restore" -> {
                        check(FusionWindowRegistry.active(this, withDesktop = true).values.none { it == null || it.id == id })
                        if (state.contains("saved")) {
                            val saved = state.getString("renderer", null)
                            if (saved == null) Files.deleteIfExists(original.toPath())
                            else {
                                ComponentVersions.selectGraphics(this, id, saved.trim())
                                if (original.readText() != saved) original.writeText(saved)
                            }
                        }
                        val data = assets.open("ng-vulkan-transfer").use { it.readBytes() }
                        for (token in state.all.keys.filter { runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false) }) {
                            val path = space.guestPath("/tmp/ng-venus-$token").toPath()
                            if (Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) == data.size.toLong() &&
                                Files.readAllBytes(path).contentEquals(data)) Files.delete(path)
                        }
                        check(state.edit().clear().commit())
                    }
                    "inspect" -> Unit
                    else -> error("Invalid operation")
                }
                Log.i("NGVenusQA", "DONE $n $test drivers=$available mode=${graphicsMode(this, space)}")
            } catch (e: Exception) {
                Log.e("NGVenusQA", "FAIL $n $test", e)
            } finally { runOnUiThread { finish() } }
        }, "ng-venus-qa").start()
    }
}
