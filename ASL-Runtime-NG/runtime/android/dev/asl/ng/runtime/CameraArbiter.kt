package dev.asl.ng.runtime

/**
 * 同一摄像头的会话按首次请求顺序排队。队首独占使用权，释放后为下一位保留，
 * 避免轮询频率高的窗口抢在等待者之前重新打开相机。
 *
 * 每个会话使用唯一且稳定的标识。未取得使用权时可重试，停止读取、撤权或退出时
 * 即使尚在排队也必须调用 release，否则后续会话会一直等待。
 */
internal class CameraArbiter<T : Any> {
    private val clients = LinkedHashSet<T>()

    @Synchronized
    fun acquire(client: T): Boolean {
        // 重复加入不会改变顺序，也不增加引用计数，重入后只需归还一次。
        clients.add(client)
        return clients.first() == client
    }

    @Synchronized
    fun release(client: T) {
        clients.remove(client)
    }
}
