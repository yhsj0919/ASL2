package dev.asl.ng.runtime

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.system.Os
import android.system.OsConstants.*
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/** 仅空间内部的三层交换，不打开 Android /dev/tun，不转发至宿主接口。 */
class SpaceTun private constructor(private val id: LinuxSpace.Id, address: String) : AutoCloseable {
    companion object {
        private val leases = ConcurrentHashMap<LinuxSpace.Id, SpaceTun>()
        private const val SERVICE = "network/tun"
        private val gates = ConcurrentHashMap<LinuxSpace.Id, Gate>()
        fun isActive(id: LinuxSpace.Id) = leases.containsKey(id)

        // 终端与图形窗口可能分属不同的安卓进程。只在主进程分配空间端点，
        // 避免每个窗口单独建路由表。端点在空间停止前保持不变，旧 shell 不必重开。
        @JvmStatic fun forSession(context: android.content.Context, id: LinuxSpace.Id): String {
            if (android.app.Application.getProcessName() == context.packageName) return local(id)
            val uri = android.net.Uri.parse("content://${context.packageName}.ng-tun")
            return checkNotNull(context.contentResolver.call(uri, "endpoint", id.distribution(),
                android.os.Bundle().apply { putInt("number", id.number()) })?.getString("key"))
        }

        internal fun local(id: LinuxSpace.Id): String =
            gates.computeIfAbsent(id) { Gate(it) }.address

        internal fun forget(id: LinuxSpace.Id) { gates.remove(id) }

        // 空闲时整个应用仅保留一个唤醒端点，不能在 UI 线程执行阻塞 accept。
        // 只接受本 UID 的请求，并逐次核对空间随机标识，停止空间立即作废。
        private object Wake {
            val prefix = "ng-tun-" + UUID.randomUUID()
            private val server = LocalServerSocket("$prefix-wake")
            private val dispatch = java.util.concurrent.ThreadPoolExecutor(0, 4, 10,
                java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.SynchronousQueue<Runnable>())
            init {
                thread(name = "ng-net-wake", isDaemon = true) {
                    while (true) {
                        val client = try { server.accept() } catch (_: Exception) { break }
                        try { dispatch.execute {
                            try {
                                client.use {
                                    if (it.peerCredentials.uid != android.os.Process.myUid()) return@use
                                    it.soTimeout = 1500
                                    val token = it.inputStream.readNBytes(36).toString(Charsets.US_ASCII)
                                    gates.values.firstOrNull { gate -> gate.token == token }?.activate(it)
                                }
                            } catch (e: Exception) { android.util.Log.w("NGTun", "创建网卡时控制通道关闭", e) }
                        } } catch (_: java.util.concurrent.RejectedExecutionException) { client.close() }
                    }
                }
            }
        }

        private class Gate(val id: LinuxSpace.Id) {
            val token = UUID.randomUUID().toString()
            val address = Wake.prefix + token
            fun activate(client: LocalSocket) {
                val data = client.inputStream.readNBytes(64)
                if (data.size != 64) return
                val request = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
                if (request.getInt(0) != 1 || request.getInt(60) != 0) {
                    request.putInt(0, EPERM)
                    client.outputStream.write(data)
                    return
                }
                val manager = SpaceServices.forSpace(id)
                // 创建、末次关闭和停止空间统一按 manager -> lease 的顺序加锁。
                synchronized(manager) {
                    if (gates[id] !== this) return
                    manager.start(SERVICE) {
                        val lease = SpaceTun(id, this@Gate.address)
                        leases[id] = lease
                        onStop = { leases.remove(id, lease); lease.close() }
                        ""
                    }
                    val lease = checkNotNull(leases[id])
                    try { lease.control(client, request, Transfer()) }
                    finally { lease.stopIfIdle() }
                }
            }
        }

        private fun mask(bits: Int) = if (bits == 0) 0 else -1 shl (32-bits)
    }

