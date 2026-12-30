package dev.asl.ng.runtime

// 空间 TCP 不经过内核的 tcp_cubic。用单调时钟按发送轮次跟踪 ACK 列车和
// 最低 RTT 上升，避免把一次累计确认折算成多份时延样本。所有时间单位为微秒。
internal class TunHyStart {
    private var minDelay=Long.MAX_VALUE
    private var roundDelay=Long.MAX_VALUE
    private var started=-1L
    private var last=0L
    private var end=0
    private var samples=0
    private var found=false

    fun reset(){
        started=-1
        minDelay=Long.MAX_VALUE
        found=false
    }

    fun detect(now:Long,delay:Long,ack:Int,next:Int,cwnd:Int):Boolean {
        if(found)return false
        minDelay=minOf(minDelay,maxOf(1L,delay))
        // 序号可能绕回；同一发送窗口的跨度总是远小于 2^31。
        if(started<0 || ack-end>0){
            started=now
            last=now
            end=next
            roundDelay=Long.MAX_VALUE
            samples=0
        }
        if(cwnd<16)return false
        if(now-last<=2000){
            last=now
            // 本空间没有内核 pacing 和 GSO，ACK 成列时间以半个最短 RTT 为界。
            if(now-started>minDelay/2)found=true
        }
        roundDelay=minOf(roundDelay,delay)
        if(++samples>8 && roundDelay>minDelay+(minDelay/8).coerceIn(4000L,16000L))found=true
        return found
    }
}
