package dev.asl.ng

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.LinuxSpace
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.math.abs

internal object MicrophoneTrial {
    private const val TAG = "NGMicQA"
    private val format = listOf("--raw", "--format=s16le", "--rate=48000", "--channels=1")

    @JvmStatic
    @Throws(Exception::class)
    fun run(context: Context, space: LinuxSpace, session: SpaceAudio, server: String) {
        val peerNumber = if (space.id().distribution() == "ubuntu" && space.id().number() == 36) 35 else 36
        val peer = LinuxSpace(context, peerNumber)
        peer.prepare()
        val temp = Files.createTempFile(space.guestPath("/tmp").toPath(), "ng-mic-qa-", ".pcm")
        val guestFile = "/tmp/${temp.fileName}"
        val env = mapOf("PULSE_SERVER" to server, "LC_ALL" to "C")
        try {
            SpaceAudio(context, peer, false).use { peerAudio ->
                peer.startCommand(listOf("/usr/bin/bash", "-c",
                    """echo ${'$'}${'$'}; while IFS= read -r line; do printf '%s\n' "${'$'}line"; done"""), emptyMap()).use { heartbeat ->
                    client(context, space, env, "--record", "--device=asl_microphone", guestFile).use { record ->
                        Thread({
                            try { record.output().bufferedReader().useLines { lines -> lines.forEach { Log.i(TAG, "recorder: $it") } } }
                            catch (_: IOException) { /* The recorder may close its diagnostic pipe. */ }
                        }, "ng-mic-recorder-log").start()
                        val reply = heartbeat.output().bufferedReader()
                        val peerPid = reply.readLine()
                        verify(peerPid?.matches(Regex("[1-9][0-9]*")) == true, "旁路会话未就绪")
                        until("Linux 未收到第一段录音") { Files.size(temp) >= 96_000 }
                        val peerServer = peerAudio.start()
                        verify(server != peerServer && !peerAudio.status().authorized, "旁路空间继承了音频端点或授权")
                        verify(session.captureDescriptors() == 1 && peerAudio.captureDescriptors() == 0, "PCM 写入 FD 归属错误")
                        SpaceAudio(context, space, false).use { second ->
                            verify(server == second.start() && second.status().authorized, "同空间窗口未复用音频端点和授权")
                        }
                        val initial = session.status()
                        verify(initial.authorized && initial.serial > 0, "没有打开麦克风租约")
                        session.revoke()
                        val revoked = session.status()
                        val stoppedFrames = revoked.stoppedFrames
                        verify(!revoked.authorized && revoked.frames == 0L && stoppedFrames >= initial.frames, "撤权后采集仍然活动")
                        verify(session.captureDescriptors() == 0 && File(server.substring(5)).exists(),
                            "撤权后 PCM FD 泄漏或播放端点丢失")
                        Thread.sleep(400)
                        val drained = Files.size(temp)
                        Thread.sleep(500)
                        verify(stoppedFrames == session.status().stoppedFrames && drained == Files.size(temp), "撤权后仍有新音频进入客体")
                        session.authorize()
                        until("再授权后 Linux 未收到新录音") { Files.size(temp) >= drained + 96_000 }
                        val replacement = session.status()
                        verify(replacement.serial > initial.serial, "再授权没有创建新租约")
                        val selectedSerial = verifyInputRouting(session, space, replacement)
                        record.stop()
                        verify(record.await().kind() == GuestExecution.Kind.STOPPED, "录音进程停止失败")
                        until("录音进程结束后麦克风仍占用") { session.status().frames == 0L && session.status().authorized }
                        verify(session.captureDescriptors() == 0, "客体停止后 PCM FD 未回收")
                        client(context, space, env, "--record", "--device=asl_microphone", "/dev/null").use { resumed ->
                            until("录音会话结束后新连接无法采集") {
                                session.status().serial > selectedSerial + 1 && session.status().frames > 0
                            }
                            resumed.stop()
                            verify(resumed.await().kind() == GuestExecution.Kind.STOPPED, "新录音进程停止失败")
                            until("重连后的麦克风仍占用") { session.status().frames == 0L && session.status().authorized }
                        }
                        session.revoke()
                        val pcm = Files.readAllBytes(temp)
                        var peak = 0
                        for (index in 0 until pcm.size - 1 step 2) {
                            val sample = ((pcm[index].toInt() and 255) or ((pcm[index + 1].toInt() and 255) shl 8)).toShort()
                            peak = maxOf(peak, abs(sample.toInt()))
                        }
                        verify(peak > 0, "录音没有有效信号")
                        val playbackBefore = session.status().playbackStarts
                        client(context, space, env, "--playback", "--device=ASL", guestFile).use { playback ->
                            playback.input().close()
                            val output = playback.output().readAllBytes().toString(Charsets.UTF_8)
                            verify(playback.await().succeeded(), "Linux 回放失败 · $output")
                        }
                        until("Android AAudio 输出未进入播放状态") { session.status().playbackStarts > playbackBefore }
                        heartbeat.input().write("peer-alive\n".toByteArray())
                        heartbeat.input().flush()
                        verify(reply.readLine() == "peer-alive", "旁路空间会话中断")
                        verify(!peerAudio.status().authorized && peerAudio.status().serial == 0L, "旁路空间的采集状态被改变")
                        peerAudio.close()
                        until("最后一个客户端断开后 socket 未回收") { !File(peerServer.substring(5)).exists() }
                        verify(File(server.substring(5)).exists(), "旁路端点回收影响当前空间")
                        Log.i(TAG, "PASS ${space.id()} rate=48000 channels=1 pcmBytes=${pcm.size}" +
                            " peak=$peak revokedFrames=$stoppedFrames frozenBytes=$drained" +
                            " playback=AAudio resumed=true sharedEndpoint=true peerAudioIsolated=true stopReclaimed=true" +
                            " captureFd=1/0 endpointOwnership=true server=$server peer=$peerPid")
                    }
                }
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun verifyInputRouting(session: SpaceAudio, space: LinuxSpace, previous: SpaceAudio.Status): Long {
        val inputs = session.inputs().getIntArray("ids")
        if (inputs == null || inputs.isEmpty()) throw IOException("未发现输入设备")
        val selected = inputs.firstOrNull { it != previous.routedInput } ?: inputs.first()
        session.selectInput(selected)
        until("切换后未确认所选 Android 输入路由") {
            val state = session.status()
            state.serial > previous.serial && state.frames >= 48_000 && state.routedInput == selected
        }
        val serial = session.status().serial
        session.selectInput(0)
        until("恢复 Android 默认输入后未收到录音") { session.status().serial > serial && session.status().frames >= 48_000 }
        Log.i(TAG, "INPUT ${space.id()} devices=${inputs.contentToString()} initial=${previous.routedInput}" +
            " selected=$selected automatic=${session.status().routedInput}")
        return serial
    }

    private fun client(context: Context, space: LinuxSpace, settings: Map<String, String>,
                       operation: String, device: String, file: String): GuestExecution.Command {
        val ubuntu = space.id().distribution() == "ubuntu"
        val fixture = "/tmp/ng-mic-client"
        val launch = space.launch()
        val program = space.guestPath(if (ubuntu) "/usr/bin/pacat" else "$fixture/pacat").path
        val loader = if (ubuntu) launch.arguments()[1] else space.guestPath("$fixture/ld-linux-aarch64.so.1").path
        val libraries = if (ubuntu) launch.arguments()[4] + ":" + space.guestPath("/usr/lib/aarch64-linux-gnu/pulseaudio").path
            else space.guestPath(fixture).path
        val args = listOf(launch.executable(), loader, "ld-linux-aarch64.so.1", "--library-path",
            libraries, "--argv0", "pacat", program, operation, device) + format + listOf("--latency-msec=30", file)
        val environment = launch.environment().associateTo(linkedMapOf()) {
            it.substringBefore('=') to it.substringAfter('=')
        }
        environment.putAll(settings)
        environment["DDNATV_REAL_EXE"] = program
        environment["DDNATV_BINDS"] = "/proc:/proc|/dev:/dev|/sys:/sys"
        LinuxSpace.mapAudioEndpoint(environment)
        return GuestExecution.start(context, LinuxSpace.Launch(launch.executable(), launch.cwd(),
            args.toTypedArray(), environment.map { (key, value) -> "$key=$value" }.toTypedArray()))
    }

    private fun until(message: String, ready: () -> Boolean) {
        val limit = SystemClock.elapsedRealtime() + 7000
        while (SystemClock.elapsedRealtime() < limit) {
            if (ready()) return
            Thread.sleep(20)
        }
        throw IOException(message)
    }

    private fun verify(value: Boolean, message: String) {
        if (!value) throw IOException(message)
    }
}
