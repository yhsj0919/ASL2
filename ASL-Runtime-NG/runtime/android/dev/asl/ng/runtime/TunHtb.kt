package dev.asl.ng.runtime

import android.system.OsConstants.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

// Linux tc_htb_glob / tc_htb_opt。每个空间的设备独享类树，使用 drain 传入的单调时钟。
internal class TunHtb(val handle:Int,val init:ByteArray) {
    private val default=handle or (view(init).getInt(8) and 65535)
    private val r2q=uint(view(init),4).coerceAtLeast(1)
    // tc 按 PSCHED_TICKS 传入 burst/cburst 的传输时间，每 tick 为 64 ns。
    // 令牌用纳秒余额表示，保留小数以免高速小包每次取整产生系统误差。
    private class Bucket(val perSecond:Long, spec:ByteBuffer, offset:Int, capacity:Int) {
        private val maximum=(uint(spec,capacity)*64).toDouble()
        private val overhead=spec.getShort(offset+2).toInt() and 65535
        private val mpu=spec.getShort(offset+6).toInt() and 65535
        private val atm=spec.get(offset+1).toInt() and 15==2
        private var credit=maximum
        private var stamp=0L
        fun reset(){credit=maximum;stamp=0}
        private fun available(now:Long)=minOf(maximum,credit+(now-stamp).coerceAtLeast(0))
        fun waitNs(now:Long)=kotlin.math.ceil(-available(now)).toLong().coerceAtLeast(0)
        fun ticks(now:Long)=(available(now)/64).toInt()
        fun charge(size:Int,now:Long){
            val charged=maxOf(mpu,size+overhead)
            val bytes=if(atm)((charged+47)/48)*53 else charged
            // 与 Linux HTB 一样，非负余额允许发出一整个包，透支由后续包偿还。
            credit=maxOf(-60e9,available(now)-bytes*1e9/perSecond)
            stamp=now
        }
    }
    private class Stats {
        var bytes=0L
        var packets=0
        var drops=0
        var lends=0
        var borrows=0
        var backlog=0
    }
    private class Node(val id:Int,val parent:Int,val params:ByteArray,val depth:Int,
                       val rate:Bucket,val ceil:Bucket,val quantum:Long,val priority:Int,
                       val stats:Stats){
        var children=0
        // 叶子在不同借用层独立轮转，借用父类带宽不会消耗自身保底轮次。
        val level get()=if(children==0)0 else 7-depth
        val remaining=LongArray(8){quantum}
        val turn=LongArray(8)
    }
    private var sequence=0L
    private var lastDrain=0L
    private val nodes=linkedMapOf<Int,Node>()
    companion object {
        private fun view(bytes:ByteArray)=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        private fun uint(b:ByteBuffer,i:Int)=b.getInt(i).toLong() and 0xffffffffL
        private fun attrs(bytes:ByteArray):Map<Int,ByteArray>? {
            val b=view(bytes)
            val out=mutableMapOf<Int,ByteArray>()
            while(b.hasRemaining()){
                if(b.remaining()<4)return null
                val start=b.position()
                val len=b.short.toInt() and 65535
                val tag=b.short.toInt() and 0x3fff
                if(len<4 || start+len>bytes.size)return null
                out[tag]=bytes.copyOfRange(start+4,start+len)
                val end=start+((len+3) and -4)
                if(end>bytes.size)return null
                b.position(end)
            }
            return out
        }
        fun config(raw:ByteArray):ByteArray?{
            val a=attrs(raw)?:return null
            if(a.keys.any{it!=2 && it!=8})return null
            return a[2]?.takeIf{it.size==20 && view(it).getInt(0)==3}
        }
    }
    @Synchronized fun change(id:Int,parent:Int,delete:Boolean,flags:Int,raw:ByteArray):Int {
        // TC_H_ROOT 是父节点哨兵，不能作为类号，否则沿父链扣费时会形成自环。
        if(id==-1 || id and -65536!=handle || id==handle)return EINVAL
        val old=nodes[id]
        if(delete){
            if(old==null)return ENOENT
            if(old.children!=0 || filters.any{it.dest==id} || queues[id]?.isNotEmpty()==true)return EBUSY
            nodes.remove(id)
            nodes[old.parent]?.let{it.children--}
            return 0
        }
        if(id in nodes && flags and 512!=0)return EEXIST
        if(id !in nodes && flags and 1024==0)return ENOENT
        if(id !in nodes && nodes.size>=256)return ENOSPC
        // 未指定 parent 的 change 沿用旧类。拒绝在线改挂，避免孤立队列和环。
        val parentId=if(parent==0)old?.parent?:return EINVAL else parent
        if(old!=null && parentId!=old.parent)return EINVAL
        if(queues[parentId]?.isNotEmpty()==true || filters.any{it.dest==parentId})return EBUSY
        var cursor=parentId
        var depth=0
        while(cursor!=handle && cursor!=-1){
            if(cursor==id || ++depth>=8)return EINVAL
            cursor=nodes[cursor]?.parent?:return ENOENT
        }
        val a=attrs(raw)?:return EINVAL
        if(a.keys.any{it !in listOf(1,3,4,6,7,8)})return EOPNOTSUPP
        val params=a[1]?.takeIf{it.size==44}?:return EINVAL
        fun rate(key:Int,at:Int):Long{
            val ext=a[key]?:return view(params).getInt(at).toLong() and 0xffffffffL
            return if(ext.size==8)view(ext).long else -1
        }
        val rate=rate(6,8)
        val ceil=rate(7,20)
        if(rate<=0 || ceil<rate)return EINVAL
        val spec=view(params)
        val quantum=uint(spec,32).takeIf{it!=0L} ?: (rate/r2q).coerceIn(1000L,200000L)
        val priority=minOf(7L,uint(spec,40)).toInt()
        spec.putInt(32,quantum.toInt()).putInt(40,priority)
        val node=Node(id,parentId,params,depth,Bucket(rate,spec,0,24),Bucket(ceil,spec,12,28),
            quantum,priority,old?.stats?:Stats())
        if(old==null)nodes[parentId]?.let{it.children++} else node.children=old.children
        nodes[id]=node
        return 0
    }
    private data class Filter(val mark:Int,val mask:Int,val info:Int,val dest:Int)
    private val filters=mutableListOf<Filter>()
    @Synchronized fun filter(id:Int,info:Int,delete:Boolean,flags:Int,raw:ByteArray):Int{
        val key=filters.find{it.mark==id && it.info==info}
        if(delete)return if(filters.remove(key))0 else ENOENT
        if(key!=null && flags and 512!=0)return EEXIST
        val a=attrs(raw)?:return EINVAL
        if(a.keys.any{it!=1 && it!=5})return EOPNOTSUPP
        val dest=a[1]?.takeIf{it.size==4}?.let{view(it).int}?:return EINVAL
        if(dest !in nodes || nodes.values.any{it.parent==dest})return EINVAL
        val mask=a[5]?.let{if(it.size!=4)return EINVAL;view(it).int}?:-1
        if(filters.size>=256)return ENOSPC
        filters.remove(key)
        filters.add(Filter(id,mask,info,dest))
        filters.sortBy{it.info ushr 16}
        return 0
    }
    @Synchronized fun rules(index:Int)=filters.map{f->
        val b=ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0).putInt(index).putInt(f.mark).putInt(handle).putInt(f.info)
        b.putShort(7).putShort(1).putInt(0x7766)
        b.putShort(20).putShort(2).putShort(8).putShort(1).putInt(f.dest)
        b.putShort(8).putShort(5).putInt(f.mask)
        b.array()
    }
    private val queues=linkedMapOf<Int,ArrayDeque<ByteArray>>()
    @Synchronized fun clear(){
        queues.clear()
        nodes.values.forEach{
            it.rate.reset()
            it.ceil.reset()
            it.remaining.fill(it.quantum)
            it.turn.fill(0L)
            it.stats.backlog=0
        }
        sequence=0
        lastDrain=0
    }
    @Synchronized fun enqueue(data:ByteArray,mark:Int):Boolean{
        val proto=if(data[0].toInt() ushr 4==4)8 else 0xdd86
        val target=filters.find{((it.info and 65535)==0x300 || (it.info and 65535)==proto) &&
            (mark and it.mask)==it.mark}?.dest?:default
        val leaf=nodes[target]?.takeIf{it.children==0}
        val id=leaf?.id?:0
        val q=queues.getOrPut(id){ArrayDeque()}
        if(q.size>=1000){
            leaf?.let{it.stats.drops++}
            return false
        }
        if(leaf!=null){
            if(q.isEmpty()){
                leaf.remaining.fill(leaf.quantum)
                leaf.turn.fill(++sequence)
            }
            leaf.stats.backlog+=data.size
        }
        q.addLast(data)
        return true
    }
    // 从叶到根寻找最近可借用的 rate 桶，路径上每一级 ceil 均须可用。
    // 先比较出借层级，再比较优先级；同层同优先级按字节 quantum 轮转。
    @Synchronized fun drain(now:Long,write:(ByteArray)->Boolean):Long{
        lastDrain=now
        var earliest=Long.MAX_VALUE
        var chosen:Int?=null
        var rank=Int.MAX_VALUE
        var turn=Long.MAX_VALUE
        var level=0
        for((id,q) in queues){
            if(q.isEmpty())continue
            if(id==0){chosen=id;break}
            val leaf=nodes.getValue(id)
            var node:Node?=leaf
            var rateWait=Long.MAX_VALUE
            var ceilWait=0L
            var lender=-1
            while(node!=null){
                ceilWait=maxOf(ceilWait,node.ceil.waitNs(now))
                val wait=node.rate.waitNs(now)
                if(lender<0 && wait==0L)lender=node.level
                rateWait=minOf(rateWait,wait)
                node=nodes[node.parent]
            }
            if(ceilWait!=0L || lender<0){
                earliest=minOf(earliest,now+maxOf(ceilWait,rateWait))
                continue
            }
            val score=leaf.priority+8*lender
            if(score<rank || score==rank && leaf.turn[lender]<turn){
                rank=score
                chosen=id
                level=lender
                turn=leaf.turn[lender]
            }
        }
        val id=chosen?:return earliest
        val q=queues.getValue(id)
        val data=q.first()
        if(!write(data))return now+2000000
        q.removeFirst()
        if(q.isEmpty())queues.remove(id)
        var node=nodes[id]
        if(node!=null){
            node.stats.backlog-=data.size
            node.remaining[level]-=data.size.toLong()
            if(node.remaining[level]<0L){
                node.remaining[level]+=node.quantum
                node.turn[level]=++sequence
            }
        }
        while(node!=null){
            // 借来的包只扣本级 ceil，不欠本级保底。出借层及更高祖先扣两桶。
            val stats=node.stats
            if(node.level>=level){
                node.rate.charge(data.size,now)
                if(node.level==level)stats.lends++
            }else stats.borrows++
            node.ceil.charge(data.size,now)
            stats.packets++
            stats.bytes+=data.size
            node=nodes[node.parent]
        }
        return 0L
    }
    @Synchronized fun dump(index:Int,id:Int):List<ByteArray> =
        nodes.values.filter{id==0 || it.id==id}.map{node->
            val b=ByteBuffer.allocate(192).order(ByteOrder.LITTLE_ENDIAN)
            b.putInt(0).putInt(index).putInt(node.id).putInt(node.parent).putInt(0)
            b.putShort(8).putShort(1).putInt(0x627468)
            val start=b.position()
            view(node.params).putInt(36,node.level)
            b.putShort(52).putShort(2).putShort(48).putShort(1).put(node.params)
            if(node.rate.perSecond>0xffffffffL)b.putShort(12).putShort(6).putLong(node.rate.perSecond)
            if(node.ceil.perSecond>0xffffffffL)b.putShort(12).putShort(7).putLong(node.ceil.perSecond)
            b.putShort(start,(b.position()-start).toShort())
            val stats=node.stats
            b.putShort(44).putShort(3).putLong(stats.bytes).putInt(stats.packets).putInt(stats.drops)
                .putInt(0).putInt(0).putInt(0).putInt(queues[node.id]?.size?:0).putInt(stats.backlog).putInt(0)
            // TCA_XSTATS 使用最近一次调度时刻的令牌余额，单位与 burst 相同。
            b.putShort(24).putShort(4).putInt(stats.lends).putInt(stats.borrows).putInt(0)
                .putInt(node.rate.ticks(lastDrain)).putInt(node.ceil.ticks(lastDrain))
            b.array().copyOf(b.position())
        }
}
