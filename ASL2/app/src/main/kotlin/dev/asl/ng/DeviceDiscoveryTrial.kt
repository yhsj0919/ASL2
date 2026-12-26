package dev.asl.ng

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceDevices
import dev.asl.ng.runtime.SpaceDevices.Access
import dev.asl.ng.runtime.SpaceDevices.Access.*
import java.io.IOException

internal object DeviceDiscoveryTrial {
    @JvmStatic
    @Throws(IOException::class)
    fun run(context: Context, first: LinuxSpace) {
        val devices = SpaceDevices.get(context)
        val second = LinuxSpace(context, 35)
        expect(devices, LinuxSpace(context, Int.MAX_VALUE), UNAVAILABLE, UNAVAILABLE)
        expect(devices, first, UNAUTHORIZED, UNAUTHORIZED)
        expect(devices, second, UNAUTHORIZED, UNAUTHORIZED)
        val inventory = devices.discover(first)
        if (inventory.any { it.devices().isEmpty() || it.format().isBlank() })
            throw IOException("设备清单或能力字段为空")
        try {
            devices.authorizeAccelerometer(first)
            devices.authorizeMicrophone(first)
            expect(devices, first, AVAILABLE, AVAILABLE)
            expect(devices, second, UNAUTHORIZED, UNAUTHORIZED)
            devices.authorizeMicrophone(second)
            devices.openMicrophone(first, ::record).use {
                devices.openAccelerometer(first).use {
                    expect(devices, first, IN_USE, IN_USE)
                    expect(devices, second, BUSY, UNAUTHORIZED)
                    devices.revokeAccelerometer(first.id())
                    expect(devices, first, IN_USE, UNAUTHORIZED)
                    expect(devices, second, BUSY, UNAUTHORIZED)
                }
            }
            expect(devices, first, AVAILABLE, UNAUTHORIZED)
            expect(devices, second, AVAILABLE, UNAUTHORIZED)
            Log.i("NGDeviceQA", "PASS ${first.id()} peer=${second.id()} inventory=$inventory" +
                " unavailable=uninstalled unauthorized=isolated busy=verified release=available")
        } finally {
            devices.revokeMicrophone(first.id())
            devices.revokeMicrophone(second.id())
            devices.revokeAccelerometer(first.id())
        }
    }

    @SuppressLint("MissingPermission")
    private fun record(): SpaceDevices.MicrophoneStream {
        val channel = AudioFormat.CHANNEL_IN_MONO
        val format = AudioFormat.ENCODING_PCM_16BIT
        val size = AudioRecord.getMinBufferSize(48000, channel, format)
        if (size <= 0) throw IOException("录音格式不可用")
        val record = AudioRecord(MediaRecorder.AudioSource.MIC, 48000, channel, format, size)
        try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IOException("录音未启动")
        } catch (failure: Exception) {
            record.release()
            throw failure
        }
        return object : SpaceDevices.MicrophoneStream {
            override fun deliveredFrames() = 0L
            override fun close() { try { record.stop() } finally { record.release() } }
        }
    }

    private fun expect(devices: SpaceDevices, space: LinuxSpace, microphone: Access, acceleration: Access) {
        for (entry in devices.discover(space)) {
            val expected = if (entry.kind() == SpaceDevices.Kind.MICROPHONE) microphone else acceleration
            if (entry.access() != expected)
                throw IOException("${space.id()} ${entry.kind()} expected=$expected actual=${entry.access()}")
        }
    }
}
