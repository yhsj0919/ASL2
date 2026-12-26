package dev.asl.ng

import android.content.Context
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import dev.asl.ng.runtime.GuestAccelerometer
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceDevices
import java.io.IOException
import kotlin.math.abs
import kotlin.math.sqrt

internal object AccelerometerTrial {
    private const val TAG = "NGAccelQA"
    private data class Sample(val ns: Long, val x: Float, val y: Float, val z: Float,
                              val sequence: Long, val skipped: Long) {
        fun magnitude() = sqrt((x * x + y * y + z * z).toDouble())
    }

    fun interface Consent { @Throws(IOException::class) fun set(active: Boolean) }

    @JvmStatic
    @Throws(Exception::class)
    fun run(context: Context, space: LinuxSpace, endpoint: GuestAccelerometer, consent: Consent) {
        space.prepare()
        val peer = LinuxSpace(context, 35)
        peer.prepare()
        val devices = SpaceDevices.get(context)
        try {
            GuestAccelerometer(context, peer).use { peerEndpoint ->
                Client(space, endpoint).use { denied ->
                    verify(denied.read() == "ERR ACCESS_DENIED", "未授权的 Linux 客体收到数据")
                    devices.authorizeAccelerometer(peer)
                    consent.set(true)
                    verifySamples(space, endpoint, consent, peer, peerEndpoint, devices)
                }
            }
        } finally {
            devices.revokeAccelerometer(peer.id())
        }
    }

    private fun verifySamples(space: LinuxSpace, endpoint: GuestAccelerometer, consent: Consent,
                              peer: LinuxSpace, peerEndpoint: GuestAccelerometer, devices: SpaceDevices) {
        devices.openAccelerometer(space).use { reference ->
            Client(space, endpoint).use { guest ->
                Client(peer, peerEndpoint).use { other ->
                    val first = guest.sample(0)
                    val peerBefore = other.sample(0)
                    var last = first
                    var matched = 0
                    var gravity = 0.0
                    repeat(20) {
                        last = guest.sample(last.ns)
                        val host = reference.latest().orElseThrow()
                        if (host.timestampNanos() == last.ns) {
                            verify(host.x() == last.x && host.y() == last.y && host.z() == last.z,
                                "Linux 三轴与同时间戳的 Android 传感器值不同")
                            matched++
                        }
                        gravity += last.magnitude()
                        verify(abs(SystemClock.elapsedRealtimeNanos() - last.ns) < 2_000_000_000L,
                            "时间戳与 Android 单调时钟偏差过大")
                    }
                    val hz = 20e9 / (last.ns - first.ns)
                    verify(matched > 0 && gravity / 20 > 7 && gravity / 20 < 13,
                        "未核对到同帧三轴或静止重力不在 m/s² 预期范围")
                    Thread.sleep(1100)
                    val delayed = guest.sample(last.ns)
                    verify(delayed.skipped > 0, "慢速客户端未收到跳过样本计数")
                    consent.set(false)
                    verify(guest.read() == "ERR REVOKED", "旧客体订阅撤权后仍可读取")
                    verify(guest.readEnd(), "撤权后旧客体连接未结束")
                    Client(space, endpoint).use {
                        verify(it.read() == "ERR ACCESS_DENIED", "撤权后仍可建立订阅")
                    }
                    val peerAfter = other.sample(peerBefore.ns)
                    consent.set(true)
                    Client(space, endpoint).use { resumed ->
                        val again = resumed.sample(last.ns)
                        reference.close()
                        resumed.kill()
                        awaitRelease(devices, space)
                        Client(space, endpoint).use { reopened ->
                            reopened.sample(again.ns)
                            reopened.finish()
                            awaitRelease(devices, space)
                        }
                        other.sample(peerAfter.ns)
                        Log.i(TAG, "PASS ${space.id()} xyz=${last.x},${last.y},${last.z}" +
                            " gravity=${gravity / 20}m/s² hz=$hz firstNs=${first.ns}" +
                            " restoredNs=${again.ns} axisMatches=$matched" +
                            " revoked=true reauthorized=true peerContinuous=true killedReclaimed=true normalReclaimed=true" +
                            " slowReaderSkipped=${delayed.skipped}")
                    }
                }
            }
        }
    }

    private fun verify(condition: Boolean, failure: String) {
        if (!condition) throw IOException(failure)
    }

    private fun awaitRelease(devices: SpaceDevices, space: LinuxSpace) {
        val deadline = SystemClock.elapsedRealtime() + 3000
        do {
            if (devices.discover(space).any {
                    it.kind() == SpaceDevices.Kind.ACCELEROMETER && it.access() == SpaceDevices.Access.AVAILABLE
                }) return
            Thread.sleep(20)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw IOException("客体退出后传感器租约未释放")
    }

    private class Client(space: LinuxSpace, endpoint: GuestAccelerometer) : AutoCloseable {
        private val process = space.startCommand(
            listOf("/bin/bash", "-c", "echo \$\$; exec /tmp/ng-accelerometer-qa"),
            mapOf(GuestAccelerometer.ENVIRONMENT to endpoint.address()),
        )
        private val output = process.output().bufferedReader(Charsets.US_ASCII)
        private val pid: Int
        private var sequence = 0L

        init {
            try {
                pid = output.readLine().toInt()
                if (pid <= 0) throw IOException("无效客体进程号")
            } catch (failure: Exception) {
                process.close()
                throw IOException("无法读取客体进程号", failure)
            }
        }

        fun kill() {
            Os.kill(pid, OsConstants.SIGKILL)
            verify(process.await().kind() == GuestExecution.Kind.SIGNALED, "客体异常退出状态错误")
        }

        fun finish() {
            process.input().close()
            verify(process.await().succeeded(), "客体正常退出状态错误")
        }

        fun read(): String? {
            process.input().write('S'.code)
            process.input().flush()
            return output.readLine()
        }

        fun readEnd() = output.readLine() == null

        fun sample(after: Long): Sample {
            val until = SystemClock.elapsedRealtime() + 3000
            do {
                val line = read()
                if (line != "WAIT") {
                    if (line == null || !line.startsWith("SAMPLE ")) throw IOException("客体订阅返回 $line")
                    val fields = line.split(' ')
                    verify(fields.size == 7, "加速度计响应缺少序号或跳过计数")
                    val sample = Sample(fields[1].toLong(), fields[2].toFloat(), fields[3].toFloat(),
                        fields[4].toFloat(), fields[5].toLong(), fields[6].toLong())
                    verify(sample.sequence > sequence && sample.skipped == sample.sequence - sequence - 1,
                        "客体订阅序号或跳过计数不一致")
                    sequence = sample.sequence
                    if (sample.ns > after) return sample
                }
                Thread.sleep(10)
            } while (SystemClock.elapsedRealtime() < until)
            throw IOException("客体没有收到新加速度计样本")
        }

        override fun close() = process.close()
    }
}
