package dev.asl.ng

import android.util.Log
import dev.asl.ng.runtime.LinuxSpace
import java.io.IOException

/** 独立验收包使用调用方的临时空间，不按发行版重建并误选 1 号空间。 */
internal object CameraGuestTools {
    private const val TAG = "NGCamTest"

    // 只检查 gst-launch 会漏掉损坏的动态插件，按发布器、保活端和测试端实际使用的元素检查。
    private val probe = """
        export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin LC_ALL=C
        ready() {
            for tool in bash python3 install awk useradd groupadd usermod chpasswd dbus-daemon dbus-run-session \
                    pipewire pw-dump pw-cli wireplumber gst-launch-1.0 gst-inspect-1.0; do
                command -v "${'$'}tool" >/dev/null || { echo "CAM_SETUP missing command ${'$'}tool"; return 1; }
            done
            for element in fdsrc rawvideoparse pipewiresink pipewiresrc identity fakesink; do
                gst-inspect-1.0 "${'$'}element" >/dev/null || { echo "CAM_SETUP missing plugin ${'$'}element"; return 1; }
            done
        }
        echo "CAM_SETUP check"
        if ready; then echo "CAM_SETUP reuse"; exit 0; fi
    """.trimIndent()

    private fun packages(distro: String) = when (distro) {
        "debian" -> """
            export DEBIAN_FRONTEND=noninteractive
            echo "CAM_SETUP apt update"
            apt-get -o Acquire::Retries=2 update
            echo "CAM_SETUP apt install"
            apt-get -o Acquire::Retries=2 install -y --no-install-recommends \
                python3 bash coreutils mawk passwd dbus-daemon pipewire pipewire-bin wireplumber \
                gstreamer1.0-tools gstreamer1.0-plugins-base gstreamer1.0-pipewire
        """
        // Fedora 最小镜像可能使用 coreutils-single。按命令路径请求提供者，避免替换已有工具。
        "fedora" -> """
            echo "CAM_SETUP dnf install"
            dnf -y --setopt=install_weak_deps=False install python3 bash /usr/bin/install /usr/bin/awk \
                shadow-utils dbus-daemon /usr/bin/dbus-run-session pipewire pipewire-utils wireplumber \
                /usr/bin/gst-launch-1.0 /usr/bin/gst-inspect-1.0 gstreamer1-plugins-base pipewire-gstreamer
        """
        "alpine" -> """
            echo "CAM_SETUP apk add"
            apk add --no-cache bash python3 coreutils gawk shadow dbus pipewire pipewire-tools wireplumber \
                gstreamer-tools gst-plugins-base gst-plugin-pipewire
        """
        else -> error("相机组件验收未支持 $distro")
    }.trimIndent()

    private val failed = Regex("""^(E:|Err:|W:|dpkg: error)|error|failed|not found|no match|unable to""", RegexOption.IGNORE_CASE)
    private val progress = Regex("""^(Get:|Setting up |Fetched |Downloading|Installing|\(?\d+/\d+|\[\s*\d+/\s*\d+\])""")

    fun setup(space: LinuxSpace) {
        val id = space.id()
        val name = "${id.distribution()}#${id.number()}"
        val script = listOf(probe, packages(id.distribution()), "echo 'CAM_SETUP verify'", "ready").joinToString("\n")
        val tail = ArrayDeque<String>()
        try {
            // Debian 极简镜像无 systemd-sysusers 引导。沿用正常桌面安装时的 NG 服务账号准备。
            if (id.distribution() == "debian") {
                val command = dev.asl.ng.runtime.GuestPackages.serviceAccount("messagebus", "/nonexistent", "System Message Bus")
                dev.asl.ng.runtime.GuestPackages.start(space, command, emptyMap()).use { account ->
                    account.input().close()
                    val output = account.output().bufferedReader().readText()
                    if (!account.await().succeeded()) throw IOException("无法创建服务账号 $output")
                }
            }
            dev.asl.ng.runtime.GuestPackages.startScript(space, script,
                space.mediaPluginEnvironment()).use { task ->
                var count = 0
                task.output().bufferedReader().forEachLine { raw ->
                    val line = raw.trim().take(360)
                    if (line.isEmpty()) return@forEachLine
                    if (tail.size == 10) tail.removeFirst()
                    tail.addLast(line)
                    when {
                        line.startsWith("CAM_SETUP ") -> {
                            count = 0
                            Log.i(TAG, "$name $line")
                        }
                        failed.containsMatchIn(line) -> Log.w(TAG, "$name $line")
                        progress.containsMatchIn(line) && count++ % 20 == 0 -> Log.i(TAG, "$name $line")
                    }
                }
                val result = task.await()
                if (!result.succeeded()) throw IOException("相机组件安装或检查失败 $result\n" + tail.joinToString("\n"))
            }
            Log.i(TAG, "$name CAM_SETUP ready")
        } catch (e: Exception) {
            Log.e(TAG, "$name CAM_SETUP failed", e)
            throw e
        }
    }
}
