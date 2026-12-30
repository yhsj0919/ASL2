package dev.asl.ng.runtime

import android.system.OsConstants.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

// NETLINK_ROUTE 子集。按空间保存表和规则，拒绝不支持的选择器，避免扩大规则作用范围。
internal class TunRoutes {
    data class Link(val index:Int,val name:String,val up:Boolean,val mtu:Int,val ip:ByteArray?,val prefix:Int,val ip6:ByteArray?,val prefix6:Int,val queue:TunQueue)
    private data class Hop(val index:Int,val weight:Int,val via:List<Byte>?)
    private data class Entry(val dst:List<Byte>,val bits:Int,val table:Int,val index:Int,val priority:Int,
        val source:List<Byte>?=null,val srcBits:Int=0,val mark:Int?=null,val mask:Int=-1,
        val via:List<Byte>?=null,val preferred:List<Byte>?=null,val hops:List<Hop> = emptyList()) {
        fun contains(i:Int)=if(hops.isEmpty())index==i else hops.any{it.index==i}
        // 三层 ECMP。对相同源、目的保持稳定，链路关闭时只在可用下一跳中按权重选择。
        fun choose(ip:ByteArray,src:ByteArray?,up:(Hop)->Boolean):Hop? {
            if(hops.isEmpty())return Hop(index,1,via).takeIf(up)
            val live=hops.filter(up)
            if(live.isEmpty())return null
            var hash=ip.contentHashCode()*31+(src?.contentHashCode()?:0)
            hash=(hash xor (hash ushr 16))*0x45d9f3b
            var bucket=((hash xor (hash ushr 16)) ushr 1)%live.sumOf{it.weight}
            for(h in live){bucket-=h.weight;if(bucket<0)return h}
            return null
        }
        fun applies(ip:ByteArray,src:ByteArray?,tag:Int):Boolean {
            if(mark!=null && (tag and mask)!=(mark and mask))return false
            if(source!=null && (src==null || !Entry(source,srcBits,0,0,0).matches(src)))return false
            return matches(ip)
        }
        fun matches(ip:ByteArray) = dst.size==ip.size && dst.indices.all {
            // Byte 在 JVM 上有符号。先截到八位，避免高位为 1 的地址无法命中 /0。
            ((ip[it].toInt() xor dst[it].toInt()) and 255 and (255 shl (8-(bits-it*8).coerceIn(0,8))))==0
        }
    }
    // L3 TUN 无以太网地址。只维护本空间显式配置的 NUD 状态，不对宿主发起 ARP。
    private data class Neighbor(val dev:Int,val dst:List<Byte>)
    private val neighbors=linkedMapOf<Neighbor,Int>()
    private fun usable(h:Hop,dst:ByteArray):Boolean =
        neighbors[Neighbor(h.index,h.via?:dst.toList())]!=32
    private val rules=mutableListOf<Entry>()
    private val routes=mutableListOf<Entry>()
    // ioctl 与 rtnetlink 共用 main 表，任意入口添加的显式路由都能从另一入口删除。
    fun direct(dst:ByteArray,bits:Int,index:Int,add:Boolean):Int {
        val e=Entry(dst.toList(),bits,254,index,0)
        if(!add)return if(routes.remove(e))0 else ESRCH
        if(routes.any{it.table==254 && it.dst==e.dst && it.bits==bits && it.priority==0})return EEXIST
        if(routes.size>=256)return ENOSPC
        routes.add(e)
        return 0
    }
    private fun best(ip:ByteArray,table:Int,index:Int)=routes.filter{it.table==table && it.contains(index) && it.matches(ip)}
        .minWithOrNull(compareByDescending<Entry>{it.bits}.thenBy{it.priority})
    fun preferred(ip:ByteArray,table:Int,index:Int)=best(ip,table,index)?.preferred?.toByteArray()

