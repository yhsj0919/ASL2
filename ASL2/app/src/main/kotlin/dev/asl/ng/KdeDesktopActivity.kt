package dev.asl.ng

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.widget.TextView
import android.widget.Toast
import dev.asl.ng.runtime.GuestSessionBus
import dev.asl.ng.runtime.GuestOutput
import com.droiddeck.launcher.wayland.WaylandCompositor as Native
import dev.asl.ng.runtime.LinuxSpace
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class KdeDesktopActivity : FusionActivity() {
    internal var second: DesktopPanel? = null
    @Volatile internal var hotplug: GuestOutput.Hotplug? = null
    // Android 可能先销毁副屏 Activity，再通知移除。单独记录实际选中的显示编号。
    @Volatile private var connectedPanel = -1
    @Volatile internal var panelMode: GuestOutput.Mode? = null
        private set
    private var primaryRate = 0f
    private fun requestMainRate(panel: GuestOutput.Mode?) {
        val main = display?.takeIf { it.displayId == android.view.Display.DEFAULT_DISPLAY }?.mode
        primaryRate = if (panel == null || main == null) 0f else
            GuestOutput.primaryLayerRate(main.refreshRate, primaryRate, *main.alternativeRefreshRates)
        Native.nativeSetLayerFrameRate(primaryRate)
    }
    private fun detachPanel() {
        connectedPanel = -1
        panelMode = null
        requestMainRate(null)
        // 短暂切后台也会销毁 Surface，不能据此清理待接管的 DMA-BUF。
        if (dualOutput) Native.nativeHostInput(2L, 92, 0, 0, 0)
        hotplug?.configure(null)
    }
    internal fun configurePanel(id: Int, mode: GuestOutput.Mode) {
        if (!dualOutput || id != connectedPanel) return
        requestMainRate(mode)
        Native.nativeHostInput(2L, 92, 1, 0, 0)
        Native.nativeHostInput(2L, 93, mode.width(), mode.height(), mode.dpi())
        Native.nativeHostInput(2L, 91, mode.milliHz(), 0, 0)
        // 先交付几何和比例，随后让 KWin 恢复副屏，避免按上一台显示器的布局迁移窗口。
        panelMode = mode
        hotplug?.configure(mode)
        android.util.Log.i("NGWayland", "secondary id=$id mode=${mode.environment()}")
    }
    // Android 恢复旧任务时 Surface 可能先于 onNewIntent 到达。wl_output 必须在
    // 合成器启动前注册，否则两个 KWin 窗口会共用内屏时序并退回图层复制。
    // KWin 输出数量在启动时确定。仅在用户选择双屏时才预留可热插的第二输出。
    internal val dualOutput get() = panelScale != null
    private var pendingPanel = false
    internal var panelScale: String? = null
    private var outputsPrepared = false
    internal fun prepareOutputs(reuse: Boolean) {
        if (outputsPrepared) {
            // Surface 重连时输出已存在，但旧图层的刷新偏好已在断开时撤销。
            requestMainRate(panelMode)
            return
        }
        outputsPrepared = true
        if (!reuse) {
            android.system.Os.unsetenv("NG_KDE_PANEL")
            android.system.Os.unsetenv("NG_PANEL_PARKED")
        }
        if (!intent.getBooleanExtra("plasma", true) || !ExternalDesktop.dual(this) ||
            display?.displayId != android.view.Display.DEFAULT_DISPLAY) {
            if (reuse) Native.nativeHostInput(2L, 95, 0, 0, 0)
            return
        }
        val panel = ExternalDesktop.target(this, Intent(this, DesktopPanel::class.java))
        connectedPanel = panel?.displayId ?: -1
        panelMode = panel?.let { ExternalDesktop.panelMode(this, it) }
        requestMainRate(panelMode)
        val mode = panelMode ?: GuestOutput.Mode.PARKED
        panelScale = (mode.dpi() / 96.0).toString()
        if (reuse) {
            Native.nativeHostInput(2L, 95, mode.width(), mode.height(), if (panel == null) -mode.dpi() else mode.dpi())
            Native.nativeHostInput(2L, 91, mode.milliHz(), 0, 0)
        } else {
            if (panel == null) android.system.Os.setenv("NG_PANEL_PARKED", "1", true)
            android.system.Os.setenv("NG_KDE_PANEL", mode.environment(), true)
        }
        android.util.Log.i("NGWayland", "prepare secondary id=$connectedPanel ${mode.environment()}")
        window.decorView.post { attachSecond() }
    }
    private fun attachSecond() {
        if (!dualOutput || second != null || pendingPanel || isFinishing || isDestroyed) return
        val request = Intent(this, DesktopPanel::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val panel = ExternalDesktop.target(this, request)
        android.util.Log.i("NGWayland", "dual panel=${panel?.displayId}")
        if (panel == null) return
        try {
            DesktopPanel.owner = java.lang.ref.WeakReference(this)
            pendingPanel = true
            startActivity(request,
                android.app.ActivityOptions.makeBasic().setLaunchDisplayId(panel.displayId).toBundle())
            connectedPanel = panel.displayId
            configurePanel(panel.displayId, ExternalDesktop.panelMode(this, panel))
            window.decorView.postDelayed({ pendingPanel = false }, 1000)
        } catch (error: RuntimeException) {
            if (error !is SecurityException && error !is IllegalArgumentException) throw error
            detachPanel()
            pendingPanel = false
            Toast.makeText(this, "副屏已断开", Toast.LENGTH_SHORT).show()
        }
    }
    // 保留同一个 singleTask 和合成器进程，插拔只移动显示任务，不结束客体进程。
    private var outputId = 0
    private val outputs = object : android.hardware.display.DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {
            if (dualOutput) { attachSecond(); return }
            if (!ExternalDesktop.enabled(this@KdeDesktopActivity) || isFinishing || isDestroyed) return
            val screen = ExternalDesktop.target(this@KdeDesktopActivity, intent) ?: return
            if (screen.displayId == id && outputId == 0) {
                ExternalDesktop.launch(this@KdeDesktopActivity, Intent(intent), screen)
            }
        }
        override fun onDisplayRemoved(id: Int) {
            if (connectedPanel == id) {
                pendingPanel = false
                detachPanel()
            }
            if (second?.panelId == id) { second?.finishAndRemoveTask(); second = null }
            // 换屏时 Android 可能先添加新编号再移除旧编号，此时不会再有一次 added。
            if (dualOutput && connectedPanel < 0) window.decorView.post { attachSecond() }
            if (id != outputId) return
            outputId = 0
            if (!isFinishing) moveTaskToBack(true)
        }
        override fun onDisplayChanged(id: Int) {
            if (dualOutput && second == null && !pendingPanel && id != 0) attachSecond()
            second?.takeIf { it.panelId == id }?.updateMode()
            if (id != outputId || display?.displayId != id) return
            ExternalDesktop.applyRate(this@KdeDesktopActivity)
            if (running && panelMode != null) requestMainRate(panelMode)
            // 刷新率改变不一定重建 Surface，不能一直沿用启动时的节拍。
            if (running && nestedOutput()) display?.let {
                com.droiddeck.launcher.wayland.WaylandCompositor.nativeSetOutputRefreshRate(it.refreshRate)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        outputId = display?.displayId ?: 0
        ExternalDesktop.applyRate(this)
    }
    override fun onNewIntent(request: Intent) {
        super.onNewIntent(request)
        window.decorView.post { attachSecond() }
    }

    override fun onConfigurationChanged(configuration: android.content.res.Configuration) {
        super.onConfigurationChanged(configuration)
        outputId = display?.displayId ?: 0
        ExternalDesktop.applyRate(this)
    }
    private var disconnectUntil = 0L
    private var backHint: Toast? = null
    private val stopDesktop = object : BroadcastReceiver() {
        override fun onReceive(context: Context, request: Intent) {
            val space = request.getIntExtra("space", -1)
            if (space > 0 && space == intent.getIntExtra("space", -1) &&
                request.getStringExtra("distribution") == (intent.getStringExtra("distribution") ?: "ubuntu")) finish()
        }
    }

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        registerReceiver(stopDesktop, IntentFilter(STOP_DESKTOP), Context.RECEIVER_NOT_EXPORTED)
        ExternalDesktop.manager(this).registerDisplayListener(outputs, null)
        window.decorView.post { attachSecond() }
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC
    }

    companion object {
        // 仅当前 Plasma 会话的工具目录。原版 xdg-utils、浏览器和空间文件保持不变。
        internal fun prepareSessionTools(activity: Activity, space: LinuxSpace, dir: File) {
            try {
                if (!space.hasExecutable("/usr/bin/xdg-settings") || !space.hasExecutable("/usr/bin/kbuildsycoca6")) return
                // 最后发布入口。可选工具不可用时，Plasma 仍可使用原命令登录。
                for ((folder, tool) in listOf("refresh" to "kbuildsycoca6", "bin" to "xdg-settings")) {
                    val target = Files.createDirectories(dir.resolve(folder).toPath()).resolve(tool)
                    activity.assets.open("kde/$tool").use { Files.copy(it, target) }
                    Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rwxr-xr-x"))
                }
            } catch (error: IOException) {
                android.util.Log.w("NGKde", "Cannot prepare optional session tools", error)
            }
        }

        private const val STOP_DESKTOP = "dev.asl.ng.STOP_DESKTOP"

        fun stop(context: Context, id: LinuxSpace.Id) {
            context.sendBroadcast(Intent(STOP_DESKTOP).setPackage(context.packageName)
                .putExtra("space", id.number()).putExtra("distribution", id.distribution()))
        }
        // 手动安装的 Plasma 可以不带系统设置或音频会话管理器。
        private val programs = listOf("startplasma-wayland", "kwin_wayland", "plasmashell",
            "dbus-run-session", "python3", "bash")

        private val START = """
            set -eu
            unset WAYLAND_SOCKET DISPLAY XAUTHORITY GDK_BACKEND
            export SHELL=/bin/bash
            cd "${'$'}HOME"
            # Scale only the nested output. Qt and GTK inherit it through Wayland.
            unset QT_SCALE_FACTOR GDK_DPI_SCALE
            # Android kbase 没有 udev 的 drm 子系统，使用 KWin 自带的节点选择接口。
            if [ -n "${'$'}{NG_WAYLAND_RENDER_DEVICE:-}" ]; then
                export KWIN_RENDER_NODES="${'$'}NG_WAYLAND_RENDER_DEVICE"
                # 嵌套宿主只有一个可直接提交的桌面层。让 KWin 在 GPU 上把面板和
                # 壁纸画进同一张输出，避免把非 gralloc 子表面再次交给宿主合成。
                export KWIN_USE_OVERLAYS="${'$'}{KWIN_USE_OVERLAYS:-0}"
            elif [ "${'$'}{LIBGL_ALWAYS_SOFTWARE:-}" = 1 ]; then
                export QT_QUICK_BACKEND=software
            fi
            export DROIDDECK_NESTED_SCALE="${'$'}ASL_KDE_SCALE"
            /usr/bin/python3 /opt/asl-kde/output.py
            if [ ! -d /tmp/.X11-unix ]; then mkdir -m 1777 /tmp/.X11-unix; fi
            export LANG=zh_CN.UTF-8 LANGUAGE=zh_CN:zh LC_MESSAGES=zh_CN.UTF-8
            export XDG_SESSION_TYPE=wayland XDG_CURRENT_DESKTOP=KDE XDG_MENU_PREFIX=plasma-
            # startplasma-wayland 已选定会话类型。不要让整个菜单进程树强制使用
            # Wayland 插件，使用私有 Qt 的 X11 应用及其辅助进程需自行选择后端。
            export KDE_FULL_SESSION=true KDE_SESSION_VERSION=6
            if [ "$(id -u)" != 0 ] && [ -d /run/ng-display/bin ]; then
                export PATH="/run/ng-display/bin:${'$'}PATH"
            fi
            # KIO thumbnail workers use Qt offscreen. The nested X server has no GLX.
            export QT_QPA_OFFSCREEN_NO_GLX=1
            export ICEAUTHORITY="${'$'}XDG_RUNTIME_DIR/kde-ice"
            case "${'$'}{VK_DRIVER_FILES:-${'$'}{VK_ICD_FILENAMES:-}}" in
                */g2.json) export ASL_KWIN_FILTER_AFBC_FEEDBACK=1 ;;
            esac
            export XDG_DATA_DIRS="${'$'}HOME/.local/share/asl-kde:${'$'}{XDG_DATA_DIRS:-/usr/local/share:/usr/share}"
            export XDG_CONFIG_DIRS="/opt/asl-kde/defaults:${'$'}{XDG_CONFIG_DIRS:-/etc/xdg}"
            if [ -f /run/ng-display/kde-browser ]; then
                mkdir -p "${'$'}XDG_RUNTIME_DIR/kde-data/applications"
                export XDG_DATA_DIRS="${'$'}XDG_RUNTIME_DIR/kde-data:${'$'}XDG_DATA_DIRS"
                # 安装后由监听进程重建菜单，必须继承与 Plasma 相同的搜索路径。
                python3 /run/ng-display/browser-entry.py || true
                python3 /run/ng-display/browser-entry.py watch &
            fi
            mkdir -p "${'$'}HOME/.local/share/asl-kde/konsole"
            printf '[General]\nName=ASL\nCommand=/bin/bash --rcfile /opt/asl-kde/bashrc -i\nDirectory=%s\n' "${'$'}HOME" > "${'$'}HOME/.local/share/asl-kde/konsole/ASL.profile"
            /bin/bash /opt/asl-kde/update-launchers.sh ||
                printf '%s\n' 'ASL: could not update Plasma panel launchers' >&2
            if [ -f "${'$'}XDG_RUNTIME_DIR/kde-data/applications/google-chrome.desktop" ]; then
                kbuildsycoca6 --noincremental || true
            fi
            if [ -z "${'$'}{ASL_SHARED_CAMERA:-}" ]; then
                if [ -x /usr/bin/pipewire ]; then /usr/bin/pipewire & fi
                if [ -x /usr/bin/wireplumber ]; then /usr/bin/wireplumber & fi
            fi
            exec "${'$'}@"
        """.trimIndent()

        // 自装桌面的 Exec 保持原始参数边界，仅在客体登录会话内启动。X11 桌面独占
        // rootful XWayland，自带窗口管理器，不能沿用融合应用的单窗口重定向。
        private val START_OTHER = """
            set -eu
            export XDG_CURRENT_DESKTOP="${'$'}1" XDG_SESSION_TYPE="${'$'}2"
            shift 2
            cd "${'$'}HOME"
            unset WAYLAND_SOCKET QT_SCALE_FACTOR GDK_DPI_SCALE
            if [ "${'$'}XDG_SESSION_TYPE" = x11 ]; then
                unset WAYLAND_DISPLAY
                export GDK_BACKEND=x11 QT_QPA_PLATFORM=xcb
            else
                unset DISPLAY XAUTHORITY GDK_BACKEND QT_QPA_PLATFORM
            fi
            exec "${'$'}@"
        """.trimIndent()

        private val START_SESSION = """
            set -eu
            if [ "${'$'}(id -u)" != 0 ]; then
                case "${'$'}WAYLAND_DISPLAY" in
                    /*) ;;
                    *) export WAYLAND_DISPLAY="${'$'}XDG_RUNTIME_DIR/${'$'}WAYLAND_DISPLAY" ;;
                esac
                export QT_XCB_GL_INTEGRATION=none
                XDG_RUNTIME_DIR=${'$'}(mktemp -d /tmp/asl-kde.XXXXXXXX)
                export XDG_RUNTIME_DIR
                trap 'rm -rf -- "${'$'}XDG_RUNTIME_DIR"' EXIT
                # The private bus authenticates the guest account with its session cookie.
                ${GuestSessionBus.WRITE_CONFIG}
                /usr/bin/dbus-run-session --config-file="${'$'}XDG_RUNTIME_DIR/dbus.conf" -- "${'$'}@"
                exit
            fi
            exec /usr/bin/dbus-run-session -- "${'$'}@"
        """.trimIndent()

        @JvmStatic
        @Throws(IOException::class)
        fun missingPrograms(space: LinuxSpace): List<String> =
            programs.filterNot { space.hasExecutable("/usr/bin/$it") }

        private fun launch(activity: Activity, id: LinuxSpace.Id, title: String, command: Array<String>,
                           sessionId: String?, uid: Long = -1) {
            ExternalDesktop.launch(activity, Intent(activity, KdeDesktopActivity::class.java)
                .putExtra("distribution", id.distribution()).putExtra("space", id.number())
                .putExtra("title", title).putExtra("desktopId", sessionId)
                .putExtra("desktopX11", sessionId?.startsWith("x11:") == true)
                .putExtra("plasma", command.getOrNull(3) == "asl-kde")
                .putExtra("accountUid", uid).putExtra("args", command))
        }

        internal fun reconnect(activity: Activity, current: FusionWindowRegistry.Window) {
            // 重连沿用运行中命令，安装、删除会话文件不改变已经启动的桌面。
            launch(activity, current.id, current.title ?: "桌面", current.args.toTypedArray(),
                current.desktopId, current.uid)
        }

        internal fun open(activity: Activity, space: LinuxSpace, status: TextView, session: DesktopSessions.Session? = null) {
            try {
                if (session != null && (!session.standardPlasma || !KdeInstallation.supports(space.id().distribution()))) {
                    val missing = listOf("bash", "dbus-run-session").filterNot { space.hasExecutable("/usr/bin/$it") }
                    if (missing.isNotEmpty()) {
                        status.text = "缺少桌面会话组件 · ${missing.joinToString("、")}"
                        return
                    }
                    launch(activity, space.id(), session.title,
                        arrayOf("/usr/bin/bash", "-c", START_SESSION, "asl-desktop", "/usr/bin/bash", "-c",
                            START_OTHER, "asl-session", session.desktop, if (session.x11) "x11" else "wayland",
                            *session.argv.toTypedArray()), session.id)
                    return
                }
                val missing = missingPrograms(space)
                if (missing.isNotEmpty()) {
                    status.text = "当前空间缺少 KDE 桌面组件 · ${missing.joinToString("、")}"
                    return
                }
                val defaults = space.guestPath("/opt/asl-kde/defaults").toPath()
                Files.createDirectories(defaults)
                val directoryMode = PosixFilePermissions.fromString("rwxr-xr-x")
                Files.setPosixFilePermissions(defaults, directoryMode)
                Files.setPosixFilePermissions(defaults.parent, directoryMode)
                val fileMode = PosixFilePermissions.fromString("rw-r--r--")
                val launcherUpdate = defaults.parent.resolve("update-launchers.sh")
                activity.assets.open("kde/update-launchers.sh").use { input ->
                    Files.copy(input, launcherUpdate, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                }
                Files.setPosixFilePermissions(launcherUpdate, fileMode)
                for (asset in listOf("output.py", "input.py", "input.desktop", "bashrc")) {
                    val file = defaults.parent.resolve(asset)
                    activity.assets.open("kde/$asset").use { Files.copy(it, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
                    Files.setPosixFilePermissions(file, fileMode)
                }
                val autostart = Files.createDirectories(defaults.resolve("autostart"))
                Files.setPosixFilePermissions(autostart, directoryMode)
                val xim = autostart.resolve("ng-xwayland-input.desktop")
                Files.writeString(xim, "[Desktop Entry]\nType=Application\nName=NG XWayland Input\nTryExec=/usr/bin/ibus-daemon\nExec=/usr/bin/python3 /run/ng-display/x11-ibus.py\nOnlyShowIn=KDE;\n")
                Files.setPosixFilePermissions(xim, fileMode)
                for (version in listOf("gtk-3.0", "gtk-4.0")) {
                    val gtk = Files.createDirectories(defaults.resolve(version))
                    Files.setPosixFilePermissions(gtk, directoryMode)
                    val settings = gtk.resolve("settings.ini")
                    Files.writeString(settings, "[Settings]\ngtk-icon-theme-name=breeze\ngtk-decoration-layout=:minimize,maximize,close\n")
                    Files.setPosixFilePermissions(settings, fileMode)
                }
                mapOf(
                    "konsolerc" to "[Desktop Entry]\nDefaultProfile=ASL.profile\n",
                    "kwinrc" to "[Wayland]\nInputMethod=/opt/asl-kde/input.desktop\nVirtualKeyboardEnabled=true\nVirtualKeyboardMode=2\n",
                    "plasma-localerc" to "[Formats]\nLANG=zh_CN.UTF-8\n[Translations]\nLANGUAGE=zh_CN:zh\n",
                    "startkderc" to "[General]\nsystemdBoot[\$i]=false\n",
                    "kscreenlockerrc" to "[Daemon]\nAutolock[\$i]=false\nLockOnResume[\$i]=false\n",
                ).forEach { (name, contents) ->
                    val file = defaults.resolve(name)
                    Files.writeString(file, contents)
                    Files.setPosixFilePermissions(file, fileMode)
                }
                launch(activity, space.id(), session?.title ?: "KDE Plasma",
                    arrayOf("/usr/bin/bash", "-c", START_SESSION, "asl-kde", "/usr/bin/bash", "-c", START,
                        "asl-plasma", *(session?.argv ?: listOf("/usr/bin/startplasma-wayland")).toTypedArray()),
                    session?.id ?: "wayland:plasma")
            } catch (error: IOException) {
                status.text = "无法检查桌面组件 · ${error.message}"
            }
        }
    }

    override fun handleSessionBack() {
        if (isFinishing) return
        val now = SystemClock.elapsedRealtime()
        if (now >= disconnectUntil) {
            disconnectUntil = now + 2000L
            backHint = Toast.makeText(this, "再按一次返回断开桌面显示", Toast.LENGTH_SHORT).also { it.show() }
            return
        }
        disconnectUntil = 0L
        startActivity(Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }

    override fun onPause() {
        disconnectUntil = 0L
        backHint?.cancel()
        backHint = null
        super.onPause()
    }

    override fun onDestroy() {
        second?.finishAndRemoveTask()
        second = null
        ExternalDesktop.manager(this).unregisterDisplayListener(outputs)
        unregisterReceiver(stopDesktop)
        super.onDestroy()
    }
}
