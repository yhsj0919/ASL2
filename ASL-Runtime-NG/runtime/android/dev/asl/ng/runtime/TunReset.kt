package dev.asl.ng.runtime

import java.nio.ByteBuffer

/** 对本地未监听 TCP 端口生成 RST。ACK 段用对端确认号作序号，SYN 和 FIN 各占一个字节。 */
internal object TunReset {
    private fun checksum(b:ByteBuffer,start:Int,end:Int,seed:Int):Int {
        var sum=seed
        for(i in start until end step 2)
            sum+=if(i+1<end)b.getShort(i).toInt() and 65535 else (b.get(i).toInt() and 255) shl 8
        while(sum>65535)sum=(sum and 65535)+(sum ushr 16)
        return sum.inv() and 65535
    }
    fun reply(data:ByteArray,n:Int,h:Int):ByteArray? {
        val b=ByteBuffer.wrap(data)
        val flags=data[h+13].toInt()
        val bytes=(data[h+12].toInt() and 240) ushr 2
        val addr=if(h==20)12 else 8
        val half=(h-addr)/2
        val src=data[addr].toInt() and 255
        if(flags and 4!=0 || bytes !in 20..(n-h) || checksum(b,addr,n,n-h+6)!=0)return null
        if((h==20 && (src==0 || src>=224)) || (h==40 && src==255))return null
        val out=ByteBuffer.allocate(h+20)
        if(h==20)out.putInt(0x45000028).putInt(0x4000).put(64).put(6).putShort(0)
        else out.putInt(0x60000000).putShort(20).put(6).put(64)
        out.put(data,addr+half,half).put(data,addr,half)
        if(h==20)out.putShort(10,checksum(out,0,20,0).toShort())
        out.putShort(b.getShort(h+2)).putShort(b.getShort(h))
        if(flags and 16!=0)out.putInt(b.getInt(h+8)).putInt(0).put(0x50).put(4)
        else out.putInt(0).putInt(b.getInt(h+4)+n-h-bytes+Integer.bitCount(flags and 3)).put(0x50).put(20)
        out.putShort(h+16,checksum(out,addr,h+20,26).toShort())
        return out.array()
    }
}
