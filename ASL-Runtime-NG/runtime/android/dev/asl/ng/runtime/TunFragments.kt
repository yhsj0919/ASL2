package dev.asl.ng.runtime

import android.os.Handler
import java.nio.ByteBuffer

// 每个虚拟接口独立重组。限制未完成报文和片数，拒绝重叠，租约结束时取消过期回调。
internal class TunFragments(private val loop:Handler) {
    companion object {
        private val ids=java.util.concurrent.atomic.AtomicInteger()
        // 仅本地输出分片。转发的 IPv6 数据包不能由路由器擅自拆分。
        fun split(bytes:ByteArray,mtu:Int,emit:(ByteArray)->Unit){
            val v6=bytes[0].toInt() ushr 4==6
            val ip=if(v6)40 else 20
            val h=if(v6)48 else 20
            val step=(mtu-h) and -8
            if(step<=0)return
            val id=ids.incrementAndGet()
            val length=bytes.size-ip
            for(start in 0 until length step step){
                val n=minOf(step,length-start)
                val more=start+n<length
                val part=ByteArray(h+n)
                bytes.copyInto(part,0,0,ip)
                bytes.copyInto(part,h,ip+start,ip+start+n)
                val b=ByteBuffer.wrap(part)
                if(v6){
                    b.putShort(4,(n+8).toShort()).put(6,44).put(40,bytes[6])
                    b.putShort(42,(start+if(more)1 else 0).toShort()).putInt(44,id)
                }else{
                    b.putShort(2,part.size.toShort()).putShort(4,id.toShort())
                    b.putShort(6,(start/8+if(more)8192 else 0).toShort()).putShort(10,0)
                    var sum=0
                    for(i in 0 until 20 step 2)sum+=b.getShort(i).toInt() and 65535
                    while(sum>65535)sum=(sum and 65535)+(sum ushr 16)
                    b.putShort(10,sum.inv().toShort())
                }
                emit(part)
            }
        }
    }
    // 只对投递本地 TCP/UDP 的报文移除已处理的扩展头，转发包保留原始链。
    // Fragment 前的头须逐片验证，Fragment 后的目的选项必须在重组后解析。
    fun local6(data:ByteArray,n:Int):ByteArray? {
        if(n !in 40..data.size)return null
        val next=data[6].toInt() and 255
        if(next==6 || next==17)return data
        return unpack(data,n,false,0)
    }
    private fun unpack(data:ByteArray,n:Int,reassembled:Boolean,depth:Int):ByteArray? {
        var next=data[6].toInt() and 255
        var off=40
        var count=depth
        while(next!=6 && next!=17){
            if(++count>12 || off+8>n)return null
            when(next){
                44->{
                    if(reassembled)return null
                    val packet=add(data,n,true,off)?:return null
                    return unpack(packet,packet.size,true,count)
                }
                0,60->{
                    if(next==0 && (off!=40 || reassembled))return null
                    val end=off+8*((data[off+1].toInt() and 255)+1)
                    if(end>n)return null
                    var pos=off+2
                    while(pos<end){
                        val tag=data[pos++].toInt() and 255
                        if(tag==0)continue
                        // 未实现的选项只接受 action=00，不忽略要求丢弃的选项。
                        if(tag>=64 || pos>=end)return null
                        pos+=1+(data[pos].toInt() and 255)
                        if(pos>end)return null
                    }
                }
                43->if(reassembled || data[off+3].toInt()!=0)return null
                else->return null
            }
            next=data[off].toInt() and 255
            off+=8*((data[off+1].toInt() and 255)+1)
        }
        if(off>n || n-off<(if(next==6)20 else 8))return null
        if(off==40)return data
        return ByteArray(40+n-off).also{
            data.copyInto(it,0,0,40)
            data.copyInto(it,40,off,n)
            ByteBuffer.wrap(it).put(6,next.toByte()).putShort(4,(n-off).toShort())
        }
    }

