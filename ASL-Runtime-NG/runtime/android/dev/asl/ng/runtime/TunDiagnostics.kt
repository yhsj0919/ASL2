package dev.asl.ng.runtime

import android.os.Handler
import android.system.Os
import android.system.OsConstants.*
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class TunSocket(val local:ByteArray,val peer:ByteArray,val port:Int,val remote:Int,
    val protocol:Int,val state:Int,val tx:Int,val rx:Int=0,
    val acked:Long=0,val received:Long=0,val retransmits:Int=0,val unacked:Int=0,
    val cwnd:Int=0,val threshold:Int=0,val mss:Int=0,val sack:Boolean=false,val sacked:Int=0,val rto:Int=0,val rtt:Int=0,
    val mark:Int=0,val dsacks:Int=0,val reorderingSeen:Int=0,val segsIn:Int=0,val segsOut:Int=0,
    val dataIn:Int=0,val dataOut:Int=0,val rttvar:Int=0,val bytesSent:Long=0,val bytesRetrans:Long=0,
    val auto:Boolean=false,val boundDevice:Int=0,val cookie:Long=-1L,
    val inode:Int=0,val uid:Int=0,val buffered:Int=0,val minRtt:Int=0,val sndWnd:Int=0,
    val pathMtu:Int=0,val pendingRetries:Int=0)

// 不读取 Android /proc/net。仅把本空间的 TUN 套接字序列化为 inet_diag_msg。
internal object TunDiag {
    // inet_diag_bc_op 的 yes/no 都是向前字节偏移。严格限制访问和跳转范围，
    // 不支持的选择器要回报错误，不能把未筛选连接当成查询结果。
    private fun matches(b:ByteBuffer,s:TunSocket):Boolean? {
        val length=b.getInt(0)
        if(length==72)return true
        if(length<80 || b.getShort(74).toInt()!=1)return null
        val end=72+(b.getShort(72).toInt() and 65535)
        if(end!=length)return null
        var off=76
        while(off<end){
            if(end-off<4)return null
            val op=b.get(off).toInt() and 255
            val yes=b.get(off+1).toInt() and 255
            val no=b.getShort(off+2).toInt() and 65535
            if(yes<4 || off+yes>end || yes%4!=0)return null
            val ok=when(op){
                0 -> true
                1 -> false
                2,3,4,5,11,12 -> {
                    if(yes<8)return null
                    val port=if(op==2 || op==3 || op==11)s.port else s.remote
                    val boundary=b.getShort(off+6).toInt() and 65535
                    when(op){
                        2,4->port>=boundary
                        3,5->port<=boundary
                        else->port==boundary
                    }
                }
                6 -> s.auto
                9 -> yes>=8 && s.boundDevice==b.getInt(off+4)
                10 -> yes>=12 && (s.mark and b.getInt(off+8))==b.getInt(off+4)
                7,8 -> {
                    if(yes<12)return null
                    val af=b.get(off+4).toInt() and 255
                    val bits=b.get(off+5).toInt() and 255
                    val addr=if(op==7)s.local else s.peer
                    val port=if(op==7)s.port else s.remote
                    val requested=b.getInt(off+8)
                    if(bits>(yes-12)*8)return null
                    (requested==-1 || requested==port) && (af==0 || af==(if(addr.size==4)2 else 10)) &&
                        bits<=addr.size*8 && (0 until (bits+7)/8).all {
                            val diff=addr[it].toInt() xor b.get(off+12+it).toInt()
                            (diff and 255 and (255 shl (8-minOf(8,bits-it*8))))==0
                        }
                }
                else->return null
            }
            val step=if(ok)yes else no
            if(step<4 || step%4!=0 || off+step>end+4)return null
            off+=step
        }
        return off==end
    }
    fun dump(input:ByteArray,n:Int,items:List<TunSocket>):List<ByteArray>{
        if(n<16)return emptyList()
        val b=ByteBuffer.wrap(input,0,n).order(ByteOrder.LITTLE_ENDIAN)
        fun frame(len:Int,type:Int)=ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(len).putShort(type.toShort()).putShort(2).putInt(b.getInt(8)).putInt(b.getInt(12))
        if(n<72 || b.getInt(0) !in 72..n || b.getShort(4).toInt()!=20 || b.getShort(6).toInt() and 0x300!=0x300)
            return listOf(frame(36,2).putInt(-EOPNOTSUPP).put(input,0,16).array())
        val family=b.get(16).toInt()
        val protocol=b.get(17).toInt()
        val states=b.getInt(20)
        val out=mutableListOf<ByteArray>()
        for(s in items){
            val af=if(s.local.size==4)2 else 10
            if((family!=0 && family!=af) || s.protocol!=protocol || states and (1 shl s.state)==0)continue
            when(matches(b,s)){
                null->return listOf(frame(36,2).putInt(-EOPNOTSUPP).put(input,0,16).array())
                false->continue
                true->Unit
            }
            // inet_diag_req_v2.idiag_ext 按属性号减一置位。仅连接返回 tcp_info，
            // 使用 Linux UAPI 至 tcpi_snd_wnd 的前缀，不推测宿主链路指标。
            val info=protocol==6 && s.state!=10 && b.get(18).toInt() and 2!=0
            val cong=protocol==6 && s.state!=10 && b.get(18).toInt() and 8!=0
            val memory=b.get(18).toInt() and 1!=0
            val m=frame((if(info)324 else 88)+(if(cong)12 else 0)+(if(memory)20 else 0)+8,20)
            m.put(af.toByte()).put(s.state.toByte()).putShort(0)
            m.order(ByteOrder.BIG_ENDIAN).putShort(s.port.toShort()).putShort(s.remote.toShort())
            m.put(s.local.copyOf(16)).put(s.peer.copyOf(16))
            m.order(ByteOrder.LITTLE_ENDIAN).putInt(s.boundDevice).putLong(s.cookie).putInt(0).putInt(s.rx).putInt(s.tx)
                .putInt(s.uid).putInt(s.inode)
            if(info){
                m.putShort(236).putShort(2)
                val base=m.position()
                m.put(base,s.state.toByte())
                m.put(base+2,s.pendingRetries.coerceIn(0,255).toByte())
                if(s.sack)m.put(base+5,2)
                m.putInt(base+8,s.rto)
                m.putInt(base+28,s.sacked)
                m.putInt(base+60,s.pathMtu)
                m.putInt(base+68,s.rtt)
                m.putInt(base+72,s.rttvar)
                m.putInt(base+136,s.segsOut)
                m.putInt(base+140,s.segsIn)
                m.putInt(base+148,s.minRtt)
                m.putInt(base+152,s.dataIn)
                m.putInt(base+156,s.dataOut)
                m.putLong(base+200,s.bytesSent)
                m.putLong(base+208,s.bytesRetrans)
                m.putInt(base+216,s.dsacks)
                m.putInt(base+224,s.reorderingSeen)
                m.putInt(base+228,s.sndWnd)
                m.putInt(base+16,s.mss)
                m.putInt(base+76,s.threshold)
                m.putInt(base+80,s.cwnd)
                m.putInt(base+24,s.unacked)
                m.putInt(base+100,s.retransmits)
                // 104、112 是 pacing_rate 与 max_pacing_rate，不能填入字节计数。
                m.putLong(base+120,s.acked)
                m.putLong(base+128,s.received)
                m.position(base+232)
            }
            if(memory){
                // 只计 NG 乱序缓存和发送队列持有的有效数据，不将监听 backlog 个数误作字节。
                val tx=if(s.state==10)0 else s.tx
                m.putShort(20).putShort(1).putInt(s.buffered).putInt(tx).putInt(0).putInt(tx)
            }
            m.putShort(8).putShort(15).putInt(s.mark)
            if(cong){
                m.putShort(10).putShort(4).put("cubic".toByteArray())
            }
            out.add(m.array())
        }
        out.add(frame(20,3).putInt(0).array())
        return out
    }
}

