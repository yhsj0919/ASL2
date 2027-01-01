package dev.asl.ng

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

internal const val repository = "https://github.com/yhsj0919/ASL2"
private const val maxManifestBytes = 64 * 1024
private val versionPattern = Regex("""(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2}""")
private val digestPattern = Regex("[0-9a-f]{64}")

internal sealed interface UpdateCheck {
    data object Checking : UpdateCheck
    data class Current(val notes: String = "") : UpdateCheck
    data object Unavailable : UpdateCheck
    data class Available(val tag: String, val apk: UpdateApk?, val notes: String) : UpdateCheck
}

internal data class UpdateApk(val url: String, val sha256: String, val size: Long)

private fun compareVersion(version: String, installed: String): Int? {
    if (!versionPattern.matches(version) || !versionPattern.matches(installed)) return null
    val remote = version.split('.').map { it.toIntOrNull() ?: return null }
    val local = installed.split('.').map { it.toIntOrNull() ?: return null }
    for (i in remote.indices) if (remote[i] != local[i]) return remote[i].compareTo(local[i])
    return 0
}

private fun JSONObject.integer(key: String): Long? = when (val n = opt(key)) {
    is Int -> n.toLong()
    is Long -> n
    else -> null
}

internal fun parseUpdateManifest(
    bytes: ByteArray, tag: String, installed: String, installedCode: Long,
): UpdateCheck {
    if (bytes.size > maxManifestBytes) return UpdateCheck.Unavailable
    val manifest = try {
        JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
    } catch (_: JSONException) {
        return UpdateCheck.Unavailable
    } catch (_: java.nio.charset.CharacterCodingException) {
        return UpdateCheck.Unavailable
    }
    val version = manifest.opt("versionName") as? String ?: return UpdateCheck.Unavailable
    val order = compareVersion(version, installed) ?: return UpdateCheck.Unavailable
    val code = manifest.integer("versionCode") ?: return UpdateCheck.Unavailable
    val size = manifest.integer("size") ?: return UpdateCheck.Unavailable
    val digest = manifest.opt("sha256") as? String ?: return UpdateCheck.Unavailable
    val name = "ASL2-$version-arm64.apk"
    // 只接受同一正式标签下的固定文件名。不能由清单指定下载站，也不能交叉使用两版的摘要。
    if (manifest.integer("schema") != 1L || manifest.opt("packageName") != "dev.asl2" ||
        tag != "v$version" || manifest.opt("apk") != name || !digestPattern.matches(digest) ||
        size <= 0 || code !in 1..Int.MAX_VALUE.toLong() || code.compareTo(installedCode) != order
    ) return UpdateCheck.Unavailable
    val notes = (manifest.opt("notes") as? String).orEmpty().trim()
    return when {
        order > 0 -> UpdateCheck.Available(tag, UpdateApk("$repository/releases/download/$tag/$name", digest, size), notes)
        order == 0 -> UpdateCheck.Current(notes)
        else -> UpdateCheck.Current()
    }
}

private fun connection(url: URL, installed: String) = (url.openConnection() as HttpURLConnection).apply {
    instanceFollowRedirects = false
    useCaches = false
    connectTimeout = 6000
    readTimeout = 6000
    setRequestProperty("User-Agent", "ASL2/$installed")
}

// 共用出口实测匿名 API 返回 403 时，公开发行页和附件仍可访问。先锁定最新正式标签，
// 再取该标签的清单。两次请求之间即使发了新版，也不会把旧摘要用于新 APK。
private fun latestTag(installed: String): String? {
    val page = connection(URL("$repository/releases/latest"), installed)
    try {
        page.requestMethod = "HEAD"
        if (page.responseCode !in 300..399) return null
        val target = page.getHeaderField("Location") ?: return null
        val prefix = "$repository/releases/tag/v"
        if (!target.startsWith(prefix)) return null
        val version = target.removePrefix(prefix)
        return if (versionPattern.matches(version)) "v$version" else null
    } finally {
        page.disconnect()
    }
}

private fun readManifest(tag: String, installed: String): ByteArray? {
    var url = URL("$repository/releases/download/$tag/ASL2-update.json")
    repeat(3) {
        val request = connection(url, installed)
        try {
            when (request.responseCode) {
                200 -> {
                    if (request.contentLengthLong > maxManifestBytes) return null
                    return request.inputStream.use { it.readNBytes(maxManifestBytes + 1) }
                }
                301, 302, 303, 307, 308 -> {
                    val next = URL(url, request.getHeaderField("Location") ?: return null)
                    if (next.protocol != "https" || next.host != "release-assets.githubusercontent.com" ||
                        next.userInfo != null || (next.port != -1 && next.port != 443)
                    ) return null
                    url = next
                }
                else -> return null
            }
        } finally {
            request.disconnect()
        }
    }
    return null
}

internal fun checkForAslUpdate(installed: String, installedCode: Long): UpdateCheck {
    val tag = try { latestTag(installed) } catch (_: IOException) { null } ?: return UpdateCheck.Unavailable
    val order = compareVersion(tag.drop(1), installed) ?: return UpdateCheck.Unavailable
    if (order < 0) return UpdateCheck.Current()
    val bytes = try { readManifest(tag, installed) } catch (_: IOException) { null }
    val result = bytes?.let { parseUpdateManifest(it, tag, installed, installedCode) }
    if (result != null && result != UpdateCheck.Unavailable) return result
    // 老版本只有发行页。缺清单或校验失败时仍可查看版本，不提供未校验的安装入口。
    return if (order > 0) UpdateCheck.Available(tag, null, "") else UpdateCheck.Current()
}

internal fun verifyUpdate(input: InputStream, apk: UpdateApk): Boolean {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var remaining = apk.size
    while (true) {
        val count = input.read(buffer)
        if (count == -1) break
        remaining -= count
        if (remaining < 0) return false
        digest.update(buffer, 0, count)
    }
    return remaining == 0L && digest.digest().joinToString("") { "%02x".format(it) } == apk.sha256
}