    private val server = LocalServerSocket(address)
    private inner class Port(val name: String, val fd: FileDescriptor, val index: Int) {
        var mtu = 1500
        var flags = 0
        var ip = 0
        var prefix = 32
        var v6: ByteArray? = null
        var prefix6 = 128
        val fragments=TunFragments(loop)
        val queue=TunQueue(fd,loop)
        val flows = ConcurrentHashMap<Int,TunFlow>()
        val accepted=ConcurrentHashMap<Triple<Int,Int,List<Byte>>,TunFlow>()
        fun reset() { fragments.clear(); queue.clear(); accepted.values.forEach{it.stop()};accepted.clear(); flows.values.forEach { it.stop() }; flows.clear() }
        fun write(bytes:ByteArray,mark:Int=0) {
            if(bytes.size<=mtu)queue.send(bytes,mark)
            else TunFragments.split(bytes,mtu){queue.send(it,mark)}
        }
    }
    private val reactor=android.os.HandlerThread("ng-tun-io").apply{start()}
    private val loop=android.os.Handler(reactor.looper)
    private val ports = mutableMapOf<String,Port>()
    // 监听队列只传递就绪通知，完成三次握手后 accept 再取走应用端 FD。
    private data class Pending(val fd:FileDescriptor,val peer:ByteArray,val port:Int,val address:ByteArray,val flow:TunFlow)
    private class Listener(val host:FileDescriptor,val owner:Port?,val local:ByteArray,val port:Int,
        val inode:Int,val uid:Int) {
        var backlog=0
        @Volatile var cookie = -1L
        val queue=mutableMapOf<Int,Pending>()
        var serial=0
    }
    private val listeners=mutableMapOf<Int,Listener>()
    private val datagrams=mutableMapOf<Int,TunDatagrams>()
    // 按空间分配临时端口，避免接口切换后与另一个打开实例碰撞。
    private val ephemeralRange=49152..65535
    private fun freePort():Int {
        repeat(ephemeralRange.last-ephemeralRange.first+1){
            ephemeral=if(ephemeral>=ephemeralRange.last)ephemeralRange.first else ephemeral+1
            if(ephemeral !in datagrams && listeners.values.none{it.port==ephemeral} &&
                ports.values.none{it.flows.containsKey(ephemeral)})return ephemeral
        }
        return 0
    }
    private fun udpOp(client:LocalSocket,b:ByteBuffer,op:Int,transfer:Transfer){
        fun reply(error:Int,fd:FileDescriptor?=null){
            try{
                if(fd!=null)client.setFileDescriptorsForSend(arrayOf(fd))
                b.putInt(0,error)
                client.outputStream.write(b.array())
            }finally{if(fd!=null)Os.close(fd)}
        }
        val v6=op==39 || op==41
        val bound=b.array().copyOfRange(40,if(v6)56 else 44).takeIf{bytes->bytes.any{it!=0.toByte()}}
        val first=b.array().copyOfRange(24,if(v6)40 else 28)
        if(bound!=null && ports.values.none{owns(it,bound)})return reply(EADDRNOTAVAIL)
        if(lookup(first,bound,b.getInt(56))==null)return reply(if(bound!=null)ENETUNREACH else ENOENT)
        if(op>=40)return reply(0)
        if(datagrams.size>=1024)return reply(ENOBUFS)
        val port=freePort()
        if(port==0)return reply(EADDRINUSE)
        // 目标、出口、首选源和标记随每个数据报重新计算；同一 socket 保持一个接收队列。
        val channel=TunDatagrams(this,loop,port,bound,if(v6)AF_INET6 else AF_INET,
            uid=b.getInt(60), mark=b.getInt(56),
            route={dst,mark,encode->
                val path=lookup(dst,bound,mark)
                val target=ports.values.find{it.index==path?.first}
                if(path!=null && target!=null && (bound==null || ports.values.any{owns(it,bound)})){
                    val source=bound ?: policy.preferred(dst,path.second,target.index)
                        ?: if(v6)target.v6 else target.ip.takeIf{it!=0}?.let{ByteBuffer.allocate(4).putInt(it).array()}
                    if(source!=null)target.write(encode(source),mark)
                }
            },
            release={datagrams.remove(port,it)})
        val guest=channel.open()
        datagrams[port]=channel
        transfer.report={channel.cookie=it}
        b.putInt(20,port)
        reply(0,guest)
    }
    private var serial=0
    private fun listenOp(client:LocalSocket,b:ByteBuffer,op:Int,transfer:Transfer) {
        fun reply(err:Int,fd:FileDescriptor?=null){
            try{
                if(fd!=null)client.setFileDescriptorsForSend(arrayOf(fd))
                b.putInt(0,err)
                client.outputStream.write(b.array())
            }finally{if(fd!=null)Os.close(fd)}
        }
        val key=b.getInt(4)
        var value=b.getInt(20)
        if(op==31 || op==32){
            val local=b.array().copyOfRange(24,if(op==31)28 else 40)
            val wildcard=local.all{it==0.toByte()}
            val p=if(wildcard)null else ports.values.find { it.flags!=0 && if(op==31)it.ip!=0 && it.ip==ByteBuffer.wrap(local).int else it.v6?.contentEquals(local)==true }
                ?:return reply(ENOENT)
            if(wildcard && ports.isEmpty())return reply(ENODEV)
            if(listeners.size>=64)return reply(ENOBUFS)
            if(value==0){
                value=freePort()
                if(value==0)return reply(EADDRINUSE)
                b.putInt(20,value)
            }
            if(value !in 1..65535)return reply(EINVAL)
            if(listeners.values.any{it.local.size==local.size && (wildcard || it.owner==null || it.local.contentEquals(local)) && it.port==value})return reply(EADDRINUSE)
            val host=FileDescriptor()
            val guest=FileDescriptor()
            Os.socketpair(AF_UNIX,SOCK_SEQPACKET or SOCK_CLOEXEC,0,host,guest)
            val id=++serial
            val l=Listener(host,p,local,value,runCatching{Os.fstat(guest).st_ino.toInt()}.getOrDefault(0),b.getInt(60))
            listeners[id]=l
            transfer.report={l.cookie=it}
            thread(name="ng-listen-$id"){
                try{Os.read(host,ByteArray(1),0,1)}catch(_:Exception){}finally{
                    synchronized(this){
                        listeners.remove(id)
                        l.queue.values.forEach{Os.close(it.fd)}
                        Os.close(host)
                    }
                }
            }
            b.putInt(4,id)
            return reply(0,guest)
        }
        val l=listeners[key]?:return reply(EBADF)
        if(op==33){
            l.backlog=value.coerceIn(1,128)
            return reply(0)
        }
        val next=l.queue.remove(value)?:return reply(EAGAIN)
        transfer.report={next.flow.cookie=it}
        b.putInt(20,next.port)
        next.address.copyInto(b.array(),40)
        next.peer.copyInto(b.array(),24)
        reply(0,next.fd)
    }

