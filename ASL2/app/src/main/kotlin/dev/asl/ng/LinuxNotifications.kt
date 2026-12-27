package dev.asl.ng

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.provider.Settings
import android.util.Base64
import java.nio.ByteBuffer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import dev.asl.ng.runtime.Fusion
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class LinuxNotifications(
    private val host: Context, private val space: LinuxSpace, account: SpaceAccounts.Account?,
) : AutoCloseable {
    val id = space.id()
    val uid = account?.uid() ?: 0L
    val key = UUID.randomUUID().toString()
    private val tag = "linux-event:$key"
    private val trayTag = "linux-tray:$key"
    private val manager = requireNotNull(host.getSystemService(NotificationManager::class.java))
    private val main = Handler(Looper.getMainLooper())
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "ng-events-write") }
    private val ready = CountDownLatch(1)
    private val child: GuestExecution.Command
    private val media = LinuxMedia(host, space.guestPath("/"), "linux-music:$key",
        { desktop -> action(0, desktop, "default", true) }, ::send)
    private val applications by lazy { runCatching { Fusion(space).apps() }.getOrDefault(emptyList()) }
    @Volatile private var closed = false
    @Volatile var address: String? = null
        private set
    val alive get() = !closed && child.isAlive
    private val trayItems = java.util.concurrent.ConcurrentHashMap<String, TrayItem>()
    fun overlayEnabled() = alive && overlayAllowed(host, space)
    fun hasTray(desktop: String) = alive && (active("tray") || overlayEnabled()) &&
        desktop.removeSuffix(".desktop").let { name -> name.isNotEmpty() && trayItems.values.any { it.desktop == name } }

    companion object {
        private const val CHANNEL = "linux-events"
        private const val SILENT = "linux-events-silent"

        fun allowed(host: Context) =
            host.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED &&
                host.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true

        const val OVERLAY = "tray.overlay"

        fun overlayAllowed(host: Context, space: LinuxSpace) =
            host.devicePrefs(space).getBoolean(OVERLAY, false) && Settings.canDrawOverlays(host)

        fun enabled(host: Context, space: LinuxSpace) = overlayAllowed(host, space) || allowed(host) &&
            listOf("events", "music", "tray").any { host.devicePrefs(space).getBoolean(it, false) }

        // Use the same guest cookie authentication as the nested Plasma session.
        // Pass the bundled Python code on stdin, never from a writable guest path.
        private val command = """
            set -eu
            export HOME="${'$'}1" USER="${'$'}2" LOGNAME="${'$'}2"
            cd "${'$'}HOME"
            XDG_RUNTIME_DIR=$(mktemp -d /tmp/nge.XXXXXXXX)
            export XDG_RUNTIME_DIR
            trap 'rm -rf -- "${'$'}XDG_RUNTIME_DIR"' EXIT
            sed -e 's|<auth>EXTERNAL</auth>|<auth>DBUS_COOKIE_SHA1</auth>|' \
                -e 's|<includedir>session.d</includedir>|<includedir>/usr/share/dbus-1/session.d</includedir>|' \
                -e "s|unix:tmpdir=/tmp|unix:tmpdir=${'$'}XDG_RUNTIME_DIR|" \
                /usr/share/dbus-1/session.conf > "${'$'}XDG_RUNTIME_DIR/dbus.conf"
            /usr/bin/dbus-run-session --config-file="${'$'}XDG_RUNTIME_DIR/dbus.conf" -- \
                /usr/bin/python3 -I -u -c 'import sys; exec(compile(sys.stdin.buffer.read(int(sys.argv[1])), "linux-notifications.py", "exec"))' "${'$'}3"
        """.trimIndent()
    }

    private fun active(name: String) = !closed && allowed(host) && host.devicePrefs(space).getBoolean(name, false)

    init {
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Linux 应用通知", NotificationManager.IMPORTANCE_HIGH).apply {
            enableVibration(true)
        })
        manager.createNotificationChannel(NotificationChannel(SILENT, "Linux 静默通知", NotificationManager.IMPORTANCE_LOW))
        val script = host.assets.open("linux-notifications.py").use { it.readBytes() }
        // NG ties a child to the thread that spawned it (PR_SET_PDEATHSIG).
        // The terminal startup task can return as soon as its PTY is attached.
        child = try {
            writer.submit<GuestExecution.Command> {
                space.startCommandAs(LinuxSpace.Identity(uid, account?.gid() ?: 0L, account?.groups().orEmpty()),
                    listOf("/usr/bin/bash", "-c", command, "asl-events", account?.home() ?: "/root",
                        account?.name() ?: "root", script.size.toString()),
                    listOf("events", "music", "tray").associate { "ASL_${it.uppercase()}" to if (active(it)) "1" else "0" })
            }.get()
        } catch (error: Exception) {
            writer.shutdownNow()
            throw IOException("无法启动 Linux 通知服务", error.cause ?: error)
        }
        Thread(::read, "ng-events-read").start()
        try {
            child.input().write(script)
            child.input().flush()
            if (!ready.await(6, TimeUnit.SECONDS) || address == null) throw IOException("Linux 通知服务启动失败")
            Log.i("NGEvents", "$id uid=$uid 通知服务已连接")
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    private fun read() {
        try {
            child.output().bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    if (!line.startsWith("ASL_EVENT ")) {
                        Log.w("NGEvents", line.take(256))
                    } else try {
                        val event = JSONObject(line.removePrefix("ASL_EVENT "))
                        when {
                            event.has("address") -> {
                                address = event.getString("address").takeIf { it.startsWith("unix:") }
                                ready.countDown()
                            }
                            event.has("trayItem") -> {
                                val desktop = event.optString("desktop").removeSuffix(".desktop")
                                val size = event.optInt("size")
                                val bitmap = if (size in 1..128) {
                                    val data = ByteBuffer.wrap(Base64.decode(event.getString("pixels"), Base64.DEFAULT))
                                    val colors = IntArray(size * size)
                                    data.asIntBuffer().get(colors)
                                    Bitmap.createBitmap(colors, size, size, Bitmap.Config.ARGB_8888)
                                } else null
                                val item = TrayItem(this, event.getString("trayItem"), desktop,
                                    event.optString("title").ifBlank { desktop }, bitmap)
                                trayItems[item.id] = item
                                refreshOverlay()
                            }
                            event.has("removeTrayItem") -> {
                                val name = event.getString("removeTrayItem")
                                trayItems.remove(name)
                                refreshOverlay()
                            }
                            event.has("media") -> main.post {
                                if (active("music")) media.update(event.optJSONObject("media"))
                            }
                            event.optBoolean("tray") -> if (active("tray")) publish(event)
                            event.optBoolean("close") -> manager.cancel(tag, event.getLong("id").toInt())
                            event.has("revision") -> {
                                var posted = false
                                try {
                                    posted = publish(event)
                                } finally {
                                    if (!posted) send(JSONObject().put("id", event.getLong("id"))
                                        .put("revision", event.getLong("revision")).put("unavailable", true))
                                }
                            }
                        }
                    } catch (error: Exception) {
                        Log.w("NGEvents", "通知处理失败", error)
                    }
                }
            }
        } catch (error: IOException) {
            if (!closed) Log.w("NGEvents", "Linux 通知服务中断", error)
        } finally {
            ready.countDown()
            close()
        }
    }

    private fun refreshOverlay() {
        main.post { DesktopTrayOverlay.sync(host, this, trayItems.values) }
    }

    fun updateSettings() {
        refreshOverlay()
        if (!active("events")) clear(tag)
        if (!active("tray")) clear(trayTag)
        if (!active("music")) main.post { media.clear() }
        send(JSONObject().put("enabled", active("events")))
        send(JSONObject().put("trayEnabled", active("tray")))
        send(JSONObject().put("mediaEnabled", active("music")))
    }

    private fun clear(prefix: String) {
        manager.activeNotifications.filter { it.tag == prefix || it.tag?.startsWith("$prefix:") == true }
            .forEach { manager.cancel(it.tag, it.id) }
    }

    @Synchronized
    private fun send(message: JSONObject) {
        if (closed) return
        writer.execute {
            try {
                child.input().apply { write((message.toString() + "\n").toByteArray()); flush() }
            } catch (error: IOException) {
                if (!closed) Log.w("NGEvents", "通知操作失败", error)
            }
        }
    }

    fun activate(item: TrayItem, menu: Boolean) {
        if (!overlayEnabled() || trayItems[item.id] !== item) return
        send(JSONObject().put("trayItem", item.id).put("menu", menu))
    }

    // The two Android fusion slots currently host only Ubuntu. Debian and
    // Fedora also use space number 1 and can have the same account and apps.
    fun owns(window: FusionWindowRegistry.Window) =
        alive && id.distribution() == "ubuntu" && window.space == id.number() && window.uid == uid

    private fun windowFor(desktop: String): Pair<Int, FusionWindowRegistry.Window>? {
        if (desktop.isBlank() || id.distribution() != "ubuntu") return null
        val name = desktop.removeSuffix(".desktop")
        val args = applications.firstOrNull { it.id().removeSuffix(".desktop") == name }?.args()
        // A shared document or URL adds an argument to the desktop command.
        // Preserve the exact launch arguments for the activity's identity check.
        return FusionWindowRegistry.active(host).mapNotNull { (slot, window) ->
            if (window == null || !owns(window)) return@mapNotNull null
            val matches = window.desktopId?.removeSuffix(".desktop")?.let { it == name } ?: (window.args == args)
            if (matches) slot to window else null
        }.singleOrNull() // With two copies of the same app, never close the wrong one.
    }

    fun showWindow(item: TrayItem, close: Boolean) {
        if (!overlayEnabled() || trayItems[item.id] !== item) return
        val match = windowFor(item.desktop)
        if (match != null) {
            val (slot, window) = match
            host.startActivity(Intent(host, FusionWindowRegistry.slots[slot])
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("space", id.number()).putExtra("args", window.args.toTypedArray())
                .putExtra("closeFromTray", close))
        } else if (!close) activate(item, false)
    }

    fun invoke(intent: Intent) {
        val item = intent.getStringExtra("activateTray")
        if (!item.isNullOrEmpty()) {
            if (active("tray")) send(JSONObject().put("trayItem", item).put("menu", false))
            return
        }
        val revision = intent.getLongExtra("revision", 0)
        if (revision == 0L || !active("events")) return
        val feedback = JSONObject().put("id", intent.getIntExtra("id", 0).toLong() and 0xffffffffL)
            .put("revision", revision)
        if (intent.getBooleanExtra("dismiss", false)) feedback.put("dismiss", true)
        else feedback.put("action", intent.getStringExtra("key"))
        send(feedback)
    }

    private fun action(id: Int, desktop: String, button: String, open: Boolean, tray: String = "",
                       revision: Long = 0, dismiss: Boolean = false): PendingIntent {
        // PendingIntent identity excludes extras. Keep callbacks from a replaced
        // notification bound to the revision that actually displayed them.
        val intent = Intent(host, if (open) NotificationOpenActivity::class.java else NotificationActionReceiver::class.java)
            .setData(Uri.Builder().scheme("asl").authority("notification").appendPath(key)
                .appendPath(id.toString()).appendPath(revision.toString())
                .appendPath(if (dismiss) "dismiss" else "invoke").appendPath(button).build())
            .putExtra("bus", key).putExtra("id", id).putExtra("key", button)
            .putExtra("revision", revision).putExtra("dismiss", dismiss)
        if (tray.isNotEmpty()) intent.putExtra("activateTray", tray)
        if (open && desktop.isNotBlank()) {
            windowFor(desktop)?.let { (slot, window) ->
                intent.putExtra("slot", slot).putExtra("args", window.args.toTypedArray()).putExtra("space", this.id.number())
                    .putExtra("desktopId", window.desktopId)
            }
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (open) PendingIntent.getActivity(host, 0, intent, flags)
            else PendingIntent.getBroadcast(host, 0, intent, flags)
    }

    private fun publish(event: JSONObject): Boolean {
        val number = event.getLong("id").toInt()
        val tray = event.optBoolean("tray")
        val revision = event.optLong("revision")
        val desktop = event.optString("desktop").removeSuffix(".desktop")
        val app = if (desktop.isBlank()) null else applications.firstOrNull { it.id().removeSuffix(".desktop") == desktop }
        val title = app?.title() ?: event.optString("app").ifBlank { desktop.ifEmpty { "Linux" } }
        val body = if (tray) "托盘提示需要关注，轻点打开应用。" else event.optString("body")
        val builder = Notification.Builder(host, if (event.optBoolean("silent")) SILENT else CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(if (tray) "${title}有新活动" else event.optString("title").ifBlank { title })
            .setContentText(body).setStyle(Notification.BigTextStyle().bigText(body))
            .setSubText(title).setOnlyAlertOnce(true).setAutoCancel(tray)
            .setContentIntent(action(number, desktop, "default", true, event.optString("activateTray"), revision))
        // The guest owns expiry and action dismissal, including resident
        // notifications. A system swipe is the only Android-side dismissal.
        if (!tray) builder.setDeleteIntent(action(number, "", "", false, revision = revision, dismiss = true))
        val progress = event.optInt("progress", -1)
        if (progress in 0..100) builder.setProgress(100, progress, false)
        val buttons = event.getJSONArray("actions")
        for (index in 0 until buttons.length()) {
            val button = buttons.getJSONObject(index)
            val label = button.getString("label")
            val name = button.getString("key")
            if (name != "default" && label.isNotBlank()) builder.addAction(
                Notification.Action.Builder(null, label, action(number, desktop, name, false, revision = revision)).build())
        }
        if (!active(if (tray) "tray" else "events")) return false
        if (tray) manager.notify("$trayTag:$desktop", 0, builder.build())
        else manager.notify(tag, number, builder.build())
        Log.i("NGEvents", "$id 已转发 " + if (tray) "托盘提醒" else "应用通知")
        return true
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        // EOF lets the guest D-Bus launcher remove its private socket directory.
        // Stop it through the NG supervisor if a non-responsive player blocks shutdown.
        writer.execute {
            runCatching { child.input().close() }
            child.await()
        }
        writer.shutdown()
        main.postDelayed({ if (child.isAlive) child.close() }, 1500)
        main.post {
            trayItems.clear()
            DesktopTrayOverlay.sync(host, this, emptyList())
            clear(tag)
            clear(trayTag)
            media.clear()
        }
    }
}

class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        EventsProvider.find(intent.getStringExtra("bus"))?.invoke(intent)
    }
}

class NotificationOpenActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bus = EventsProvider.find(intent.getStringExtra("bus"))
        bus?.invoke(intent)
        val slot = intent.getIntExtra("slot", -1)
        if (slot < 0 && bus != null && intent.hasExtra("activateTray")) {
            finish()
            return
        }
        val window = FusionWindowRegistry.active(this)[slot]
        val target = if (bus != null && window != null && bus.owns(window) &&
            window.desktopId == intent.getStringExtra("desktopId") &&
            window.space == intent.getIntExtra("space", -1) && window.args == intent.getStringArrayExtra("args")?.toList()) {
            Intent(this, FusionWindowRegistry.slots[slot]).putExtra("space", window.space)
                .putExtra("args", window.args.toTypedArray())
        } else Intent(this, MainActivity::class.java)
        startActivity(target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }
}
