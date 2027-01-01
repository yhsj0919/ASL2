package dev.asl.ng

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.MediaCodec
import android.os.Bundle
import android.util.Log
import dev.asl.codec.HostVideoCodecs
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.util.HexFormat

/** 只复用本验收包登记的临时 Ubuntu。固定 H.264 原片，禁止外部传入路径、网址、命令或空间号。 */
class VideoTrialActivity : Activity() {
    @Suppress("DEPRECATION")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (state != null || packageName != "dev.asl.ng.acceptance" ||
            packageManager.getActivityInfo(componentName, 0).permission != Manifest.permission.DUMP) return finish()
        val test = intent.getStringExtra("test") ?: "bridge"
        if (test !in setOf("bridge", "v4l2", "chrome", "pressure", "retire", "fixed", "aligned")) return finish()
        Thread({
            try {
                val request = prepare(test)
                runOnUiThread { startActivity(request); finish() }
            } catch (error: Exception) {
                Log.e("NGVideoQA", "FAIL $test", error)
                runOnUiThread { finish() }
            }
        }, "ng-video-qa").start()
    }

    private fun prepare(test: String): Intent {
        val prefs = getSharedPreferences("productivity-qa", MODE_PRIVATE)
        val number = prefs.getInt("space", 0)
        check(number in 10000000..99999999)
        val root = filesDir.toPath().resolve("ubuntu-root-$number")
        val owner = root.resolve(".qa-productivity")
        val space = LinuxSpace(this, number)
        check(Files.isDirectory(root, NOFOLLOW_LINKS) && space.isReady &&
            space.guestPath("/").canonicalFile == root.toFile().canonicalFile &&
            Files.isRegularFile(owner, NOFOLLOW_LINKS) && Files.readString(owner) == prefs.getString("token", null))
        val user = checkNotNull(SpaceAccounts(space).selected())
        check(user.name() == "ngdev" && user.uid() > 0L)
        check(FusionWindowRegistry.active(this, withDesktop = true).isEmpty())
        // 桥测试启动普通客体，V4L2 测试需要已有的独立包受监督标记。浏览器自身始终走正常沙箱。
        val scoped = cacheDir.toPath().resolve("qa-scoped-ubuntu-$number")
        if (test == "v4l2") check(Files.isRegularFile(scoped, NOFOLLOW_LINKS))
        else check(Files.notExists(scoped, NOFOLLOW_LINKS))
        val tmp = root.resolve("tmp")
        check(Files.isDirectory(tmp, NOFOLLOW_LINKS) && space.guestPath("/tmp").canonicalFile == tmp.toFile().canonicalFile)
        // 只允许执行 APK 中的固定探针。临时合成的控制样片按内容命名，不覆盖已有文件。
        fun stage(name: String, executable: Boolean = false, media: ByteArray? = null): String {
            check(!executable || media == null)
            val bytes = media ?: assets.open(name).use { it.readBytes() }
            val file = if (executable || media != null) {
                val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
                val id = HexFormat.of().formatHex(hash, 0, 6)
                if (media == null) "$name-$id"
                else "ng-avc-$id.${name.substringAfterLast('.')}"
            } else name
            val target = tmp.resolve(file)
            if (Files.notExists(target, NOFOLLOW_LINKS)) {
                Files.write(target, bytes, CREATE_NEW)
                check(target.toFile().setReadable(true, false))
                if (executable) check(target.toFile().setExecutable(true, false))
            }
            check(Files.isRegularFile(target, NOFOLLOW_LINKS) && Files.size(target) == bytes.size.toLong() &&
                Files.readAllBytes(target).contentEquals(bytes))
            return "/tmp/$file"
        }
        val candidates = HostVideoCodecs.components.filter { !it.encoder && it.mime == "video/avc" }.map { it.name }
        val args = if (test == "chrome" || test == "aligned") {
            check(space.hasExecutable("/usr/bin/google-chrome-stable"))
            val page = if (test == "aligned") {
                // 1080p 的 VA 与 VENUS 目标均分配 1088 行。单独对照布局相同、
                // 文件仍可能不同的情况，避免误把 720p 的色度偏移当作唯一障碍。
                for (component in candidates) {
                    val decoder = MediaCodec.createByCodecName(component)
                    try {
                        val params = decoder.supportedVendorParameters.sorted()
                        Log.i("NGVideoQA", "decoder=$component vendorParameters=${params.size}")
                        params.chunked(12).forEach { Log.i("NGVideoQA", "vendor $component $it") }
                    } finally {
                        decoder.release()
                    }
                }
                val movie = stage("ng-avc.mp4", media = makeAvcControl(cacheDir))
                val template = assets.open("ng-avc.html").bufferedReader().use { it.readText() }
                check("ng-avc.mp4" in template)
                val html = template.replace("ng-avc.mp4", movie.substringAfterLast('/'))
                stage("ng-avc.html", media = html.toByteArray()).also {
                    Log.i("NGVideoQA", "control page=$it movie=$movie")
                }
            } else {
                stage("ng-avc.mp4")
                stage("ng-avc.html")
            }
            arrayOf("/usr/bin/google-chrome-stable", "--enable-logging=stderr", "file://$page")
        } else {
            // 用同一份码流对照固定目标、逐帧借用、队列压力和带未归还帧关闭。
            val client = if (test == "v4l2") "ng-avc-probe" else "ng-avc-bridge"
            val base = arrayOf(stage(client, true), stage("ng-avc-packets"))
            when (test) {
                "fixed" -> base
                "pressure", "retire" -> base + test
                else -> base + "auto"
            }
        }
        // 候选硬件名仅用于核对。真正的解码器名与交付帧数分别看 MediaCodec 和客体回读日志。
        Log.i("NGVideoQA", "START $test ubuntu-$number hardwareCandidates=$candidates")
        return Intent(this, FusionActivity::class.java)
            .putExtra("space", number).putExtra("accountUid", user.uid())
            .putExtra("args", args).putExtra("title", "H.264 验收")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