    private fun deliver(p:Port,data:ByteArray,n:Int,h:Int):Boolean {
        val b=ByteBuffer.wrap(data)
        val port=b.getShort(h+2).toInt() and 65535
        if(data[if(h==20)9 else 6].toInt()==17 && port in datagrams &&
            ports.values.any{owns(it,data.copyOfRange(if(h==20)16 else 24,h))} &&
            datagrams[port]?.receive(data,n,h)==true)return true
        if(p.flows[port]?.receive(data,n)==true)return true
        // 改路前已经进入旧队列的包仍属于原连接。仅在本空间内按完整四元组接收。
        for(other in ports.values)if(other!==p && other.flows[port]?.receive(data,n)==true)return true
        if(data[if(h==20)9 else 6].toInt()!=6 || n<h+20)return false
        val peer=b.getShort(h).toInt() and 65535
        val ip=data.copyOfRange(if(h==20)12 else 8,if(h==20)16 else 24)
        val dst=data.copyOfRange(if(h==20)16 else 24,h)
        val key=Triple(port,peer,ip.toList())
        if(p.accepted[key]?.receive(data,n)==true)return true
        for(other in ports.values)if(other!==p && other.accepted[key]?.receive(data,n)==true)return true
        val l=listeners.values.find { ((it.owner===p && it.local.contentEquals(dst)) ||
            (it.owner==null && it.local.size==dst.size && owns(p,dst))) && it.port==port && it.backlog>0 }
        if(l==null){
            if(!ports.values.any{owns(it,dst)})return false
            // 本空间关闭端口明确拒绝，未知转发目的或错误校验和不回复。
            TunReset.reply(data,n,h)?.let{p.write(it)}
            return true
        }
        if(data[h+13].toInt() and 23!=2 || l.queue.size>=l.backlog || p.accepted.size>=128)return true
        val f=TunFlow(dst,ip,port,peer,true,p.mtu,loop,{p.write(it)},uid=l.uid){p.accepted.remove(key,it)}
        if(!f.validSyn(data,n))return true
        // 回调入队后再取得空间锁，避免控制锁与连接锁反向获取。
        lateinit var fd:FileDescriptor
        try {
            fd=f.start(b.getInt(h+4)+1){err->
                loop.post { synchronized(this){
                    val ok=err==0
                    if(ok && listeners.containsValue(l) && l.queue.size<l.backlog){
                        val id=++l.serial
                        val bytes=ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(id).array()
                        if(runCatching{Os.sendto(l.host,bytes,0,4,0x4040,null,0)}.getOrNull()==4){
                            l.queue[id]=Pending(fd,ip,peer,dst,f)
                            return@post
                        }
                    }
                    Os.close(fd)
                }}
            }
            p.accepted[key]=f
        } catch (_: android.system.ErrnoException) {
            // 单个被动连接耗尽描述符时只丢弃其 SYN，保留接口与其他连接。
            f.stop()
        }
        return true
    }
    private val policy=TunRoutes()
    private val channels=mutableSetOf<FileDescriptor>()
    private fun owns(p:Port,ip:ByteArray)=if(ip.size==4)p.ip!=0 && ByteBuffer.wrap(ip).int==p.ip else p.v6?.contentEquals(ip)==true
    private fun lookup(dst:ByteArray,src:ByteArray?=null,mark:Int=0)=policy.select(dst,src,mark,{ index->ports.values.any{it.index==index && it.flags!=0} }){
        if(dst.size==4)route4(ByteBuffer.wrap(dst).int) else route6(dst)
    }
    private fun select(dst:ByteArray,src:ByteArray):Port? {
        val id=lookup(dst,src)?.first ?: return null
        return ports.values.find{it.index==id}
    }
    // 在空间锁内先迁移，再清理已关闭的链路。只接受本空间仍有的源地址。
    private fun reselect(){
        for(old in ports.values){
            fun target(dst:ByteArray,src:ByteArray,mark:Int):Port? {
                val index=lookup(dst,src,mark)?.first?:return null
                return ports.values.find{it.index==index && it!==old && it.flags!=0}
            }
            for((key,f) in old.flows)f.move{dst,src,mark->
                val next=target(dst,src,mark)?:return@move
                if(next.flows.putIfAbsent(key,f)==null){
                    old.flows.remove(key,f)
                    f.redirect({next.write(it,mark)}){next.flows.remove(key,it)}
                }
            }
            for((key,f) in old.accepted)f.move{dst,src,mark->
                val next=target(dst,src,mark)?:return@move
                if(next.accepted.putIfAbsent(key,f)==null){
                    old.accepted.remove(key,f)
                    f.redirect({next.write(it,mark)}){next.accepted.remove(key,it)}
                }
            }
        }
    }
    private fun updateLink(link:TunRoutes.Link){
        val p=ports.values.first{it.index==link.index}
        val ip=link.ip?.let{ByteBuffer.wrap(it).int}?:0
        if(p.ip!=ip || !p.v6.contentEquals(link.ip6) || p.mtu!=link.mtu)p.reset()
        p.flags=if(link.up)1 else 0
        p.ip=ip
        p.v6=link.ip6
        p.prefix=link.prefix
        p.prefix6=link.prefix6
        p.mtu=link.mtu
        if(!link.up){reselect();p.reset()}
    }
    private fun netlink(client:LocalSocket,b:ByteBuffer){
        val diag=b.getInt(20)==4
        val host=FileDescriptor()
        val guest=FileDescriptor()
        Os.socketpair(AF_UNIX,SOCK_SEQPACKET or SOCK_CLOEXEC,0,host,guest)
        channels.add(host)
        thread(name="ng-space-routes"){
            val data=ByteArray(65536)
            try{
                while(!closed){
                    val count=Os.read(host,data,0,data.size)
                    if(count<=0)break
                    val replies=synchronized(this){
                        if(diag){
                            val sockets=mutableListOf<TunSocket>()
                            datagrams.values.mapTo(sockets){it.snapshot()}
                            for(p in ports.values){
                                p.flows.values.mapNotNullTo(sockets){it.snapshot()?.copy(auto=true)}
                                p.accepted.values.mapNotNullTo(sockets){it.snapshot()}
                            }
                            for(l in listeners.values)if(l.backlog>0)sockets.add(
                                TunSocket(l.local,ByteArray(l.local.size),l.port,0,6,10,l.backlog,l.queue.size,
                                    inode=l.inode,uid=l.uid,cookie=l.cookie))
                            return@synchronized TunDiag.dump(data,count,sockets)
                        }
                        val links=ports.values.map{TunRoutes.Link(it.index,it.name,it.flags!=0,it.mtu,if(it.ip!=0)ByteBuffer.allocate(4).putInt(it.ip).array() else null,it.prefix,it.v6,it.prefix6,it.queue)}
                        policy.request(data,count,links,::updateLink,::lookup).also{
                            if(count>=16 && data[4].toInt() in listOf(16,20,21,24,25,28,29,32,33))reselect()
                        }
                    }
                    for(msg in replies)Os.write(host,msg,0,msg.size)
                }
            }catch(_:Exception){ /* 应用关闭查询描述符 */ }
            finally{synchronized(this){channels.remove(host);Os.close(host)}}
        }
        try{
            client.setFileDescriptorsForSend(arrayOf(guest))
            b.putInt(0,0)
            client.outputStream.write(b.array())
        }finally{Os.close(guest)}
    }
    private val errors=java.util.Collections.synchronizedMap(object:LinkedHashMap<Int,Int>(){
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<Int,Int>?)=size>1024
    })
    private var ephemeral = ephemeralRange.first-1
    private var next = 100
    @Volatile private var closed = false
    // 限制并发控制请求；慢连接握手不应阻塞同一空间的其他 DNS 或路由查询。
    private val workers=java.util.concurrent.ThreadPoolExecutor(0,48,20,java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.SynchronousQueue<Runnable>())
    init {
        thread(name = "ng-tun-control") {
            while (!closed) {
                val client = try { server.accept() } catch (_: Exception) { break }
                try { workers.execute { serve(client) } }
                catch (_: java.util.concurrent.RejectedExecutionException) { client.close() }
            }
        }
    }

    // 每个控制连接只交接一个 FD，回执在空间锁外读取，仅影响 ss 的 cookie。
    private class Transfer { var report:((Long)->Unit)?=null }
    private fun serve(client:LocalSocket) {
        try {
            client.use {
                if (it.peerCredentials.uid != android.os.Process.myUid()) return@use
                it.soTimeout = 1500
                val request = it.inputStream.readNBytes(64)
                if (request.size == 64) {
                    val b=ByteBuffer.wrap(request).order(ByteOrder.LITTLE_ENDIAN)
                    val transfer=Transfer()
                    if (b.getInt(0) == 1) return@use // 仅激活端点允许创建网卡
                    if (b.getInt(0) in 20..23) openFlow(it,b,transfer) else control(it,b,transfer)
                    transfer.report?.let { report ->
                        client.soTimeout=300
                        val bytes=client.inputStream.readNBytes(8)
                        if(bytes.size==8)report(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).long)
                    }
                }
            }
        } catch (_: Exception) { /* 调用进程可能在接收描述符前退出 */ }
    }

    // 固定长度控制帧，IP 和掩码使用网络字节序。数据通道只携带原始 IP 包。
    @Synchronized private fun control(client: LocalSocket, b: ByteBuffer,transfer:Transfer) {
        val op = b.getInt(0)
        var name = String(b.array(), 4, 16, Charsets.US_ASCII).substringBefore('\u0000')
        fun reply(errno: Int = 0) {
            b.putInt(0,errno)
            client.outputStream.write(b.array())
        }
        if (closed) return reply(ENODEV)
        // 客体程序可能同时执行 inet_diag 过滤并读取 sysctl 再次判断临时端口。
        // 输出分配器的实际范围，避免套用宿主端口范围或用户态的旧默认值。
        if(op==42){
            "${ephemeralRange.first}\t${ephemeralRange.last}\n".toByteArray().copyInto(b.array(),4)
            return reply()
        }
        if(op==36 || op==37){
            val addr=b.array().copyOfRange(24,if(op==36)28 else 40)
            return reply(if(ports.values.any{owns(it,addr)})0 else EADDRNOTAVAIL)
        }
        if(op==35)return reply(errors.remove(b.getInt(4))?:0)
        if(op in 38..41)return udpOp(client,b,op,transfer)
        if(op in 31..34)return listenOp(client,b,op,transfer)
        if(op==30){
            if(channels.size>=32)return reply(ENOBUFS)
            return netlink(client,b)
        }
        if (op == 1) {
            if (name.isEmpty()) name = "tun%d"
            if ("%d" in name) {
                val template = name
                name = (0..ports.size).map { template.replaceFirst("%d", it.toString()) }.first { it !in ports }
            }
            if (!name.matches(Regex("[a-zA-Z0-9_-]{1,15}"))) return reply(EINVAL)
            if (name in ports) return reply(EBUSY)
            if (ports.size >= 16) return reply(ENOSPC)
            val host = FileDescriptor()
            val guest = FileDescriptor()
            Os.socketpair(AF_UNIX, SOCK_SEQPACKET or SOCK_CLOEXEC, 0, host, guest)
            val port = Port(name,host,next++)
            ports[name] = port
            name.toByteArray().copyInto(b.array(),4)
            b.put(4+name.length,0)
            try {
                thread(name = "ng-tun-$name") { pump(port) }
                client.setFileDescriptorsForSend(arrayOf(guest))
                return reply()
            } finally { Os.close(guest) }
        }
        if(op in 13..16) {
            val port=ports.values.find { it.index==b.getInt(20) } ?: return reply(ENODEV)
            val bits=b.getInt(4)
            val ip=b.array().copyOfRange(24,40)
            if(bits !in 0..128 || port.mtu<1280)return reply(EINVAL)
            when(op){
                13 -> {port.v6=ip;port.prefix6=bits}
                14,15 -> return reply(policy.direct(network(ip,bits).toByteArray(),bits,port.index,op==14))
                16 -> {
                    if(port.v6?.contentEquals(ip)!=true)return reply(EADDRNOTAVAIL)
                    port.v6=null
                    listeners.values.filter{it.owner===port && it.local.contentEquals(ip)}.forEach{runCatching{Os.shutdown(it.host,SHUT_RDWR)}}
                    (port.flows.values+port.accepted.values).filter{it.uses(ip)}.forEach{it.stop()}
                }
            }
            return reply()
        }
        val p = ports[name] ?: return reply(ENODEV)
        when(op) {
            2 -> { p.flags = b.getInt(20) and 1; reselect();if(p.flags==0)p.reset() }
            3 -> b.putInt(20,0x90 or (if (p.flags != 0) 0x41 else 0))
            4 -> {
                val mtu = b.getInt(20)
                if (mtu !in 68..65535 || (p.v6!=null && mtu<1280)) return reply(EINVAL)
                p.mtu = mtu
            }
            5 -> b.putInt(20,p.mtu)
            6 -> p.ip = b.order(ByteOrder.BIG_ENDIAN).getInt(24)
            7 -> b.order(ByteOrder.BIG_ENDIAN).putInt(24,p.ip)
            8,10,11 -> {
                b.order(ByteOrder.BIG_ENDIAN)
                val m = b.getInt(28)
                val bits = Integer.bitCount(m)
                if (m != mask(bits)) { b.order(ByteOrder.LITTLE_ENDIAN); return reply(EINVAL) }
                val dst=ByteBuffer.allocate(4).putInt(b.getInt(24) and m).array()
                b.order(ByteOrder.LITTLE_ENDIAN)
                if(op==8)p.prefix=bits else return reply(policy.direct(dst,bits,p.index,op==10))
            }
            9 -> b.order(ByteOrder.BIG_ENDIAN).putInt(28,mask(p.prefix))
            12 -> b.putInt(20,p.index)
            else -> return reply(ENOTTY)
        }
        b.order(ByteOrder.LITTLE_ENDIAN)
        reply()
    }

    private fun network(ip:ByteArray,bits:Int)=ip.mapIndexed { i,v ->
        (v.toInt() and (255 shl (8-(bits-i*8).coerceIn(0,8)))).toByte()
    }

    private fun route6(dst:ByteArray):Pair<Int,Int>? {
        var best=-1
        var out:Port?=null
        for(p in ports.values) {
            val ip=p.v6 ?: continue
            if(p.flags!=0 && p.prefix6>best && network(ip,p.prefix6)==network(dst,p.prefix6)){
                best=p.prefix6;out=p
            }
        }
        return out?.let{it.index to best}
    }

    private fun route4(dst:Int):Pair<Int,Int>? {
        var best = -1
        var out: Port? = null
        fun consider(port: Port, net: Int, bits: Int) {
            if (port.flags != 0 && bits > best && (dst xor net) and mask(bits) == 0) {
                best = bits
                out = port
            }
        }
        for (port in ports.values) if (port.ip != 0) consider(port,port.ip,port.prefix)
        return out?.let{it.index to best}
    }

    // 无匹配路由时才允许调用方使用原网络。握手不能占用路由表锁，否则收不到 SYN-ACK。
    private fun openFlow(client:LocalSocket,b:ByteBuffer,transfer:Transfer){
        fun reply(code:Int){b.putInt(0,code);client.outputStream.write(b.array())}
        val op=b.getInt(0)
        val async=b.getInt(4)==1 && op%2==0
        val v6=op>=22
        val dst=b.array().copyOfRange(24,if(v6)40 else 28)
        val (flow,fd)=synchronized(this){
            if(closed)return reply(ENETDOWN)
            val bound=b.array().copyOfRange(40,if(v6)56 else 44).takeIf{bytes->bytes.any{it!=0.toByte()}}
            val mark=b.getInt(56)
            val (index,table)=lookup(dst,bound,mark) ?: return reply(if(bound!=null)ENETUNREACH else ENOENT)
            val p=ports.values.first{it.index==index}
            val src=bound ?: policy.preferred(dst,table,index) ?: if(v6)p.v6 ?: return reply(EADDRNOTAVAIL) else {
                if(p.ip==0)return reply(EADDRNOTAVAIL)
                ByteBuffer.allocate(4).putInt(p.ip).array()
            }
            if(p.flows.size>=128)return reply(ENOBUFS)
            val port=freePort()
            if(port==0)return reply(EADDRNOTAVAIL)
            val f=TunFlow(src,dst,port,b.getInt(20),op%2==0,p.mtu,loop,{p.write(it,mark)},mark,b.getInt(60)){p.flows.remove(it.port,it)}
            val token=++serial
            b.putInt(4,token)
            val app=f.start(async=async){if(async && it!=0)errors[token]=it}
            p.flows[f.port]=f
            b.putInt(20,f.port)
            src.copyInto(b.array(),24)
            f to app
        }
        try {
            if(!async && !flow.await()) {flow.stop();return reply(flow.error)}
            transfer.report={flow.cookie=it}
            client.setFileDescriptorsForSend(arrayOf(fd))
            reply(0)
        } finally {Os.close(fd)}
    }

    @Synchronized private fun forward(src:Port,data:ByteArray,n:Int) {
        if(closed || src.flags==0 || n !in 20..src.mtu)return
        val b=ByteBuffer.wrap(data)
        if(data[0].toInt() ushr 4==6){
            if(n<40 || (b.getShort(4).toInt() and 65535)!=n-40 || data[7].toInt()==0)return
            if(data[6].toInt() !in listOf(6,17)){
                val dst=data.copyOfRange(24,40)
                if(ports.values.any{owns(it,dst)}){
                    src.fragments.local6(data,n)?.let{deliver(src,it,it.size,40)}
                    return
                }
            }
            if(n>=44 && deliver(src,data,n,40))return
            val target=select(data.copyOfRange(24,40),data.copyOfRange(8,24)) ?: return
            if(target===src || (data[7].toInt() and 255)<=1 || n>target.mtu)return
            data[7]--
            target.write(data.copyOf(n))
            return
        }
        if(data[0].toInt() ushr 4!=4 || data[8].toInt()==0)return
        val h=(data[0].toInt() and 15)*4
        if(h !in 20..n || (b.getShort(2).toInt() and 65535)!=n)return
        fun checksum(): Int {
            var sum = 0
            for (i in 0 until h step 2) sum += b.getShort(i).toInt() and 65535
            while (sum > 65535) sum = (sum and 65535)+(sum ushr 16)
            return sum.inv() and 65535
        }
        if (checksum() != 0) return
        if(h==20 && b.getShort(6).toInt() and 0x3fff!=0 && ports.values.any{owns(it,data.copyOfRange(16,20))}){
            src.fragments.add(data,n,false)?.let{if(it.size>=24)deliver(src,it,it.size,20)}
            return
        }
        if(h==20 && n>=24 && b.getShort(6).toInt() and 0x3fff==0 &&
            deliver(src,data,n,20))return
        val target=select(data.copyOfRange(16,20),data.copyOfRange(12,16)) ?: return
        if(target===src || n>target.mtu || (data[8].toInt() and 255)<=1)return
        data[8]--
        b.putShort(10,0)
        b.putShort(10,checksum().toShort())
        target.write(data.copyOf(n))
    }

    private fun pump(port: Port) {
        val buffer = ByteArray(65536)
        try {
            while (!closed) {
                val n = Os.read(port.fd,buffer,0,buffer.size)
                if (n <= 0) break
                forward(port,buffer,n)
            }
        } catch (_: Exception) { /* 撤销或对端退出 */ }
        finally {
            synchronized(this) {
                listeners.values.filter{it.owner===port}.forEach{runCatching{Os.shutdown(it.host,SHUT_RDWR)}}
                policy.remove(port.index)
                port.flags=0
                reselect()
                port.reset()
                ports.remove(port.name,port)
                port.queue.close()
                Os.close(port.fd)
            }
            // SOCK_SEQPACKET 对端由内核计数，dup/fork 和异常退出都以最后一次关闭为准。
            stopIfIdle()
        }
    }

    private fun stopIfIdle() {
        val manager = SpaceServices.forSpace(id)
        synchronized(manager) {
            if (leases[id] === this && synchronized(this) { ports.isEmpty() }) manager.stop(SERVICE)
        }
    }

    @Synchronized override fun close() {
        closed = true
        datagrams.values.toList().forEach{it.stop()}
        listeners.values.forEach{runCatching{Os.shutdown(it.host,SHUT_RDWR)}}
        channels.forEach { runCatching { Os.shutdown(it,SHUT_RDWR) } }
        workers.shutdown()
        runCatching { Os.shutdown(server.fileDescriptor, SHUT_RDWR) }
        runCatching { server.close() }
        ports.values.forEach { it.reset();runCatching { Os.shutdown(it.fd,SHUT_RDWR) } }
        reactor.quitSafely()
    }
}
