package dev.asl.ng.runtime

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// 与 CameraArbiter.kt 一起编译即可在 JVM 检查，不依赖 Android 或真实摄像头。
private fun cancellationAndReentry() {
    val camera = CameraArbiter<String>()
    check(camera.acquire("A"))
    check(!camera.acquire("B"))
    check(!camera.acquire("C"))
    check(!camera.acquire("B"))
    check(camera.acquire("A"))

    // 排队中取消再申请，必须重新排到末尾。重复释放不得误伤当前使用者。
    camera.release("B")
    camera.release("B")
    check(!camera.acquire("B"))
    check(camera.acquire("A"))
    camera.release("A")
    camera.release("A")
    check(!camera.acquire("B"))
    check(!camera.acquire("D"))
    // C 已排到队首但尚未轮询，窗口关闭后直接轮到 B。
    camera.release("C")
    check(!camera.acquire("D"))
    check(camera.acquire("B"))
    camera.release("B")
    check(camera.acquire("D"))
    camera.release("D")
    check(camera.acquire("A"))
    camera.release("A")
}

private fun fairRotation() {
    val camera = CameraArbiter<Int>()
    val clients = 0 until 8
    for (client in clients) check(camera.acquire(client) == (client == 0))
    // 每轮都让上个持有者最先重试，其余客户端按逆序轮询，队首仍应按顺序获准。
    repeat(100) {
        for (owner in clients) {
            for (other in clients.reversed()) {
                if (other != owner) check(!camera.acquire(other))
            }
            check(camera.acquire(owner))
            camera.release(owner)
            check(!camera.acquire(owner))
        }
    }
    for (client in clients) camera.release(client)
    check(camera.acquire(100))
}

private fun concurrentRequests() {
    val camera = CameraArbiter<Int>()
    val clients = 0 until 8
    val pool = Executors.newFixedThreadPool(clients.count())
    try {
        val start = CountDownLatch(1)
        val requests = clients.map { client ->
            pool.submit<Boolean> {
                start.await()
                camera.acquire(client)
            }
        }
        start.countDown()
        // 等待所有申请返回后再释放，整个批次只能有一个成功。
        val granted = requests.map { it.get(5, TimeUnit.SECONDS) }
        check(granted.count { it } == 1)
        for (client in clients) check(camera.acquire(client) == granted[client])
        for (client in clients) camera.release(client)
        check(camera.acquire(100))
    } finally {
        pool.shutdownNow()
    }
}

fun main() {
    cancellationAndReentry()
    fairRotation()
    concurrentRequests()
    println("CameraArbiter PASS")
}