    fun remove(index:Int){
        neighbors.keys.removeAll{it.dev==index}
        for(i in routes.indices.reversed()){
            val e=routes[i]
            if(!e.contains(index))continue
            val live=e.hops.filterNot{it.index==index}
            if(live.isEmpty())routes.removeAt(i) else routes[i]=e.copy(hops=live)
        }
    }
    fun select(ip:ByteArray,src:ByteArray?,tag:Int,up:(Int)->Boolean,main:()->Pair<Int,Int>?):Pair<Int,Int>? {
        fun table(id:Int):Int? {
            val r=routes.filter{it.table==id && it.matches(ip) && it.choose(ip,src){hop->up(hop.index) && usable(hop,ip)}!=null}
                .minWithOrNull(compareByDescending<Entry>{it.bits}.thenBy{it.priority})
            val base=if(id==254) main() else null
            return if(base!=null && base.second>(r?.bits?:-1))base.first else r?.choose(ip,src){hop->up(hop.index) && usable(hop,ip)}?.index
        }
        for(rule in rules.sortedBy{it.priority})if(rule.priority<32766 && rule.applies(ip,src,tag)) table(rule.table)?.let{return it to rule.table}
        table(254)?.let{return it to 254}
        for(rule in rules.sortedBy{it.priority})if(rule.priority>=32766 && rule.applies(ip,src,tag)) table(rule.table)?.let{return it to rule.table}
        return null
    }