    private data class Key(val addresses:List<Byte>,val id:Int,val protocol:Int)
    private inner class Packet(val key:Key,val proto:Int,val extensionBytes:Int):Runnable {
        var header:ByteArray?=null
        var length=-1
        var used=0
        val slices=java.util.TreeMap<Int,ByteArray>()
        override fun run(){synchronized(this@TunFragments){pending.remove(key,this)}}
    }
    private val pending=mutableMapOf<Key,Packet>()
    @Synchronized fun clear(){
        pending.values.forEach{loop.removeCallbacks(it)}
        pending.clear()
    }
    @Synchronized fun add(data:ByteArray,n:Int,v6:Boolean,frag:Int=40):ByteArray? {
        val b=ByteBuffer.wrap(data)
        val h=if(v6)frag+8 else 20
        if(n<=h || n>data.size)return null
        val flags=b.getShort(if(v6)frag+2 else 6).toInt() and 65535
        val start=if(v6)flags and 65528 else (flags and 8191)*8
        val more=flags and (if(v6)1 else 8192)!=0
        val size=n-h
        val end=start+size
        val extensionBytes=if(v6)frag-40 else 0
        if(more && size%8!=0 || end>65535-(if(v6)extensionBytes else 20))return null
        val proto=data[if(v6)frag else 9].toInt() and 255
        if(proto!=6 && proto!=17 && !(v6 && proto==60))return null
        if(v6 && start==0){
            var off=h
            var kind=proto
            while(kind==60){
                if(off+8>n)return null
                kind=data[off].toInt() and 255
                off+=8*((data[off+1].toInt() and 255)+1)
            }
            if(off+(if(kind==6)20 else 8)>n || kind!=6 && kind!=17)return null
            if(kind==6 && off+((data[off+12].toInt() and 240) ushr 2)>n)return null
        }
        // IPv6 同一源、目的和 ID 只对应一条重组记录。偏移冲突的片不能通过改变
        // Next Header 占用第二条记录。IPv4 的协议字段仍然属于分片键。
        val key=Key(data.copyOfRange(if(v6)8 else 12,if(v6)40 else 20).toList(),
            if(v6)b.getInt(frag+4) else b.getShort(4).toInt(),if(v6)0 else proto)
        // IPv6 原子分片独立处理，不能影响同 ID 的其他分片。
        val atomic=v6 && start==0 && !more
        val p=if(atomic)Packet(key,proto,extensionBytes) else pending.getOrPut(key){
            if(pending.size>=64)return null
            Packet(key,proto,extensionBytes).also{loop.postDelayed(it,30000)}
        }
        fun discard(){
            pending.remove(key,p)
            loop.removeCallbacks(p)
        }
        val prev=p.slices.floorEntry(start)
        if(p.proto!=proto || p.extensionBytes!=extensionBytes ||
            p.slices.size>=256 || (prev!=null && prev.key+prev.value.size>start) ||
            (p.slices.ceilingKey(start)?:Int.MAX_VALUE)<end ||
            (p.length>=0 && (end>p.length || !more || end==p.length)) ||
            (!more && p.slices.isNotEmpty() && p.slices.lastKey()>=end)){
            discard()
            return null
        }
        if(start==0)p.header=data.copyOf(if(v6)40 else 20)
        if(!more)p.length=end
        p.slices[start]=data.copyOfRange(h,n)
        p.used+=size
        val header=p.header?:return null
        if(p.used!=p.length)return null
        discard()
        val result=header.copyOf(header.size+p.length)
        p.slices.forEach{(offset,bytes)->bytes.copyInto(result,header.size+offset)}
        val out=ByteBuffer.wrap(result)
        if(v6){
            out.put(6,proto.toByte()).putShort(4,p.length.toShort())
        }else{
            out.putShort(2,result.size.toShort()).putShort(6,0).putShort(10,0)
            var sum=0
            for(i in 0 until 20 step 2)sum+=out.getShort(i).toInt() and 65535
            while(sum>65535)sum=(sum and 65535)+(sum ushr 16)
            out.putShort(10,sum.inv().toShort())
        }
        return result
    }
}