// 仅空间虚拟设备出口。默认直接投递，配置 FIFO 后由空间事件循环按包数或字节限额排队。
internal class TunQueue(private val fd:FileDescriptor,private val loop:Handler){
    private val packets=ArrayDeque<ByteArray>()
    private var bands=emptyList<ArrayDeque<ByteArray>>()
    private var priomap:ByteArray?=null
    private var count=0
    // 从三层包的服务类型恢复优先级，带内 FIFO，数字较小的带先出队。
    private fun band(data:ByteArray):ArrayDeque<ByteArray>{
        val map=priomap?:return packets
        val tos=if(data[0].toInt() ushr 4==4)data[1].toInt()
            else (data[0].toInt() shl 4) or ((data[1].toInt() and 255) ushr 4)
        val priority=when(tos and 24){8->2;16->6;24->4;else->0}
        return bands[map[priority].toInt()]
    }
    private val due=ArrayDeque<Long>()
    @Volatile var htb:TunHtb?=null
        private set
    private var rate=0L
    private var loss=0
    private var departure=0L
    private var delayNs=0L
    private var kind="noqueue"
    private var handle=0
    private var limit=0
    private var backlog=0
    private var drops=0
    private var bytes=0L
    private var sent=0
    private var closed=false
    private val drain=object:Runnable{
        override fun run()=synchronized(this@TunQueue){
            repeat(32){
                val tree=htb
                if(tree!=null){
                    if(count==0)return@synchronized
                    val dueNs=tree.drain(android.os.SystemClock.uptimeMillis()*1000000L){data->
                        if(!write(data))false else {count--;backlog-=data.size;true}
                    }
                    if(dueNs==0L)return@repeat
                    if(dueNs!=Long.MAX_VALUE)loop.postAtTime(this,(dueNs+999999)/1000000)
                    return@synchronized
                }
                val q=bands.firstOrNull{it.isNotEmpty()}?:packets
                val data=q.firstOrNull()?:return@synchronized
                if(due.isNotEmpty()){
                    val at=due.first()
                    if(at>android.os.SystemClock.uptimeMillis()){
                        loop.postAtTime(this,at)
                        return@synchronized
                    }
                }
                // 对端暂时读不过来时仍然计入队列，只有达到配置上限才丢包。
                if(!write(data)){
                    loop.postDelayed(this,2)
                    return@synchronized
                }
                if(due.isNotEmpty())due.removeFirst()
                q.removeFirst()
                count--
                backlog-=data.size
            }
            if(count>0)loop.post(this)
            Unit
        }
    }
    private fun write(data:ByteArray):Boolean{
        try{
            Os.sendto(fd,data,0,data.size,0x4040,null,0)
            sent++;bytes+=data.size
        }catch(e:android.system.ErrnoException){
            if(e.errno==EAGAIN && kind!="noqueue")return false
            drops++
        }catch(_:Exception){drops++}
        return true
    }
    @Synchronized fun send(data:ByteArray,mark:Int=0){
        if(closed)return
        if(kind=="noqueue"){write(data);return}
        if(loss!=0 && (loss==-1 || (kotlin.random.Random.nextInt().toLong() and 0xffffffffL)< (loss.toLong() and 0xffffffffL))){drops++;return}
        htb?.let{
            if(backlog+data.size>8*1024*1024 || !it.enqueue(data,mark)){drops++;return}
            backlog+=data.size
            count++
            loop.removeCallbacks(drain)
            loop.post(drain)
            return
        }
        val q=band(data)
        val used=if(kind!="bfifo")q.size+1 else backlog+data.size
        if(used>(if(kind=="prio")1000 else limit) || backlog+data.size>8*1024*1024){drops++;return}
        if(delayNs!=0L || rate!=0L){
            // netem rate 单位为字节/秒。保留纳秒余量，避免每包向上取整导致低估带宽。
            val now=android.os.SystemClock.uptimeMillis()*1000000L
            val duration=if(rate==0L)0L else (data.size*1000000000L+rate-1)/rate
            departure=maxOf(now+delayNs,departure)+duration
            due.addLast((departure+999999)/1000000)
        }
        q.addLast(data)
        count++
        backlog+=data.size
        if(count==1)loop.post(drain)
    }
    @Synchronized fun clear(){
        loop.removeCallbacks(drain)
        packets.clear()
        bands.forEach{it.clear()}
        count=0
        due.clear()
        htb?.clear()
        departure=0
        backlog=0
    }
    @Synchronized fun close(){closed=true;clear()}
    @Synchronized fun configure(delete:Boolean,flags:Int,id:Int,name:String,max:Int,delay:Long,bytesPerSecond:Long,lossProbability:Int,map:ByteArray?,tree:ByteArray?=null):Int{
        if(delete){
            if(kind=="noqueue" || (id!=0 && id!=handle))return ENOENT
        }else{
            if(name!="pfifo" && name!="bfifo" && name!="netem" && name!="prio" && name!="htb")return EOPNOTSUPP
            if(name=="htb" && tree==null)return EINVAL
            if(name=="prio" && map==null)return EINVAL
            if(max<=0 || id and 65535!=0)return EINVAL
            if(kind!="noqueue" && flags and 512!=0)return EEXIST
            if(kind=="noqueue" && flags and 1024==0)return ENOENT
        }
        clear()
        kind=if(delete)"noqueue" else name
        handle=if(delete)0 else if(id==0)0x10000 else id
        htb=if(kind=="htb")TunHtb(handle,tree!!) else null
        delayNs=if(delete)0L else delay
        rate=if(delete)0 else bytesPerSecond
        loss=if(delete)0 else lossProbability
        limit=if(delete)0 else max
        priomap=if(kind=="prio")map else null
        bands=if(priomap==null)emptyList() else List(limit){ArrayDeque()}
        drops=0;bytes=0;sent=0
        return 0
    }
    @Synchronized fun encode(m:ByteBuffer,index:Int){
        m.putInt(0).putInt(index).putInt(handle).putInt(-1).putInt(1)
        val label=(kind+"\u0000").toByteArray()
        m.putShort((label.size+4).toShort()).putShort(1).put(label)
        while(m.position()%4!=0)m.put(0)
        if(kind=="htb"){
            m.putShort(28).putShort(2).putShort(24).putShort(2).put(htb!!.init)
        }else if(kind=="netem"){
            m.putShort(if(rate==0L)40 else 60).putShort(2).putInt(0).putInt(limit).putInt(loss).putInt(0).putLong(0)
            m.putShort(12).putShort(10).putLong(delayNs)
            if(rate!=0L)m.putShort(20).putShort(6).putInt(rate.toInt()).putLong(0).putInt(0)
        }else if(kind=="prio")m.putShort(24).putShort(2).putInt(limit).put(priomap!!)
        else if(limit!=0)m.putShort(8).putShort(2).putInt(limit)
        // TCA_STATS 是 Linux 的兼容统计格式，包含 64 位字节数与 32 位队列计数。
        m.putShort(44).putShort(3).putLong(bytes).putInt(sent).putInt(drops)
            .putInt(0).putInt(0).putInt(0).putInt(count).putInt(backlog).putInt(0)
    }
}
