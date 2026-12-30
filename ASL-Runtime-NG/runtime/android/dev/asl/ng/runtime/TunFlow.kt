package dev.asl.ng.runtime

import android.system.Os
import android.system.StructPollfd
import android.system.OsConstants.*
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.os.Handler
import android.os.MessageQueue.OnFileDescriptorEventListener.EVENT_INPUT
import android.os.MessageQueue.OnFileDescriptorEventListener.EVENT_OUTPUT
import android.os.MessageQueue.OnFileDescriptorEventListener.EVENT_ERROR

// 每条流只由所属空间的 TUN 收发。TCP 使用有界发送窗口，接收侧只提交连续数据。
// 支持主动和被动握手，协商 SACK。
internal class TunFlow(
    private val local: ByteArray, private val remote: ByteArray, val port: Int,
    private val peer: Int, private val tcp: Boolean, private val mtu: Int,
    private val loop:Handler, private var send: (ByteArray) -> Unit, val mark:Int=0, val uid:Int=0, private var remove: (TunFlow) -> Unit
) {
    // 同一 Looper 顺序分派读事件。仅在回调内借用，发送或重传前复制有效区间。
    private companion object {
        val EMPTY=ByteArray(0)
        val scratch=object:ThreadLocal<ByteArray>(){
            override fun initialValue()=ByteArray(65536)
        }
    }
    private var acked=0L
    private var received=0L
    private var retransmits=0
    private var dsacks=0
    private var reorderingSeen=0
    private var segsIn=0
    private var segsOut=0
    private var dataIn=0
    private var dataOut=0
    private var bytesSent=0L
    private var bytesRetrans=0L
    private val hystart=TunHyStart()
    private data class Undo(val cwnd:Int,val threshold:Int,val peak:Double,val start:Int,val end:Int)
    private var undo:Undo?=null
    private var duplicate:Pair<Int,Int>?=null
    private var recent:Int?=null
    private var inode=0
    private var minRtt=0
    private val app = FileDescriptor()
    private val host = FileDescriptor()
    @Volatile var cookie = -1L
    private val ip = if (local.size == 4) 20 else 40
    private val proto = if (tcp) 6 else 17
    private val ready = CountDownLatch(1)
    // 按 MSS 计拥塞窗口，累计 ACK 推进队首。限制单流内存，不按连接创建线程。
    private data class Segment(var start:Int,val flags:Int,var data:ByteArray){
        val sent=android.os.SystemClock.elapsedRealtimeNanos()
        var repeated=false
        var sacked=false
        val end get()=start+data.size+(if(flags and 3!=0)1 else 0)
    }
    private val flight=ArrayDeque<Segment>()
    private val mss=minOf(512,mtu-ip-20)
    private var cwnd=10
    private var threshold=64
    // CUBIC 的时间原点在丢包后首次进入拥塞避免时确定。窗口单位为段。
    private var peak=0.0
    private var epoch=0L
    private var origin=0.0
    private var k=0.0
    private var credit=0.0
    private var srtt=0.0
    private var deviation=0.0
    private var rto=300L
    private var sack=false
    private fun loss(timeout:Boolean){
        // 只有本轮唯一的重传被 D-SACK 明确覆盖时才允许撤销拥塞响应。
        val first=flight.firstOrNull()
        undo=if(first!=null && first.data.isNotEmpty() && !first.repeated && !recovering)
            Undo(cwnd,threshold,peak,first.start,first.end) else null
        if(timeout)hystart.reset()
        peak=if(cwnd<peak)cwnd*0.85 else cwnd.toDouble()
        threshold=maxOf(2,(cwnd*0.7).toInt())
        cwnd=if(timeout)1 else threshold
        credit=0.0
        epoch=0L
    }
    private fun grow(){
        if(cwnd<threshold){cwnd++;return}
        if(cwnd>=64)return
        val now=android.os.SystemClock.elapsedRealtimeNanos()
        if(epoch==0L){
            epoch=now
            origin=maxOf(peak,cwnd.toDouble())
            k=Math.cbrt((origin-cwnd)/0.4)
        }
        val dt=(now-epoch)/1e9+srtt/1000-k
        val target=origin+0.4*dt*dt*dt
        credit+=(target-cwnd).coerceIn(0.529,cwnd/2.0)/cwnd
        if(credit>=1){credit-=1;cwnd++}
    }
    private fun sample(seg:Segment,ack:Int){
        // 重传后的 ACK 不可用于往返时间估算。
        if(seg.repeated)return
        val now=android.os.SystemClock.elapsedRealtimeNanos()
        val ms=(now-seg.sent)/1e6
        val micros=((now-seg.sent)/1000).coerceIn(1,Int.MAX_VALUE.toLong()).toInt()
        if(minRtt==0 || micros<minRtt)minRtt=micros
        if(cwnd<threshold && hystart.detect(now/1000,micros.toLong(),ack,seq,cwnd))
            threshold=cwnd
        if(srtt==0.0){srtt=ms;deviation=ms/2}
        else{deviation=deviation*0.75+kotlin.math.abs(srtt-ms)*0.25;srtt=srtt*0.875+ms*0.125}
        rto=(srtt+4*deviation).toLong().coerceIn(200,60000)
    }
    private var window=16384
    private var persistMs=500L
    private var unanswered=0
    private var localFin=false
    private var finAcked=false
    // 本端写半关仍须允许应用读取响应。POLLHUP 才表示 socketpair 对端已彻底关闭。
    private fun appGone():Boolean {
        val p=StructPollfd().also{it.fd=host}
        return try {
            Os.poll(arrayOf(p),0)>0 && p.revents.toInt() and (POLLHUP or POLLERR or POLLNVAL)!=0
        }catch(e:android.system.ErrnoException){e.errno==EBADF}
    }
    private val orphanCheck=object:Runnable {
        override fun run()=synchronized(this@TunFlow){
            if(!closed && finAcked && !remoteFin){
                if(appGone())stop() else loop.postDelayed(this,2000)
            }
            Unit
        }
    }
    private var blocked=false
    // 窗口更新本身可能丢失。以旧序号探测并退避，关闭时撤销所有探测。
    private val persist=object:Runnable{
        override fun run()=synchronized(this@TunFlow){
            if(!closed && connected && window==0 && !finAcked){
                // 零窗口期间没有可读监听，不能等到下次应用写入才发现退出。
                if(appGone() || unanswered>=8){
                    stop()
                    return@synchronized
                }
                unanswered++
                emit(16,EMPTY,(flight.firstOrNull()?.start?:seq)-1)
                persistMs=minOf(60000L,persistMs*2)
                loop.postDelayed(this,persistMs)
            }
            Unit
        }
    }
    private var attempts=0
    private var dup=0
    private var recovering=false
    private var recoverUntil=0
    private fun room()=if(!tcp)65536 else if(flight.size>=cwnd || localFin)0
        else minOf(mss,window-(seq-(flight.firstOrNull()?.start?:seq))).coerceAtLeast(0)
    private var queued=0
    private var completion:((Int)->Unit)?=null
    private val retry=Runnable {
        synchronized(this) {
            if(!closed && window!=0 && flight.isNotEmpty()){
                if(attempts>=5)stop() else {
                    loss(true)
                    flight.forEach{it.sacked=false}
                    recovering=false
                    dup=0
                    attempts++
                    resend()
                }
            }
        }
    }
    private var seq = java.security.SecureRandom().nextInt()

    private var rx = 0
    @Volatile private var closed = false
    @Volatile private var connected = false
    private var remoteFin = false
    private fun rememberDuplicate(start:Int,end:Int){
        if(sack && duplicate==null && end-start>0)duplicate=start to end
    }
    // 只缓存接收窗口内不重叠的未来段。补上缺口后一次累计确认，避免整窗重传。
    private val ahead=mutableMapOf<Int,ByteArray>()
    private fun bufferAhead(sequence:Int,data:ByteArray,offset:Int,n:Int){
        val start=sequence-rx
        val size=n-offset
        if(start !in 1 until 16384 || size !in 1..(16384-start))return
        reorderingSeen++
        recent=sequence
        // 部分重叠时保留先到数据，仅缓存真正的新区间；不得重复写给应用。
        var cursor=start
        for((key,value) in ahead.entries.sortedBy{it.key-rx}){
            val left=key-rx
            val right=left+value.size
            if(left>=start+size)break
            if(right<=cursor)continue
            if(left>cursor && ahead.size<64)
                ahead[rx+cursor]=data.copyOfRange(offset+cursor-start,offset+left-start)
            rememberDuplicate(rx+maxOf(cursor,left),rx+minOf(start+size,right))
            cursor=right
        }
        if(cursor<start+size && ahead.size<64)
            ahead[rx+cursor]=data.copyOfRange(offset+cursor-start,n)
    }
    private fun drainAhead(){
        while(true){
            val next=ahead.remove(rx)?:return
            val count=runCatching{Os.sendto(host,next,0,next.size,0x4040,null,0)}.getOrDefault(0)
            received+=count
            rx+=count
            if(count!=next.size){
                ahead[rx]=if(count==0)next else next.copyOfRange(count,next.size)
                backpressure()
                return
            }
        }
    }
    var error = ETIMEDOUT
        private set

    private var passive=false
    // 仅由空间管理器在路由变动时调用，保留 TCP 序号、窗口和应用侧 FD。
    @Synchronized fun move(resolve:(ByteArray,ByteArray,Int)->Unit){
        if(!closed)resolve(remote,local,mark)
    }
    fun redirect(output:(ByteArray)->Unit,release:(TunFlow)->Unit){
        send=output
        remove=release
    }
    fun uses(address:ByteArray)=local.contentEquals(address)
    // TCP 选项长度包括 kind 和 length。只在握手协商后采纳窗口内的完整 SACK 块。
    private fun options(b:ByteBuffer,end:Int,syn:Boolean){
        val ack=b.getInt(ip+8)
        if(!syn && (ack-seq>0 || ack-(flight.firstOrNull()?.start?:seq)<0))return
        var i=ip+20
        while(i<end){
            val type=b.get(i).toInt() and 255
            if(type==0 || i+1>=end)return
            if(type==1){i++;continue}
            val len=b.get(i+1).toInt() and 255
            if(len<2 || i+len>end)return
            if(syn && type==4 && len==2)sack=true
            if(!syn && sack && type==5 && len in 10..34 && len%8==2){
                for(pos in i+2 until i+len step 8){
                    val left=b.getInt(pos)
                    val right=b.getInt(pos+4)
                    if(right-left<=0 || seq-right<0)continue
                    // RFC 2883：首块低于累计确认，或包含在紧随其后的第二块中。
                    if(pos==i+2 && (right-ack<=0 || (len>=18 && left-b.getInt(pos+8)>=0 &&
                        b.getInt(pos+12)-right>=0 && b.getInt(pos+12)-seq<=0))){
                        dsacks++
                        val u=undo
                        if(u!=null && left==u.start && right==u.end && right-ack<=0){
                            cwnd=maxOf(cwnd,u.cwnd)
                            threshold=maxOf(threshold,u.threshold)
                            peak=u.peak
                            recovering=false
                            epoch=0
                            credit=0.0
                            undo=null
                        }
                        continue
                    }
                    if(left-ack<=0)continue
                    flight.forEach{if(it.start-left>=0 && right-it.end>=0)it.sacked=true}
                }
            }
            i+=len
        }
    }
    private fun extra(flags:Int):ByteArray{
        if(flags and 2!=0)return if(!passive || sack)byteArrayOf(4,2,1,1) else EMPTY
        if(flags!=16)return EMPTY
        val dsack=duplicate
        duplicate=null
        if(!sack || (ahead.isEmpty() && dsack==null) || mtu<ip+32)return EMPTY
        val blocks=mutableListOf<Pair<Int,Int>>()
        for((start,bytes) in ahead.entries.sortedBy{it.key-rx}){
            if(start-rx<=0)continue
            val end=start+bytes.size
            if(blocks.lastOrNull()?.second==start)blocks[blocks.lastIndex]=blocks.last().first to end
            else blocks.add(start to end)
        }
        val maxBlocks=minOf(4,(mtu-ip-24)/8)
        // 最近到达段所在的连续区间优先。乱序重复时第二块必须包含第一块。
        val hint=dsack?.first?:recent
        val index=if(hint==null)-1 else blocks.indexOfFirst{hint-it.first>=0 && it.second-hint>0}
        if(index>0)blocks.add(0,blocks.removeAt(index))
        if(dsack!=null && (dsack.second-rx<=0 || (index>=0 && maxBlocks>=2)))
            blocks.add(0,dsack)
        val n=minOf(maxBlocks,blocks.size)
        if(n==0)return EMPTY
        val out=ByteBuffer.allocate(4+n*8).put(1).put(1).put(5).put((2+n*8).toByte())
        blocks.take(n).forEach{out.putInt(it.first).putInt(it.second)}
        return out.array()
    }
    fun validSyn(data:ByteArray,n:Int):Boolean {
        val size=(data[ip+12].toInt() and 240) ushr 2
        val b=ByteBuffer.wrap(data,0,n).slice()
        if(size<20 || n!=ip+size || transport(b)!=0)return false
        options(b,n,true)
        segsIn++
        return true
    }
    @Synchronized fun start(initial:Int?=null,async:Boolean=false,completed:(Int)->Unit={}): FileDescriptor {
        passive=initial!=null
        rx=initial?:0
        try {
            Os.socketpair(AF_UNIX, (if (tcp) SOCK_STREAM else SOCK_SEQPACKET) or SOCK_CLOEXEC,0,host,app)
            // ss 关联客体进程持有的描述符；host 是桥的另一端，inode 不相同。
            inode=Os.fstat(app).st_ino.toInt()
            completion=completed
            if(async){
                // 保持非阻塞连接在握手前不可写，建连后仅消耗占位字节。
                val pad=ByteArray(4096)
                Os.setsockoptInt(app,SOL_SOCKET,SO_SNDBUF,16384)
                while(true){
                    try{queued+=Os.sendto(app,pad,0,pad.size,0x4040,null,0)}
                    catch(e:android.system.ErrnoException){if(e.errno==EAGAIN)break else throw e}
                }
            }
            Os.fcntlInt(host,F_SETFL,O_NONBLOCK)
            if(tcp)transmit(if(passive)18 else 2,ByteArray(0)) else established()
            return app
        }catch(failure:Throwable){
            // 还未向调用者交接 app，不能调用依赖其返回值的 accepted 回调。
            completion=null
            if(app.valid())runCatching{Os.close(app)}
            stop()
            throw failure
        }
    }

    private fun established(){
        connected=true
        if(queued>0){
            val pad=ByteArray(4096)
            while(queued>0){
                val n=Os.read(host,pad,0,minOf(pad.size,queued))
                if(n<=0){stop();return}
                queued-=n
            }
        }
        ready.countDown()
        completion?.invoke(0)
        completion=null
        watch()
    }

    // 本地 socketpair 被写满时只在可写后重新开放接收窗口，避免对端无限重传。
    private fun backpressure(){
        if(blocked || closed)return
        blocked=true
        loop.post{synchronized(this){watch()}}
    }
    private fun events():Int{
        if(closed)return 0
        return (if(room()>0)EVENT_INPUT else 0) or (if(blocked)EVENT_OUTPUT else 0)
    }
    private fun watch(){
        val mask=events()
        if(mask==0)return
        loop.looper.queue.addOnFileDescriptorEventListener(host,mask){_,readyEvents->
            synchronized(this){
                if(!closed && blocked && readyEvents and EVENT_ERROR!=0)stop()
                if(!closed && blocked && readyEvents and EVENT_OUTPUT!=0){
                    blocked=false
                    drainAhead()
                    emit(16,EMPTY)
                }
                if(!closed && room()>0 && readyEvents and (EVENT_INPUT or EVENT_ERROR)!=0){
                    try{
                        val buf=scratch.get()!!
                        val n=Os.read(host,buf,0,room())
                        when{
                            tcp && n==0 -> {
                                localFin=true
                                transmit(17,EMPTY)
                            }
                            tcp -> transmit(24,buf.copyOf(n))
                            // SOCK_SEQPACKET 的空数据报也返回 0。IPv6 长度不含基本头。
                            n==0 && (readyEvents and EVENT_ERROR!=0 || appGone()) -> stop()
                            n<=(if(ip==20)65507 else 65527) -> emit(0,buf.copyOf(n))
                        }
                    }catch(e:android.system.ErrnoException){
                        if(e.errno!=EAGAIN && e.errno!=EINTR)stop()
                    }catch(_:Exception){stop()}
                }
                events()
            }
        }
    }

    fun await() = ready.await(2400,TimeUnit.MILLISECONDS) && connected && !closed

    @Synchronized fun stop() {
        if (closed) return
        closed = true
        loop.removeCallbacks(persist)
        loop.removeCallbacks(orphanCheck)
        ahead.clear()
        flight.clear()
        loop.removeCallbacks(retry)
        val done=completion
        completion=null
        ready.countDown()
        if(host.valid()){
            loop.looper.queue.removeOnFileDescriptorEventListener(host)
            runCatching { Os.shutdown(host,SHUT_RDWR) }
            runCatching { Os.close(host) }
        }
        remove(this)
        done?.invoke(error)
    }

    private fun transmit(flags:Int,data:ByteArray){
        val segment=Segment(seq,flags,data)
        flight.addLast(segment)
        seq=segment.end
        emit(flags,data,segment.start)
        if(flight.size==1)loop.postDelayed(retry,rto)
    }
    private fun resend(){
        val first=flight.firstOrNull{!it.sacked}?:flight.first()
        if(first.repeated || undo?.start!=first.start)undo=null
        first.repeated=true
        bytesRetrans+=first.data.size
        retransmits++
        emit(first.flags,first.data,first.start)
        loop.removeCallbacks(retry)
        loop.postDelayed(retry,minOf(60000L,rto shl attempts))
    }
    // 序号差只在有限窗口内比较，跨 2^32 回绕仍然有效。
    private fun acknowledge(ack:Int,advertised:Int,pure:Boolean){
        val first=flight.firstOrNull()?.start?:seq
        if(ack-first<0 || seq-ack<0)return
        val wasFull=room()==0
        val wasZero=window==0
        val sameWindow=window==advertised
        window=advertised
        unanswered=0
        if(first==ack){
            if(pure && !wasZero && !recovering && sameWindow && flight.size>1 && ++dup==3){
                loss(false)
                recovering=true
                recoverUntil=seq
                resend()
            }
        }else{
            dup=0
            attempts=0
            loop.removeCallbacks(retry)
            var sampled=false
            while(flight.isNotEmpty()){
                val seg=flight.first()
                if(ack-seg.start<=0)break
                if(ack-seg.end<0){
                    val count=ack-seg.start
                    acked+=count
                    seg.data=seg.data.copyOfRange(count,seg.data.size)
                    seg.start=ack
                    break
                }
                flight.removeFirst()
                if(seg.flags==17){
                    // 确认本端 FIN 只关闭发送方向。携带该 ACK 的报文还可能包含响应和 FIN。
                    finAcked=true
                    if(!remoteFin)loop.postDelayed(orphanCheck,1000)
                }
                if(seg.data.isNotEmpty()){
                    acked+=seg.data.size
                    if(!sampled){
                        sample(seg,ack)
                        sampled=true
                    }
                    grow()
                }
            }
            // 只为丢包时已发出的窗口补洞。持续写入时不应等队列完全清空才退出恢复。
            if(recovering && ack-recoverUntil>=0)recovering=false
            if(flight.isNotEmpty()){
                if(recovering)resend() else loop.postDelayed(retry,rto)
            }
        }
        loop.removeCallbacks(persist)
        if(window==0 && !finAcked){
            // 零窗口回复证明对端存活，暂停丢包计时，避免持久背压被误判为超时。
            loop.removeCallbacks(retry)
            loop.postDelayed(persist,persistMs)
        }else{
            persistMs=500L
            // 进入零窗口时已撤销超时重传。即使处于快速恢复，也要在重开时恢复计时。
            if(wasZero && flight.isNotEmpty() && (first==ack || !recovering))resend()
        }
        if(wasFull && room()>0 && connected)loop.post { synchronized(this){ watch() } }
    }

    // 读取当前端点状态，供空间私有的 inet_diag 通道使用。
    @Synchronized fun snapshot():TunSocket? {
        if(closed)return null
        val state=when {
            !tcp -> 1
            !connected -> if(passive)3 else 2
            finAcked -> 5
            localFin -> if(remoteFin)9 else 4
            remoteFin -> 8
            else -> 1
        }
        return TunSocket(local,remote,port,peer,proto,state,flight.sumOf{it.data.size},
            acked=acked,received=received,retransmits=retransmits,unacked=flight.size,cwnd=cwnd,threshold=threshold,mss=mss,sack=sack,sacked=flight.count{it.sacked},rto=rto.toInt()*1000,rtt=(srtt*1000).toInt(),
            mark=mark,dsacks=dsacks,reorderingSeen=reorderingSeen,segsIn=segsIn,segsOut=segsOut,
            dataIn=dataIn,dataOut=dataOut,rttvar=(deviation*1000).toInt(),bytesSent=bytesSent,bytesRetrans=bytesRetrans,
            inode=inode,cookie=cookie,uid=uid,buffered=ahead.values.sumOf{it.size},minRtt=minRtt,sndWnd=if(tcp)window else 0,
            pathMtu=mtu,pendingRetries=attempts)
    }

    private fun checksum(b:ByteBuffer, start:Int, end:Int, initial:Int=0):Int {
        var sum=initial
        for (i in start until end step 2)
            sum += if(i+1<end) b.getShort(i).toInt() and 65535 else (b.get(i).toInt() and 255) shl 8
        while(sum>65535) sum=(sum and 65535)+(sum ushr 16)
        return sum.inv() and 65535
    }
    private fun transport(b:ByteBuffer):Int =
        checksum(b,if(ip==20) 12 else 8,b.capacity(),proto+b.capacity()-ip)

    private fun emit(flags:Int, data:ByteArray,sequence:Int=seq) {
        segsOut++
        if(data.isNotEmpty()){dataOut++;bytesSent+=data.size}
        val ext=if(tcp)extra(flags) else EMPTY
        val size = data.size + (if(tcp) 20+ext.size else 8)
        val b=ByteBuffer.allocate(ip+size)
        if(ip==20) {
            b.putInt(0x45000000 or b.capacity()).putInt(0x4000).put(64).put(proto.toByte()).putShort(0)
            b.put(local).put(remote)
            b.putShort(10,checksum(b,0,20).toShort())
        } else b.putInt(0x60000000).putShort(size.toShort()).put(proto.toByte()).put(64).put(local).put(remote)
        b.putShort(port.toShort()).putShort(peer.toShort())
        if(tcp) b.putInt(sequence).putInt(rx).put(((20+ext.size) shl 2).toByte()).put(flags.toByte()).putShort(if(blocked)0 else 16384).putInt(0).put(ext)
        else b.putShort(size.toShort()).putShort(0)
        b.put(data)
        val c=transport(b)
        b.putShort(ip+(if(tcp) 16 else 6),(if(!tcp && c==0) 65535 else c).toShort())
        send(b.array())
    }

    @Synchronized fun receive(data:ByteArray,n:Int):Boolean {
        if(closed || n<ip+(if(tcp)20 else 8)) return false
        val b=ByteBuffer.wrap(data,0,n).slice()
        val start=if(ip==20)12 else 8
        if ((data[if(ip==20)9 else 6].toInt() and 255)!=proto ||
            b.getShort(ip)!=peer.toShort() || !local.indices.all { data[start+it]==remote[it] && data[start+local.size+it]==local[it] }) return false
        if(transport(b)!=0 && (tcp || ip!=20 || b.getShort(ip+6).toInt()!=0))return true
        if(!tcp) {
            if((b.getShort(ip+4).toInt() and 65535)==n-ip)
                runCatching { Os.sendto(host,data,ip+8,n-ip-8,0x4040,null,0) }
            return true
        }
        val flags=data[ip+13].toInt() and 255
        val offset=ip+((data[ip+12].toInt() and 240) ushr 2)
        if(offset !in ip+20..n)return true
        segsIn++
        if(n>offset)dataIn++
        var incoming=b.getInt(ip+4)
        var from=offset
        val confirms=flags and 16!=0 && b.getInt(ip+8)==seq
        if(flags and 4!=0){
            if(flags and 2==0 && (if(connected || passive) incoming==rx else confirms)){
                error=if(connected)ECONNRESET else ECONNREFUSED
                stop()
            }
            return true
        }
        if(!connected) {
            if(!confirms)return true
            if(passive){
                if(incoming!=rx || flags and 18!=16)return true
            }else{
                if(flags and 18!=18)return true
                rx=incoming+1
            }
        } else if(incoming!=rx || flags and 2!=0) {
            val prefix=rx-incoming
            if(prefix>0 && flags and 2==0 && !remoteFin && n>offset){
                val count=minOf(prefix,n-offset)
                if(prefix<=65535)rememberDuplicate(incoming,incoming+count)
                incoming+=count
                from+=count
            }
            if(incoming!=rx || flags and 2!=0 || (from==n && flags and 1==0)){
                if(!remoteFin && prefix<0 && flags and 7==0 && flags and 16!=0)bufferAhead(incoming,data,offset,n)
                // 旧的纯 ACK 不占序列空间，回 ACK 会在双向负载下造成 ACK 循环。
                if(n>offset || flags and 3!=0 || incoming==rx-1)emit(16,EMPTY)
                return true
            }
        }
        if(flags and 16!=0){
            options(b,offset,!connected && !passive)
            acknowledge(b.getInt(ip+8),b.getShort(ip+14).toInt() and 65535,n==offset && flags==16)
            if(closed)return true
            if(!connected)established()
        }
        if(n>from && !remoteFin){
            val count=runCatching { Os.sendto(host,data,from,n-from,0x4040,null,0) }.getOrDefault(0)
            if(ahead.isNotEmpty()){
                val end=rx+count
                for((key,bytes) in ahead.entries.sortedBy{it.key-rx}){
                    val overlap=end-key
                    if(overlap<=0)break
                    rememberDuplicate(key,key+minOf(overlap,bytes.size))
                    ahead.remove(key)
                    if(overlap<bytes.size)ahead[end]=bytes.copyOfRange(overlap,bytes.size)
                }
            }
            received+=count
            rx+=count
            if(count!=n-from){
                backpressure()
                emit(16,EMPTY)
                return true
            }
            if(flags and 1==0 && ahead.isNotEmpty()){
                drainAhead()
            }
        }
        if(flags and 1!=0 && !remoteFin){
            rx++;remoteFin=true
            runCatching { Os.shutdown(host,SHUT_WR) }
        }
        if(n>offset || flags and 3!=0)emit(16,EMPTY)
        if(finAcked && remoteFin)stop()
        return true
    }
}
