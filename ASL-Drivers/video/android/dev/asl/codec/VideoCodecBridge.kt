package dev.asl.codec

import android.content.Context
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** The archived JNI server owns a single listener per Android process. */
internal class VideoCodecBridge private constructor(
    private val socket: File,
    private val decoder: File?,
    private val libraries: File,
    val environment: Map<String, String>
) : Closeable {
    override fun close() = synchronized(Companion) {
        if (active === this) {
            try {
                if (decoder != null) nativeStopDecoder()
                nativeStop()
            } finally {
                active = null
                decoder?.let(::cleanDecoder)
                socket.delete()
                clean(libraries)
            }
        }
    }

    companion object {
        private var active: VideoCodecBridge? = null
        private val files = listOf("libva.so.2", "libva-drm.so.2", "libva-wayland.so.2",
            "asl_drv_video.so", "libng-devices.so.1")
        private val fallback = listOf("libavcodec.so.62", "libavutil.so.60", "libswresample.so.6")

        // A loader searches for each SONAME separately. Appending a newer
        // subset would still shadow an older complete distribution build.
        private fun hasGuestCodec(guestDirectory: (String) -> File): Boolean {
            for (dir in listOf("/usr/lib/aarch64-linux-gnu", "/usr/lib64", "/usr/lib",
                    "/usr/local/lib/aarch64-linux-gnu", "/usr/local/lib")) {
                val root = guestDirectory(dir).toPath()
                if (!Files.isDirectory(root, NOFOLLOW_LINKS)) continue
                for (abi in 63 downTo 53) {
                    // The SONAME may be a normal link or a managed inode.
                    if (Files.exists(root.resolve("libavcodec.so.$abi"), NOFOLLOW_LINKS)) return true
                }
            }
            return false
        }

        @JvmStatic private external fun nativeStart(path: String): Boolean
        @JvmStatic private external fun nativeStop()
        @JvmStatic private external fun nativeStartDecoder(path: String): Boolean
        @JvmStatic private external fun nativeStopDecoder()

        private fun cleanDecoder(socket: File) {
            val parent = socket.parentFile ?: return
            if (Files.isSymbolicLink(parent.toPath())) return
            socket.delete()
            parent.delete()
        }

        private fun clean(dir: File) {
            if (!Files.isSymbolicLink(dir.toPath())) {
                val extra = File(dir, "fallback")
                if (!Files.isSymbolicLink(extra.toPath())) fallback.forEach { File(extra, it).delete() }
                extra.delete()
                (files + fallback).forEach { File(dir, it).delete() }
            }
            dir.delete()
        }

        @Synchronized
        fun open(context: Context, session: File, guestDirectory: (String) -> File,
                 useM2m: Boolean = false): VideoCodecBridge {
            if (active != null) throw IOException("视频设备正由其他会话使用")
            if (!HostVideoCodecs.supportsAvcDecode()) throw IOException("未发现 AVC 硬件解码器")
            System.loadLibrary("aslcodec")
            val socket = File(session, "va.sock")
            val libraries = Files.createTempDirectory(session.toPath(), "va-").toFile()
            var endpoint: File? = null
            var started = false
            try {
                val extra = if (useM2m || hasGuestCodec(guestDirectory)) emptyList() else {
                    Files.createDirectory(libraries.toPath().resolve("fallback"))
                    fallback.map { "fallback/$it" }
                }
                for (name in files + extra) {
                    context.assets.open("ng-video/$name").use { input ->
                        Files.copy(input, File(libraries, name).toPath())
                    }
                }
                val environment = HostVideoCodecs.vaProfileEnvironment() + mapOf(
                    "DD_VENC_SOCKET" to socket.path,
                    "LIBVA_DRIVER_NAME" to "asl",
                    "LIBVA_DRIVERS_PATH" to libraries.path,
                    "ASL_VA_LIBRARIES" to libraries.path,
                    "ASL_VA_SESSION" to "1",
                    "ASL_VA_DECODE_FENCES" to "1",
                    "LD_LIBRARY_PATH" to libraries.path,
                )
                if (!nativeStart(socket.path)) throw IOException("视频桥未能启动")
                started = true
                // A decoder lease never includes camera capture or generic device access.
                val dir = File(session, "v4l2")
                if (dir.mkdir()) {
                    val device = File(dir, "video-ng-dec")
                    if (nativeStartDecoder(device.path)) endpoint = device else cleanDecoder(device)
                }
                // The standard distribution V4L2 decoder returns CPU planes.
                // Only the client requesting an M2M queue needs the DRM PRIME
                // codec trio. Keep it private to this lease, away from normal
                // VA-API, desktop, terminal and unrelated FFmpeg processes.
                if (useM2m && endpoint != null) {
                    for (name in fallback) {
                        context.assets.open("ng-video/fallback/$name").use { input ->
                            Files.copy(input, File(libraries, name).toPath())
                        }
                    }
                }
                val env = if (endpoint != null) environment + ("NG_VIDEO_QUEUE" to "1") else environment
                val bridge = VideoCodecBridge(socket, endpoint, libraries, env)
                active = bridge
                return bridge
            } finally {
                if (active == null) {
                    endpoint?.let { nativeStopDecoder(); cleanDecoder(it) }
                    if (started) nativeStop()
                    socket.delete()
                    clean(libraries)
                }
            }
        }
    }
}
