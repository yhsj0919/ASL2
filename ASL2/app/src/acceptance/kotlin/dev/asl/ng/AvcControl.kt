package dev.asl.ng

import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.nio.file.Files

private const val WIDTH = 1920
private const val HEIGHT = 1080
private const val FPS = 30
private const val FRAMES = 270
private const val MAX_BYTES = 16 * 1024 * 1024

// 1080p 在 VA 和本次高通实测中均以 1088 行存放 Y 平面。用同布局对照
// 720p 的不同 UV 偏移，是否直传仍由解码时的缓冲身份及写回统计判定。
internal fun makeAvcControl(cacheDir: File): ByteArray {
    val mime = MediaFormat.MIMETYPE_VIDEO_AVC
    val color = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
    val encoder = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull {
        it.isEncoder && it.isHardwareAccelerated && !it.isAlias && mime in it.supportedTypes &&
            it.getCapabilitiesForType(mime).let { caps ->
                color in caps.colorFormats &&
                    caps.videoCapabilities?.areSizeAndRateSupported(WIDTH, HEIGHT, FPS.toDouble()) == true
            }
    } ?: error("No hardware AVC encoder for ${WIDTH}x$HEIGHT@$FPS")
    val format = MediaFormat.createVideoFormat(mime, WIDTH, HEIGHT).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, color)
        setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
        setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
    }
    val tmp = File.createTempFile("ng-avc-control-", ".mp4", cacheDir)
    val start = SystemClock.elapsedRealtime()
    try {
        val codec = MediaCodec.createByCodecName(encoder.name)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            Log.i("NGVideoQA", "AVC control encoder=${codec.name} ${WIDTH}x$HEIGHT@$FPS frames=$FRAMES")
            val muxer = MediaMuxer(tmp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                encodeControl(codec, muxer, start + 60_000L)
                muxer.stop()
            } finally {
                muxer.release()
            }
            codec.stop()
        } finally {
            codec.release()
        }
        check(tmp.length() in 1L..MAX_BYTES.toLong())
        return tmp.readBytes().also {
            Log.i("NGVideoQA", "AVC control EOS frames=$FRAMES bytes=${it.size} ms=${SystemClock.elapsedRealtime() - start}")
        }
    } finally {
        Files.deleteIfExists(tmp.toPath())
    }
}

private fun encodeControl(codec: MediaCodec, muxer: MediaMuxer, deadline: Long) {
    val info = MediaCodec.BufferInfo()
    var track = -1
    var input = 0
    var output = 0
    var bytes = 0L
    var lastPts = -1L
    var eos = false
    while (true) {
        check(SystemClock.elapsedRealtime() < deadline && !Thread.currentThread().isInterrupted) {
            "AVC control timeout or interrupt input=$input output=$output eos=$eos"
        }
        if (!eos) {
            val slot = codec.dequeueInputBuffer(2_000)
            if (slot >= 0) {
                val pts = input * 1_000_000L / FPS
                if (input == FRAMES) {
                    codec.queueInputBuffer(slot, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    eos = true
                } else {
                    // getInputImage 会让此前的 ByteBuffer 失效。只保留包含补齐行的容量。
                    val size = checkNotNull(codec.getInputBuffer(slot)).capacity()
                    check(size in WIDTH * HEIGHT * 3 / 2..MAX_BYTES)
                    checkNotNull(codec.getInputImage(slot)).use { drawControl(it, input) }
                    codec.queueInputBuffer(slot, 0, size, pts, 0)
                    input++
                }
            }
        }
        val slot = codec.dequeueOutputBuffer(info, 2_000)
        if (slot == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            check(track < 0)
            track = muxer.addTrack(codec.outputFormat)
            muxer.start()
        } else if (slot >= 0) {
            try {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val data = checkNotNull(codec.getOutputBuffer(slot))
                    check(track >= 0 && info.offset >= 0 && info.size <= data.limit() - info.offset)
                    check(info.presentationTimeUs > lastPts && output < FRAMES)
                    lastPts = info.presentationTimeUs
                    bytes += info.size
                    check(bytes <= MAX_BYTES)
                    muxer.writeSampleData(track, data, info)
                    output++
                }
            } finally {
                codec.releaseOutputBuffer(slot, false)
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                check(eos && output == FRAMES) { "AVC control early EOS input=$input output=$output" }
                return
            }
        }
    }
}

private fun drawControl(image: Image, frame: Int) {
    check(image.format == ImageFormat.YUV_420_888 && image.width >= WIDTH && image.height >= HEIGHT)
    val planes = image.planes
    check(planes.size == 3)
    val x = frame * (WIDTH - 144) / (FRAMES - 1)
    for ((index, plane) in planes.withIndex()) {
        val luma = index == 0
        val step = plane.pixelStride
        check(step == 1 || (!luma && step == 2))
        val rows = if (luma) HEIGHT else HEIGHT / 2
        val span = if (luma) WIDTH else (WIDTH / 2 - 1) * step + 1
        val buffer = plane.buffer
        val base = buffer.position()
        check(plane.rowStride >= span && (rows - 1L) * plane.rowStride + span <= buffer.remaining())
        // U/V 两个视图可能交错重叠。同一横带的两个分量取同值，按行写入可见区域，
        // 不假定 NV12、NV21 或平面排列，也不越过末行的最后一个有效样本。
        val bands = Array(6) { band ->
            ByteArray(span) { (if (luma) 60 + band * 22 else 90 + band * 15).toByte() }
        }
        val square = if (luma) bands.map { it.copyOf().apply { fill(235.toByte(), x, x + 144) } } else null
        for (y in 0 until rows) {
            buffer.position(base + y * plane.rowStride)
            val band = y * bands.size / rows
            buffer.put(if (square != null && y in 468 until 612) square[band] else bands[band])
        }
    }
}