    // rtattr 按 4 字节对齐，地址保持网络字节序，整数用 Linux 本机字节序。
    fun request(input:ByteArray,n:Int,links:List<Link>,update:(Link)->Unit,lookup:(ByteArray,ByteArray?,Int)->Pair<Int,Int>?):List<ByteArray> {
        if(n<16)return emptyList()
        val b=ByteBuffer.wrap(input,0,n).order(ByteOrder.LITTLE_ENDIAN)
        val length=b.getInt(0)
        val kind=b.getShort(4).toInt()
        val flags=b.getShort(6).toInt()
        val dump=flags and 0x300==0x300 && kind in listOf(18,22,26,30,34,38,42,46,102)
        val out=mutableListOf<ByteArray>()
        fun frame(type:Int,fill:ByteBuffer.()->Unit){
            val m=ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN)
            m.putInt(0).putShort(type.toShort()).putShort(if(dump)2 else 0).putInt(b.getInt(8)).putInt(b.getInt(12))
            m.fill()
            m.putInt(0,m.position())
            out.add(m.array().copyOf(m.position()))
        }
        fun error(e:Int):List<ByteArray>{
            frame(2){putInt(-e);put(input,0,16)}
            return out
        }
        fun ByteBuffer.attr(type:Int,data:ByteArray){
            putShort((4+data.size).toShort()).putShort(type.toShort()).put(data)
            while(position()%4!=0)put(0)
        }
        fun ByteBuffer.writeNumber(type:Int,v:Int){putShort(8).putShort(type.toShort()).putInt(v)}
        if(length !in 17..n)return error(EINVAL)
        val family=b.get(16).toInt() and 255
        // 只允许改动空间中已有的 TUN，不能把 setlink 或地址请求送到宿主。
        if(kind in 28..30){
            if(length<28 && !dump)return error(EINVAL)
            val dev=if(length>=28)b.getInt(20) else 0
            val state=if(length>=28)b.getShort(24).toInt() and 65535 else 0
            var target:List<Byte>?=null
            var off=28
            while(off+4<=length){
                val len=b.getShort(off).toInt() and 65535
                if(len<4 || off+len>length)return error(EINVAL)
                when(b.getShort(off+2).toInt()){
                    1->target=input.copyOfRange(off+4,off+len).toList()
                    8->if(len==8 && kind==30)Unit else return error(EINVAL)
                    else->return error(EOPNOTSUPP)
                }
                off+=(len+3) and -4
            }
            if(kind==30){
                for((key,nud) in neighbors){
                    val af=if(key.dst.size==4)2 else 10
                    if((dev!=0 && key.dev!=dev) || (family!=0 && family!=af) ||
                        (target!=null && key.dst!=target))continue
                    frame(28){
                        putInt(af);putInt(key.dev);putShort(nud.toShort());put(0);put(1)
                        attr(1,key.dst.toByteArray())
                    }
                }
                if(dump)frame(3){putInt(0)} else if(out.isEmpty())return error(ENOENT)
                return out
            }
            if(links.none{it.index==dev})return error(ENODEV)
            if(family !in listOf(2,10) || target==null || target.size!=(if(family==2)4 else 16))return error(EINVAL)
            val key=Neighbor(dev,target)
            if(kind==29)return error(if(neighbors.remove(key)==null)ENOENT else 0)
            if(state !in listOf(2,4,32,64,128) || b.get(26).toInt()!=0)return error(EOPNOTSUPP)
            if(key in neighbors && flags and 512!=0)return error(EEXIST)
            if(key !in neighbors && flags and 1024==0)return error(ENOENT)
            if(neighbors.size>=1024 && key !in neighbors)return error(ENOSPC)
            neighbors[key]=state
            return error(0)
        }
        if(kind in 40..42 || kind in 44..46){
            val filter=kind>=44
            if(length<36 && !dump)return error(EINVAL)
            val index=if(length>=36)b.getInt(20) else 0
            val id=if(length>=36)b.getInt(24) else 0
            if(kind==42 || kind==46){
                for(l in links)if(index==0 || index==l.index){
                    val tree=l.queue.htb?:continue
                    if(filter)tree.rules(l.index).forEach{payload->frame(44){put(payload)}}
                    else tree.dump(l.index,id).forEach{payload->frame(40){put(payload)}}
                }
                if(dump)frame(3){putInt(0)} else if(out.isEmpty())return error(ENOENT)
                return out
            }
            val tree=links.find{it.index==index}?.queue?.htb?:return error(ENOENT)
            var raw=ByteArray(0)
            var off=36
            while(off+4<=length){
                val len=b.getShort(off).toInt() and 65535
                if(len<4 || off+len>length)return error(EINVAL)
                when(b.getShort(off+2).toInt() and 0x3fff){
                    1->if(String(input,off+4,len-4).trimEnd(0.toChar())!=(if(filter)"fw" else "htb"))return error(EOPNOTSUPP)
                    2->raw=input.copyOfRange(off+4,off+len)
                    else->return error(EOPNOTSUPP)
                }
                off+=(len+3) and -4
            }
            if(filter){
                if(b.getInt(28)!=tree.handle)return error(EOPNOTSUPP)
                return error(tree.filter(id,b.getInt(32),kind==45,flags,raw))
            }
            return error(tree.change(id,b.getInt(28),kind==41,flags,raw))
        }
        if(dump && kind==102){
            // FIFO 没有子类、过滤器和链。
            frame(3){putInt(0)}
            return out
        }
        if(kind in 36..38){
            if(length<36 && !dump)return error(EINVAL)
            val index=if(length>=36)b.getInt(20) else 0
            if(kind==38){
                for(l in links)if(index==0 || index==l.index)frame(36){l.queue.encode(this,l.index)}
                if(!dump && out.isEmpty())return error(ENODEV)
            }else{
                val link=links.find{it.index==index}?:return error(ENODEV)
                if(b.getInt(28)!=-1)return error(EOPNOTSUPP)
                var name=""
                var limit=0
                var delay=0L
                var tree:ByteArray?=null
                var priomap:ByteArray?=null
                var rate=0L
                var loss=0
                var offset=36
                while(offset+4<=length){
                    val len=b.getShort(offset).toInt() and 65535
                    if(len<4 || offset+len>length)return error(EINVAL)
                    when(b.getShort(offset+2).toInt()){
                        1->name=String(input,offset+4,len-4,Charsets.US_ASCII).trimEnd(0.toChar())
                        2->if(len==8 && name!="netem")limit=b.getInt(offset+4)
                        else if(name=="htb"){
                            tree=TunHtb.config(input.copyOfRange(offset+4,offset+len))?:return error(EOPNOTSUPP)
                            limit=1000
                        }
                        else if(name=="prio" && (len==24 || len==28)){
                            // iproute2 addattr_nest_compat 在固定参数后追加空 TCA_OPTIONS。
                            // 只接受空嵌套，不把多队列硬件卸载等未知请求当作成功。
                            if(len==28 && b.getInt(offset+24)!=0x20004)return error(EOPNOTSUPP)
                            limit=b.getInt(offset+4)
                            priomap=input.copyOfRange(offset+8,offset+24)
                            if(limit !in 2..16 || priomap.any{it.toInt() !in 0 until limit})return error(EINVAL)
                        }
                        else if(name=="netem" && len>=28){
                            // netem 固定延迟、独立随机丢包和串行链路速率。
                            limit=b.getInt(offset+8)
                            loss=b.getInt(offset+12)
                            if(b.getInt(offset+16)!=0 || b.getLong(offset+20)!=0L)return error(EOPNOTSUPP)
                            var pos=offset+28
                            while(pos+4<=offset+len){
                                val size=b.getShort(pos).toInt() and 65535
                                if(size<4 || pos+size>offset+len)return error(EINVAL)
                                when(b.getShort(pos+2).toInt()){
                                    6->{
                                        if(size!=20 || b.getLong(pos+8)!=0L || b.getInt(pos+16)!=0)return error(EOPNOTSUPP)
                                        rate=b.getInt(pos+4).toLong() and 0xffffffffL
                                    }
                                    9->Unit
                                    10->if(size==12)delay=b.getLong(pos+4) else return error(EINVAL)
                                    11->if(size!=12 || b.getLong(pos+4)!=0L)return error(EOPNOTSUPP)
                                    else->return error(EOPNOTSUPP)
                                }
                                pos+=(size+3) and -4
                            }
                            if(delay !in 0L..3600000000000L)return error(EINVAL)
                            if(delay==0L && b.getInt(offset+4)!=0)return error(EOPNOTSUPP)
                        }else return error(EOPNOTSUPP)
                        else->return error(EOPNOTSUPP)
                    }
                    offset+=(len+3) and -4
                }
                return error(link.queue.configure(kind==37,flags,b.getInt(24),name,limit,delay,rate,loss,priomap,tree))
            }
        }else if(kind in listOf(16,19,20,21)){
            val link=kind==16 || kind==19
            var off=if(link)32 else 24
            if(length<off)return error(EINVAL)
            val attrs=mutableMapOf<Int,ByteArray>()
            while(off+4<=length){
                val len=b.getShort(off).toInt() and 65535
                if(len<4 || off+len>length)return error(EINVAL)
                attrs[b.getShort(off+2).toInt()]=input.copyOfRange(off+4,off+len)
                off+=(len+3) and -4
            }
            val l=links.find{it.index==b.getInt(20)}?:return error(ENODEV)
            if(link){
                val change=b.getInt(28)
                if(change and 1.inv()!=0 || attrs.keys.any{it!=4})return error(EOPNOTSUPP)
                val mtu=attrs[4]?.let{
                    if(it.size!=4)return error(EINVAL)
                    ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).int
                }?:l.mtu
                if(mtu !in 68..65535 || (l.ip6!=null && mtu<1280))return error(EINVAL)
                update(l.copy(mtu=mtu,up=if(change==0)l.up else b.getInt(24) and 1!=0))
            }else{
                if(attrs.keys.any{it !in listOf(1,2,8)})return error(EOPNOTSUPP)
                val addr=attrs[2]?:attrs[1]?:return error(EINVAL)
                val bits=b.get(17).toInt() and 255
                if(family !in listOf(2,10) || addr.size!=(if(family==2)4 else 16) || bits>addr.size*8)return error(EINVAL)
                if(family==10 && l.mtu<1280)return error(EINVAL)
                if(attrs[1]?.contentEquals(addr)==false)return error(EOPNOTSUPP)
                val current=if(family==2)l.ip else l.ip6
                if(kind==21 && current?.contentEquals(addr)!=true)return error(EADDRNOTAVAIL)
                if(kind==20 && current!=null && flags and 256==0)return error(EEXIST)
                val value=if(kind==21)null else addr
                update(if(family==2)l.copy(ip=value,prefix=bits) else l.copy(ip6=value,prefix6=bits))
            }
            return error(0)
        }else if(kind==22){
            for(l in links)for(addr in listOfNotNull(l.ip,l.ip6)){
                val af=if(addr.size==4)2 else 10
                if(family!=0 && af!=family)continue
                frame(20){
                    put(af.toByte());put((if(af==2)l.prefix else l.prefix6).toByte());putShort(128);putInt(l.index)
                    attr(1,addr);attr(2,addr)
                }
            }
        }else if(kind==18){
            // iproute2 用单条 RTM_GETLINK 按 IFLA_IFNAME 或索引查询；
            // 只有 dump 可返回整张表，否则后续规则会误用第一张网卡。
            val index=if(!dump && length>=24)b.getInt(20) else 0
            var name:String?=null
            var off=32
            while(!dump && off+4<=length){
                val bytes=b.getShort(off).toInt() and 65535
                if(bytes<4 || off+bytes>length)return error(EINVAL)
                if(b.getShort(off+2).toInt()==3)name=String(input,off+4,bytes-4,Charsets.US_ASCII).trimEnd(0.toChar())
                off+=(bytes+3) and -4
            }
            val selected=if(dump)links else links.filter{(index==0 || it.index==index) && (name==null || it.name==name)}
            if(!dump && selected.size!=1)return error(ENODEV)
            for(l in selected)frame(16){
                putInt(65534 shl 16);putInt(l.index);putInt(if(l.up)0xd1 else 0x90);putInt(0)
                attr(3,(l.name+"\u0000").toByteArray());writeNumber(4,l.mtu)
            }
        } else {
            val rule=kind in 32..34
            if(!rule && kind !in 24..26)return error(EOPNOTSUPP)
            val entries=if(rule)rules else routes
            val attrs=mutableMapOf<Int,ByteArray>()
            var i=28
            while(i+4<=length){
                val size=b.getShort(i).toInt() and 65535
                if(size<4 || i+size>length)return error(EINVAL)
                attrs[b.getShort(i+2).toInt()]=input.copyOfRange(i+4,i+size)
                i+=(size+3) and -4
            }
            fun number(k:Int,default:Int=0)=attrs[k]?.let{
                if(it.size!=4)return@let -1
                ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).int
            }?:default
            fun output(e:Entry){
                frame(if(rule)32 else 24){
                    put(if(e.dst.size==4)2 else 10);put(e.bits.toByte());put(e.srcBits.toByte());put(0)
                    put(if(e.table<256)e.table.toByte() else 0);put(if(rule)0 else 3);put(if(rule || e.via!=null)0 else -3);put(1);putInt(0)
                    if(e.bits>0)attr(1,e.dst.toByteArray())
                    if(e.hops.isNotEmpty()){
                        val data=ByteBuffer.allocate(16*28).order(ByteOrder.LITTLE_ENDIAN)
                        for(h in e.hops){
                            val len=if(h.via==null)8 else 12+h.via.size
                            data.putShort(len.toShort()).put(0).put((h.weight-1).toByte()).putInt(h.index)
                            h.via?.let{data.attr(5,it.toByteArray())}
                        }
                        attr(9,data.array().copyOf(data.position()))
                    }else if(!rule)writeNumber(4,e.index)
                    e.source?.let{attr(2,it.toByteArray())}
                    e.mark?.let{writeNumber(10,it);writeNumber(16,e.mask)}
                    e.via?.let{attr(5,it.toByteArray())}
                    e.preferred?.let{attr(7,it.toByteArray())}
                    if(rule || e.priority!=0)writeNumber(6,e.priority)
                    writeNumber(15,e.table)
                }
            }
            if(dump){
                for(e in entries)if(family==0 || family==(if(e.dst.size==4)2 else 10))output(e)
            }else{
                if(length<28 || family !in listOf(2,10))return error(EINVAL)
                val bits=b.get(17).toInt() and 255
                val size=if(family==2)4 else 16
                val dst=attrs[1]?:ByteArray(size)
                if(dst.size!=size || bits>size*8)return error(EINVAL)
                if(kind==26){
                    val (idx,selected)=lookup(dst,attrs[2],number(16))?:return error(ENETUNREACH)
                    val route=best(dst,selected,idx)
                    output(Entry(dst.toList(),size*8,selected,idx,0,via=route?.choose(dst,attrs[2]){it.index==idx && usable(it,dst)}?.via,preferred=route?.preferred))
                }else{
                    val srcBits=b.get(18).toInt() and 255
                    val allowed=if(rule)setOf(1,2,6,10,15,16,21) else setOf(1,4,5,6,7,9,15)
                    if(b.get(19).toInt()!=0 || b.get(23).toInt() !in 0..1 || attrs.keys.any{it !in allowed}
                        || (!rule && srcBits!=0) || (rule && b.getInt(24)!=0))return error(EOPNOTSUPP)
                    if(srcBits>size*8 || (srcBits>0 && attrs[2]?.size!=size) ||
                        listOf(2,5,7).any{it in attrs && attrs[it]?.size!=size} ||
                        listOf(4,6,10,15,16).any{it in attrs && attrs[it]?.size!=4})return error(EINVAL)
                    val id=number(15,b.get(20).toInt() and 255)
                    var idx=number(4)
                    val priority=number(6)
                    val hops=mutableListOf<Hop>()
                    // RTA_MULTIPATH 由 rtnexthop 和嵌套网关属性组成。先完整校验再替换旧路由。
                    attrs[9]?.let { raw->
                        if(idx!=0 || 5 in attrs || raw.isEmpty())return error(EINVAL)
                        val r=ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                        while(r.hasRemaining()){
                            if(r.remaining()<8 || hops.size>=16)return error(EINVAL)
                            val end=r.position()+(r.short.toInt() and 65535)
                            if(end>raw.size || end<r.position()+6)return error(EINVAL)
                            if(r.get().toInt()!=0)return error(EOPNOTSUPP)
                            val weight=(r.get().toInt() and 255)+1
                            val dev=r.int
                            if(links.none{it.index==dev})return error(ENODEV)
                            val gw=if(r.position()==end)null else{
                                if(end-r.position()!=size+4 || r.short.toInt()!=size+4 || r.short.toInt()!=5)return error(EOPNOTSUPP)
                                ByteArray(size).also{r.get(it)}
                            }
                            if(gw!=null && kind==24 && lookup(gw,null,0)?.first!=dev)return error(ENETUNREACH)
                            if(hops.any{it.index==dev && it.via==gw?.toList()})return error(EEXIST)
                            hops.add(Hop(dev,weight,gw?.toList()))
                        }
                    }
                    val via=attrs[5]
                    if(via!=null && idx==0 && kind==24)
                        idx=lookup(via,null,0)?.first?:return error(ENETUNREACH)
                    // 点对点 TUN 没有二层邻居解析，下一跳选择出口，不修改 IP 包目的地址。
                    if(via!=null && kind==24 && b.getInt(24) and 4==0 && lookup(via,null,0)?.first!=idx)
                        return error(ENETUNREACH)
                    if(7 in attrs && links.none{(if(size==4)it.ip else it.ip6)?.contentEquals(attrs[7])==true})return error(EINVAL)
                    val e=Entry(dst.toList(),bits,if(id==0)254 else id,idx,priority,
                        if(srcBits>0)attrs[2]?.toList() else null,srcBits,
                        if(10 in attrs)number(10) else null,number(16,-1),via?.toList(),attrs[7]?.toList(),hops)
                    if(kind==25 || kind==33){
                        val old=entries.firstOrNull{it.dst.size==size && (bits==0 && rule || it.dst==e.dst && it.bits==bits)
                            && (srcBits==0 || it.source==e.source && it.srcBits==srcBits)
                            && (10 !in attrs || it.mark==e.mark && it.mask==e.mask)
                            && (hops.isEmpty() || hops==it.hops) && (via==null || it.via==e.via)
                            && (rule && id==0 || it.table==e.table) && (idx==0 || it.index==idx) && (6 !in attrs || it.priority==priority)}
                            ?:return error(ESRCH)
                        entries.remove(old)
                    }else{
                        if(!rule && hops.isEmpty() && links.none{it.index==idx})return error(ENODEV)
                        if(entries.size>=256)return error(ENOSPC)
                        val old=entries.find{if(rule)it==e else it.dst==e.dst && it.bits==bits && it.priority==priority && it.table==e.table}
                        if(old!=null){
                            if(flags and 256==0)return error(EEXIST)
                            entries.remove(old)
                        }
                        entries.add(e)
                    }
                    return error(0)
                }
            }
        }
        if(dump)frame(3){putInt(0)}
        return out
    }
}
