package dev.asl.ng

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.widget.TextView
import android.widget.Toast
import dev.asl.ng.runtime.LinuxSpace
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class KdeDesktopActivity : FusionActivity() {
    private var disconnectUntil = 0L
    private var backHint: Toast? = null
    private val stopDesktop = object : BroadcastReceiver() {
        override fun onReceive(context: Context, request: Intent) {
            val space = request.getIntExtra("space", -1)
            if (space > 0 && space == intent.getIntExtra("space", -1)) finish()
        }
    }

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        registerReceiver(stopDesktop, IntentFilter(STOP_DESKTOP), Context.RECEIVER_NOT_EXPORTED)
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC
    }

    companion object {
        private const val STOP_DESKTOP = "dev.asl.ng.STOP_DESKTOP"

        fun stop(context: Context, space: Int) {
            context.sendBroadcast(Intent(STOP_DESKTOP).setPackage(context.packageName).putExtra("space", space))
        }
        private val programs = listOf("startplasma-wayland", "kwin_wayland", "plasmashell", "systemsettings",
            "kwriteconfig6", "dbus-run-session", "pipewire", "wireplumber")

        private val START = """
            set -eu
            unset WAYLAND_SOCKET DISPLAY XAUTHORITY GDK_BACKEND
            export SHELL=/bin/bash
            cd "${'$'}HOME"
            # Scale only the nested output. Qt and GTK inherit it through Wayland.
            unset QT_SCALE_FACTOR GDK_DPI_SCALE
            export DROIDDECK_NESTED_SCALE="${'$'}ASL_KDE_SCALE"
            /usr/bin/python3 /opt/asl-kde/output.py
            if [ ! -d /tmp/.X11-unix ]; then mkdir -m 1777 /tmp/.X11-unix; fi
            export LANG=zh_CN.UTF-8 LANGUAGE=zh_CN:zh LC_MESSAGES=zh_CN.UTF-8
            export XDG_SESSION_TYPE=wayland XDG_CURRENT_DESKTOP=KDE XDG_MENU_PREFIX=plasma-
            export KDE_FULL_SESSION=true KDE_SESSION_VERSION=6 QT_QPA_PLATFORM=wayland
            # KIO thumbnail workers use Qt offscreen. The nested X server has no GLX.
            export QT_QPA_OFFSCREEN_NO_GLX=1
            export KWIN_COMPOSE=O2 KWIN_RENDER_NODES=/dev/mali0 QT_QUICK_BACKEND=software
            export ICEAUTHORITY="${'$'}XDG_RUNTIME_DIR/kde-ice"
            case "${'$'}{VK_DRIVER_FILES:-}" in
                */g2.json) export ASL_KWIN_FILTER_AFBC_FEEDBACK=1 ;;
            esac
            export XDG_DATA_DIRS="${'$'}HOME/.local/share/asl-kde:${'$'}{XDG_DATA_DIRS:-/usr/local/share:/usr/share}"
            export XDG_CONFIG_DIRS="/opt/asl-kde/defaults:${'$'}{XDG_CONFIG_DIRS:-/etc/xdg}"
            if [ -f /run/ng-display/kde-browser ]; then
                mkdir -p "${'$'}XDG_RUNTIME_DIR/kde-data/applications"
                cat /run/ng-display/kde-data/applications/google-chrome.desktop > "${'$'}XDG_RUNTIME_DIR/kde-data/applications/google-chrome.desktop"
                export XDG_DATA_DIRS="${'$'}XDG_RUNTIME_DIR/kde-data:${'$'}XDG_DATA_DIRS"
            fi
            mkdir -p "${'$'}HOME/.local/share/asl-kde/konsole"
            printf '[General]\nName=ASL\nCommand=/bin/bash --rcfile /opt/asl-kde/bashrc -i\nDirectory=%s\n' "${'$'}HOME" > "${'$'}HOME/.local/share/asl-kde/konsole/ASL.profile"
            /bin/bash /opt/asl-kde/update-launchers.sh ||
                printf '%s\n' 'ASL: could not update Plasma panel launchers' >&2
            if [ -f /run/ng-display/kde-browser ]; then
                kbuildsycoca6 --noincremental || true
            fi
            if [ -z "${'$'}{ASL_SHARED_CAMERA:-}" ]; then
                /usr/bin/pipewire &
                /usr/bin/wireplumber &
            fi
            exec /usr/bin/startplasma-wayland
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
                sed -e 's|<auth>EXTERNAL</auth>|<auth>DBUS_COOKIE_SHA1</auth>|' \
                    -e 's|<includedir>session.d</includedir>|<includedir>/usr/share/dbus-1/session.d</includedir>|' \
                    -e "s|unix:tmpdir=/tmp|unix:tmpdir=${'$'}XDG_RUNTIME_DIR|" \
                    /usr/share/dbus-1/session.conf > "${'$'}XDG_RUNTIME_DIR/dbus.conf"
                /usr/bin/dbus-run-session --config-file="${'$'}XDG_RUNTIME_DIR/dbus.conf" -- /usr/bin/bash -c "${'$'}1"
                exit
            fi
            exec /usr/bin/dbus-run-session -- /usr/bin/bash -c "${'$'}1"
        """.trimIndent()

        @JvmStatic
        @Throws(IOException::class)
        fun missingPrograms(space: LinuxSpace): List<String> =
            programs.filterNot { space.guestPath("/usr/bin/$it").canExecute() }

        @JvmStatic
        fun open(activity: Activity, number: Int, status: TextView) {
            val space = LinuxSpace(activity, number)
            try {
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
                activity.startActivity(Intent(activity, KdeDesktopActivity::class.java)
                    .putExtra("space", number).putExtra("title", "KDE 桌面")
                    .putExtra("args", arrayOf("/usr/bin/bash", "-c", START_SESSION, "asl-kde", START)))
            } catch (error: IOException) {
                status.text = "无法检查 KDE 桌面组件 · ${error.message}"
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
        unregisterReceiver(stopDesktop)
        super.onDestroy()
    }
}
