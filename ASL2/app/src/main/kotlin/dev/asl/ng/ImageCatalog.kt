package dev.asl.ng

import android.content.Context
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

internal data class TrialImage(val name: String, val repo: String, val tag: String,
    val bytes: Long, val extra: Boolean, val online: Boolean = false) {
    val installId get() = when ("$repo:$tag") {
        "library/ubuntu:24.04" -> "ubuntu24"
        "library/debian:12-slim" -> "debian12"
        "archlinuxarm:Rolling" -> "arch"
        "opensuse/tumbleweed:latest" -> "suse"
        "kalilinux/kali-rolling:latest" -> "kali"
        "library/alpine:3.25" -> "alpine"
        "library/almalinux:9" -> "almalinux"
        "library/rockylinux:9" -> "rockylinux"
        "voidlinux:glibc" -> "void"
        "chimera:20261103" -> "chimera"
        "gentoo:20261227" -> "gentoo"
        "openwrt:24.10.5" -> "openwrt"
        else -> null
    }
    val source get() = when (repo) {
        "archlinuxarm" -> "Arch Linux ARM · aarch64-latest.tar.gz"
        "voidlinux" -> "Void Linux · aarch64 ROOTFS · glibc"
        "nixos" -> "Linux Containers · ARM64 SquashFS · 暂不支持导入"
        else -> "docker.io/$repo:$tag"
    }
}

internal object ImageCatalog {
    private const val arch = "https://de3.mirror.archlinuxarm.org/os/"
    private const val accept = "application/vnd.oci.image.index.v1+json, application/vnd.docker.distribution.manifest.list.v2+json, application/vnd.oci.image.manifest.v1+json, application/vnd.docker.distribution.manifest.v2+json"

    private fun read(url: String): String {
        val c = URL(url).openConnection() as HttpsURLConnection
        try {
            c.connectTimeout = 4500
            c.readTimeout = 6000
            c.instanceFollowRedirects = false
            if ("/manifests/" in url) c.setRequestProperty("Accept", accept)
            require(c.responseCode == 200)
            val bytes = c.inputStream.use { it.readNBytes(524289) }
            require(bytes.size <= 524288)
            return bytes.decodeToString()
        } finally { c.disconnect() }
    }

    private fun parse(text: String): List<TrialImage> {
        val array = JSONArray(text)
        require(array.length() in 1..40)
        return List(array.length()) {
            val row = array.getJSONObject(it)
            TrialImage(row.getString("name"), row.getString("repo"), row.getString("tag"),
                row.getLong("bytes"), row.optBoolean("extra")).also { image ->
                require(image.name.length in 1..48 && image.bytes > 0)
                require(image.repo.matches(Regex("[a-z0-9_-]+(/[a-z0-9_-]+)?")))
                require(image.tag.matches(Regex("[A-Za-z0-9_.-]{1,80}")))
            }
        }
    }

    fun bundled(context: Context) = context.assets.open("image-catalog.json").bufferedReader().use { parse(it.readText()) }

    private fun size(image: TrialImage): Long {
        if (image.repo == "archlinuxarm" || image.repo == "voidlinux") {
            val void = image.repo == "voidlinux"
            val file = if (void) """void-aarch64-ROOTFS-\d+\.tar\.xz""" else """ArchLinuxARM-aarch64-latest\.tar\.gz"""
            val listing = read(if (void) "https://repo-default.voidlinux.org/live/current/" else arch)
            val match = Regex("""$file</a>[^\n]*?\s(\d+)\s*(?:\n|$)""")
                .find(listing) ?: error("没有 ARM64 归档")
            return match.groupValues[1].toLong()
        }
        val root = "https://mirror.gcr.io/v2/${image.repo}/manifests/"
        val index = JSONObject(read(root + image.tag)).getJSONArray("manifests")
        val digest = (0 until index.length()).map { index.getJSONObject(it) }.first {
            val platform = it.optJSONObject("platform")
            platform?.optString("os") == "linux" && platform.optString("architecture") == "arm64"
        }.getString("digest")
        require(digest.matches(Regex("sha256:[a-f0-9]{64}")))
        val layers = JSONObject(read(root + digest)).getJSONArray("layers")
        return (0 until layers.length()).sumOf { layers.getJSONObject(it).getLong("size") }
    }

    suspend fun refresh(url: String, fallback: List<TrialImage>): List<TrialImage> = withContext(Dispatchers.IO) {
        if (url.startsWith("https://")) {
            val remote = runCatching { parse(read(url)) }.getOrNull()
            if (remote != null) return@withContext remote.map { it.copy(online = true) }
        }
        fallback.map { image ->
            if (image.installId != null || image.repo == "nixos") return@map CompletableDeferred(image)
            async {
                runCatching { image.copy(bytes = size(image).also { require(it > 0) }, online = true) }
                    .getOrDefault(image)
            }
        }.awaitAll()
    }
}
