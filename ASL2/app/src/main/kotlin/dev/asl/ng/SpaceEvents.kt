package dev.asl.ng

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.util.Log
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import java.io.IOException

/** One lease for the lifetime of the guest session, independent of its display. */
internal class SpaceEvents(context: Context, space: LinuxSpace, private val desktop: Boolean) : AutoCloseable {
    private val host = context.applicationContext
    private val uri = Uri.parse("content://${host.packageName}.events")
    private val token = Binder()
    private val id = space.id()
    private var attached = false

    fun hasTray(desktopId: String) = attached && runCatching {
        call("tray", desktopId)?.getBoolean("present") == true
    }.getOrDefault(false)

    private fun call(method: String, argument: String? = null) = host.contentResolver.call(uri, method, argument, Bundle().apply {
        putBinder("token", token)
        putString("distribution", id.distribution())
        putInt("number", id.number())
    })

    @Synchronized
    fun start(): Map<String, String> {
        // Plasma starts and owns a separate D-Bus and notification service.
        if (desktop) return emptyMap()
        return try {
            val address = call("attach")?.getString("address") ?: return emptyMap()
            attached = true
            mapOf("DBUS_SESSION_BUS_ADDRESS" to address)
        } catch (error: Exception) {
            Log.w("NGEvents", "通知总线不可用", error)
            emptyMap()
        }
    }

    fun apply(launch: LinuxSpace.Launch): LinuxSpace.Launch {
        val extras = start()
        if (extras.isEmpty()) return launch
        return LinuxSpace.Launch(launch.executable(), launch.cwd(), launch.arguments(),
            launch.environment() + extras.map { "${it.key}=${it.value}" })
    }

    @Synchronized
    override fun close() {
        if (attached) {
            attached = false
            runCatching { call("detach") }.onFailure { Log.w("NGEvents", "无法断开通知服务", it) }
        }
    }
}

/** Service lives in the main app process. Distinct Linux users do not share a bus. */
class EventsProvider : ContentProvider() {
    private data class Client(val bus: LinuxNotifications, val death: IBinder.DeathRecipient)
    private val clients = mutableMapOf<IBinder, Client>()

    override fun onCreate(): Boolean {
        owner = this
        return true
    }

    companion object {
        @Volatile private var owner: EventsProvider? = null

        fun refresh(id: LinuxSpace.Id) {
            owner?.buses()?.filter { it.id == id }?.forEach { it.updateSettings() }
        }

        internal fun find(key: String?) = owner?.buses()?.firstOrNull { it.key == key }
    }

    @Synchronized
    private fun buses() = clients.values.map { it.bus }.distinct()

    @Synchronized
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (Binder.getCallingUid() != Process.myUid()) throw SecurityException("ASL events caller")
        val token = requireNotNull(extras?.getBinder("token"))
        if (method == "tray") return Bundle().apply {
            putBoolean("present", clients[token]?.bus?.hasTray(arg.orEmpty()) == true)
        }
        if (method == "detach") {
            release(token)
            return Bundle.EMPTY
        }
        require(method == "attach")
        val host = requireNotNull(context)
        val request = requireNotNull(extras)
        val distro = request.getString("distribution", "ubuntu")
        val space = if (distro == "ubuntu") LinuxSpace(host, request.getInt("number"))
                    else LinuxSpace.distribution(host, distro)
        if (!LinuxNotifications.enabled(host, space)) return Bundle.EMPTY
        return try {
            val account = SpaceAccounts(space).selected()
            val uid = account?.uid() ?: 0L
            val bus = buses().firstOrNull { it.id == space.id() && it.uid == uid && it.alive }
                ?: LinuxNotifications(host, space, account)
            if (token !in clients) {
                val death = IBinder.DeathRecipient { release(token) }
                try {
                    token.linkToDeath(death, 0)
                } catch (error: android.os.RemoteException) {
                    if (bus !in buses()) bus.close()
                    throw IOException("Linux 窗口已关闭", error)
                }
                clients[token] = Client(bus, death)
            }
            Bundle().apply { putString("address", bus.address) }
        } catch (error: Exception) {
            Log.w("NGEvents", "无法连接 ${space.id()} 的通知服务", error)
            Bundle.EMPTY
        }
    }

    @Synchronized
    private fun release(token: IBinder) {
        val client = clients.remove(token) ?: return
        token.unlinkToDeath(client.death, 0)
        if (clients.values.none { it.bus === client.bus }) client.bus.close()
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor = throw UnsupportedOperationException()
    override fun getType(uri: Uri): String = throw UnsupportedOperationException()
    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
