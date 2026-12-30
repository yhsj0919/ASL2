package dev.asl.ng.runtime

import android.os.Handler
import android.os.MessageQueue.OnFileDescriptorEventListener.EVENT_INPUT
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants.*
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder

// 未 connect 的 UDP 必须按打开实例排队，不能每次换目标就替换 FD，丢失之前的应答。
// 与 space_tun.c 的 udp_envelope 对应。只有本地 SOCK_SEQPACKET 使用这个头，
// TUN 上仍然是标准 IPv4 / IPv6 数据包。已连接 UDP 仍用 TunFlow，无封装开销。
internal class TunDatagrams(
    private val lock: Any, private val loop: Handler, val port: Int,
    val bound: ByteArray?, val family: Int, private val uid:Int, private val mark:Int,
    private val route: (ByteArray, Int, (ByteArray) -> ByteArray) -> Unit,
    private val release: (TunDatagrams) -> Unit
) {
    private val host = FileDescriptor()
    @Volatile var cookie = -1L
    private val v6 = family == AF_INET6
    private val ip = if (v6) 40 else 20
    private val start = if (v6) 8 else 12
    private val addrSize = if (v6) 16 else 4
    private var closed = false
    private var inode = 0

    fun open(): FileDescriptor {
        val guest = FileDescriptor()
        Os.socketpair(AF_UNIX, SOCK_SEQPACKET or SOCK_CLOEXEC, 0, host, guest)
        try {
            inode=Os.fstat(guest).st_ino.toInt()
            Os.fcntlInt(host, F_SETFL, O_NONBLOCK)
            loop.looper.queue.addOnFileDescriptorEventListener(host, EVENT_INPUT) { _, _ ->
                synchronized(lock) {
                    if (!closed) try {
                        val buf = scratch.get()!!
                        val count = Os.read(host, buf, 0, buf.size)
                        if (count <= 0) stop() else send(buf, count)
                    } catch (e: ErrnoException) {
                        if (e.errno != EINTR && e.errno != EAGAIN) stop()
                    } catch (_: Exception) { stop() }
                    if (closed) 0 else EVENT_INPUT
                }
            }
            return guest
        } catch (e: Exception) {
            Os.close(guest)
            stop()
            throw e
        }
    }

    // TUN 关闭或应用最后一个描述符关闭时释放监听，不为每个目的地址保留线程或 FD。
    fun stop() {
        if (closed) return
        closed = true
        loop.looper.queue.removeOnFileDescriptorEventListener(host)
        runCatching { Os.close(host) }
        release(this)
    }

    private fun checksum(b: ByteBuffer, begin: Int, end: Int, initial: Int = 0): Int {
        var sum = initial
        for (i in begin until end step 2)
            sum += if (i + 1 < end) b.getShort(i).toInt() and 65535 else (b.get(i).toInt() and 255) shl 8
        while (sum > 65535) sum = (sum and 65535) + (sum ushr 16)
        return sum.inv() and 65535
    }

    private fun send(data: ByteArray, count: Int) {
        val size = count - HEADER + 8
        if (size !in 8..(if (v6) 65535 else 65515)) return
        val h = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        if (h.getShort(4).toInt() != family) return
        val offset = if (v6) 12 else 8
        val dst = data.copyOfRange(offset, offset + addrSize)
        val tag = h.getInt(0)
        val peer = h.order(ByteOrder.BIG_ENDIAN).getShort(6)
        if (peer.toInt() == 0) return
        route(dst, tag) { src ->
            val b = ByteBuffer.allocate(ip + size)
            if (v6) {
                b.putInt(0x60000000).putShort(size.toShort()).put(17).put(64).put(src).put(dst)
            } else {
                b.putInt(0x45000000 or b.capacity()).putInt(0).put(64).put(17).putShort(0).put(src).put(dst)
                b.putShort(10, checksum(b, 0, 20).toShort())
            }
            b.putShort(port.toShort()).putShort(peer).putShort(size.toShort()).putShort(0)
            b.put(data, HEADER, size - 8)
            val check = checksum(b, start, b.capacity(), 17 + size)
            b.putShort(ip + 6, (if (check == 0) 65535 else check).toShort())
            b.array()
        }
    }

    fun receive(data: ByteArray, n: Int, h: Int): Boolean {
        if (closed || ip != h || n < ip + 8) return false
        if (bound != null && !bound.indices.all { data[start + addrSize + it] == bound[it] }) return false
        val b = ByteBuffer.wrap(data, 0, n)
        if ((b.getShort(ip + 4).toInt() and 65535) != n - ip) return true
        if (b.getShort(ip + 6).toInt() == 0) {
            if (v6) return true
        } else if (checksum(b, start, n, 17 + n - ip) != 0) return true
        val frame = ByteBuffer.allocate(HEADER + n - ip - 8)
        frame.order(ByteOrder.LITTLE_ENDIAN).putShort(4, family.toShort())
        frame.order(ByteOrder.BIG_ENDIAN).putShort(6, b.getShort(ip))
        frame.position(if (v6) 12 else 8)
        frame.put(data, start, addrSize)
        frame.position(HEADER)
        frame.put(data, ip + 8, n - ip - 8)
        // 与 UDP 一样，接收方队列满不得阻塞整个空间的收发循环。
        runCatching { Os.sendto(host, frame.array(), 0, frame.capacity(), 0x4040, null, 0) }
        return true
    }

    fun snapshot() = TunSocket(bound ?: ByteArray(addrSize), ByteArray(addrSize), port, 0, 17, 7, 0,
        auto=true, inode=inode,cookie=cookie, uid=uid, mark=mark)

    private companion object {
        const val HEADER = 32
        val scratch = object : ThreadLocal<ByteArray>() {
            override fun initialValue() = ByteArray(65536 + HEADER)
        }
    }
}
