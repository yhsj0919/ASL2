package dev.asl.ng

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import dev.asl.ng.runtime.Fusion
import dev.asl.ng.runtime.GuestCamera
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import dev.asl.ng.runtime.SpaceServices

/** 只允许独立验收包的 Ubuntu 51。安装、按空间授权、启动预览相互独立，入口不申请安卓权限也不拍照。 */
class CameraTrialActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (state != null || !isAcceptancePackage) return finish()
        val test = intent.getStringExtra("test") ?: return finish()
        val space = LinuxSpace(this, NUMBER)
        Thread({
            try {
                check(space.isReady) { "Ubuntu $NUMBER is missing" }
                val height = intent.getIntExtra("height", -1)
                val rotation = if ((test == "launch" || test == "rotate") && intent.hasExtra("rotation")) {
                    intent.getIntExtra("rotation", -1).also {
                        require(it in setOf(0, 90, 180, 270)) { "rotation must be 0, 90, 180 or 270" }
                    }
                } else null
                val request = when (test) {
                    "install" -> { prepare(space); null }
                    "launch" -> preview(space)
                    "status", "front", "back", "off", "quality", "rotate" -> null
                    else -> error("unknown trial")
                }
                runOnUiThread {
                    try {
                        // LinuxCamera 的可见窗口和发布器归主线程管理，切换时复用设置页的授权逻辑。
                        when (test) {
                            "status" -> if (LinuxCamera.granted(this)) {
                                val profiles = GuestCamera.profiles(applicationContext, LinuxCamera.front(this, space))
                                Log.i(TAG, "available heights=${profiles.map { it.height }.distinct()}")
                            }
                            "front", "back" -> {
                                check(LinuxCamera.granted(this)) { "Android camera permission not granted" }
                                LinuxCamera.configure(this, space, true, test == "front")
                            }
                            "rotate" -> {
                                check(LinuxCamera.enabled(this, space))
                                GuestCamera.testRotation = rotation
                                LinuxCamera.configure(this, space, true, LinuxCamera.front(this, space))
                            }
                            "quality" -> {
                                // 前后镜头支持的实际像素不同，不能把常见的三档高度当成所有机型的能力。
                                val heights = GuestCamera.profiles(applicationContext, LinuxCamera.front(this, space))
                                    .map { it.height }.distinct()
                                require(height in heights) { "unsupported height=$height, available=$heights" }
                                LinuxCamera.setQuality(this, space, height)
                                Log.i(TAG, "requested height=$height available=$heights")
                            }
                            "off" -> {
                                GuestCamera.testRotation = null
                                LinuxCamera.configure(this, space, false, LinuxCamera.front(this, space))
                            }
                        }
                        if (request != null) {
                            // 仅本次独立包预览使用模拟角度。未传时跟随真实显示，不持久化或修改系统设置。
                            GuestCamera.testRotation = rotation
                            startActivity(request)
                            Log.i(TAG, "preview rotation=${rotation ?: "display"}")
                        }
                        Log.i(TAG, "DONE $test granted=${LinuxCamera.granted(this)} " +
                            "enabled=${LinuxCamera.enabled(this, space)} front=${LinuxCamera.front(this, space)}")
                    } catch (e: Exception) {
                        if (request != null) GuestCamera.testRotation = null
                        Log.e(TAG, "FAIL $test", e)
                    } finally { finish() }
                }
            } catch (e: Exception) {
                Log.e(TAG, "FAIL $test", e)
                runOnUiThread { finish() }
            }
        }, "ng-camera-qa").start()
    }

    private fun prepare(space: LinuxSpace) {
        // 与设置页的 PipeWire 发布器使用相同的系统组件。--no-upgrade 只保护显式指定的包，
        // 先模拟检查依赖，再在 dpkg 解包前拦截已安装包，避免覆盖测试空间里的现有软件。
        // Ubuntu 26.04 的 snapshot 是虚拟包，明确选用原仓库提供它的 GNOME 软件包。
        val packages = listOf("--no-upgrade", "gnome-snapshot", "python3", "dbus-daemon", "pipewire",
            "pipewire-bin", "wireplumber", "gstreamer1.0-tools", "gstreamer1.0-plugins-good",
            "gstreamer1.0-plugins-bad", "gstreamer1.0-pipewire")
        val plan = ArrayList<String>()
        UbuntuPackages.transact(this, space, { line -> plan.add(line.trim()) }) {
            refresh()
            plan.clear()
            install(listOf("--simulate") + packages)
            check(plan.any { it.startsWith("0 upgraded, ") && ", 0 to remove" in it } &&
                plan.none { it.startsWith("Remv ") || it.startsWith("Inst ") && " [" in it.substringBefore(" (") }) {
                "APT plan not limited to new packages, see ASLPackages"
            }
            val newPackagesOnly = """
                set -eu
                while IFS= read -r file; do
                    pkg=$(dpkg-deb -f "${'$'}file" Package)
                    if dpkg-query -W -f='${'$'}{db:Status-Status}' "${'$'}pkg" 2>/dev/null | grep -qx installed; then
                        echo "Refusing to replace ${'$'}pkg" >&2
                        exit 1
                    fi
                done
            """.trimIndent()
            install(listOf("-o", "DPkg::Pre-Install-Pkgs::=$newPackagesOnly") + packages)
        }
        check(programs.any { space.hasExecutable("/usr/bin/$it") }) { "Snapshot executable unavailable" }
    }

    private fun preview(space: LinuxSpace): Intent {
        val account = checkNotNull(SpaceAccounts(space).selected()) { "Select a normal account" }
        val app = Fusion(space).apps().single { it.id().equals("org.gnome.Snapshot.desktop", true) }
        check(app.args().single().removePrefix("/usr/bin/") in programs)
        val occupied = FusionWindowRegistry.active(this)
        check(occupied.values.none { it == null || it.space == NUMBER && it.args == app.args() }) {
            "Please close the previous preview first"
        }
        val slot = FusionWindowRegistry.slots.indices.first { it !in occupied }
        SpaceServices.forSpace(space.id()).startConfigured(space, false)
        return Intent(this, FusionWindowRegistry.slots[slot]).putExtra("space", NUMBER)
            .putExtra("desktopId", app.id()).putExtra("accountUid", account.uid())
            .putExtra("graphicsOverride", devicePrefs(space).getString("graphics.${app.id()}", "default"))
            .putExtra("title", app.title()).putExtra("x11", app.x11())
            .putExtra("args", app.args().toTypedArray())
            .putExtra("requestedAtNanos", SystemClock.elapsedRealtimeNanos())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private companion object {
        const val NUMBER = 51
        const val TAG = "NGCameraQA"
        val programs = setOf("snapshot", "gnome-snapshot")
    }
}
