package dev.asl.ng

import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import android.text.format.Formatter
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

private const val repository = "https://github.com/yhsj0919/ASL2"
private val versionPattern = Regex("v?([0-9]+)\\.([0-9]+)\\.([0-9]+)")

internal sealed interface UpdateCheck {
    data object Checking : UpdateCheck
    data class Current(val notes: String = "") : UpdateCheck
    data object Unavailable : UpdateCheck
    data class Available(val tag: String, val apk: UpdateApk?, val notes: String) : UpdateCheck
}

internal data class UpdateApk(val url: String, val sha256: String)

private fun versionParts(version: String): List<Int>? {
    val fields = versionPattern.matchEntire(version)?.groupValues?.drop(1) ?: return null
    return fields.map { it.toIntOrNull() ?: return null }
}

internal fun checkForAslUpdate(installed: String): UpdateCheck {
    val current = versionParts(installed) ?: return UpdateCheck.Unavailable
    val api = checkReleaseApi(installed, current)
    if (api != UpdateCheck.Unavailable) return api
    // 多台设备共用出口时，匿名 API 可能限流。只读取官方跳转中的版本；
    // 没有资产摘要时不拼接 APK 链接，也不允许应用内安装。
    val page = URL("$repository/releases/latest").openConnection() as HttpURLConnection
    return try {
        page.instanceFollowRedirects = false
        page.requestMethod = "HEAD"
        page.connectTimeout = 5000
        page.readTimeout = 5000
        if (page.responseCode !in 300..399) return UpdateCheck.Unavailable
        val location = page.getHeaderField("Location") ?: return UpdateCheck.Unavailable
        val prefix = "$repository/releases/tag/"
        if (!location.startsWith(prefix)) return UpdateCheck.Unavailable
        val tag = location.removePrefix(prefix)
        val latest = versionParts(tag) ?: return UpdateCheck.Unavailable
        val difference = latest.indices.firstOrNull { latest[it] != current[it] }
        if (difference != null && latest[difference] > current[difference])
            UpdateCheck.Available(tag, null, "") else UpdateCheck.Current()
    } catch (_: IOException) {
        UpdateCheck.Unavailable
    } finally {
        page.disconnect()
    }
}

private fun checkReleaseApi(installed: String, current: List<Int>): UpdateCheck {
    val connection = URL("https://api.github.com/repos/yhsj0919/ASL2/releases/latest")
        .openConnection() as HttpURLConnection
    return try {
        connection.connectTimeout = 6000
        connection.readTimeout = 6000
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        connection.setRequestProperty("User-Agent", "ASL2/$installed")
        if (connection.responseCode != 200) return UpdateCheck.Unavailable
        val release = connection.inputStream.bufferedReader().use { JSONObject(it.readText()) }
        if (release.optBoolean("draft") || release.optBoolean("prerelease")) return UpdateCheck.Unavailable
        val tag = release.getString("tag_name")
        val latest = versionParts(tag) ?: return UpdateCheck.Unavailable
        val difference = latest.indices.firstOrNull { latest[it] != current[it] }
        val notes = release.optString("body").trim()
        if (difference == null) return UpdateCheck.Current(notes)
        if (latest[difference] < current[difference]) return UpdateCheck.Current()
        val assets = release.optJSONArray("assets")
        val file = "ASL2-${latest.joinToString(".")}-arm64.apk"
        val expected = "$repository/releases/download/$tag/$file"
        val apk = (0 until (assets?.length() ?: 0)).firstNotNullOfOrNull { index ->
            val asset = assets?.optJSONObject(index) ?: return@firstNotNullOfOrNull null
            val digest = asset.optString("digest")
            if (asset.optString("name") == file && asset.optString("state") == "uploaded" &&
                asset.optString("browser_download_url") == expected &&
                digest.matches(Regex("sha256:[0-9a-fA-F]{64}"))
            ) UpdateApk(expected, digest.substringAfter(':')) else null
        }
        UpdateCheck.Available(tag, apk, notes)
    } catch (_: IOException) {
        UpdateCheck.Unavailable
    } catch (_: JSONException) {
        UpdateCheck.Unavailable
    } finally {
        connection.disconnect()
    }
}

@Composable
internal fun AboutSettings(version: String, update: UpdateCheck, recheck: () -> Unit, modifier: Modifier) {
    val context = LocalContext.current
    fun open(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, "找不到可打开链接的浏览器", Toast.LENGTH_SHORT).show()
        }
    }
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("当前版本 $version")
                Text(when (update) {
                    UpdateCheck.Checking -> "正在检查更新"
                    is UpdateCheck.Current -> "暂无更新"
                    UpdateCheck.Unavailable -> "暂时无法检查更新"
                    is UpdateCheck.Available -> "发现新版本 ${update.tag}"
                })
                Button(onClick = recheck, enabled = update != UpdateCheck.Checking) { Text("检查更新") }
                if (update is UpdateCheck.Available) {
                    if (context.packageName != "dev.asl2") Text("独立测试包仅展示正式版信息。")
                    else if (update.apk == null) Text("暂无可校验的安装包，请查看发行版本。")
                    else update.apk.let { apk ->
                        Text("覆盖安装会结束运行中的会话，请先保存工作。")
                        UpdateDownload(apk)
                        AssociationRow("用浏览器下载", "›") { open(apk.url) }
                    }
                }
            }
        }
        val notes = when (update) {
            is UpdateCheck.Available -> update.notes
            is UpdateCheck.Current -> update.notes
            else -> ""
        }
        if (notes.isNotBlank()) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("更新内容")
                    Text(notes)
                }
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Column {
                val notesTag = (update as? UpdateCheck.Available)?.tag
                AssociationRow("GitHub 版本说明", notesTag ?: "最新正式版") {
                    open(if (notesTag == null) "$repository/releases/latest" else "$repository/releases/tag/$notesTag")
                }
                AssociationRow("GitHub 项目", "›") { open(repository) }
                AssociationRow("发行版本", "›") { open("$repository/releases") }
            }
        }
    }
}

private data class DownloadStatus(val state: Int, val downloaded: Long = 0, val total: Long = 0)

private fun DownloadManager.updateStatus(id: Long): DownloadStatus =
    query(DownloadManager.Query().setFilterById(id)).use { cursor ->
        if (!cursor.moveToFirst()) return@use DownloadStatus(DownloadManager.STATUS_FAILED)
        DownloadStatus(
            cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)),
            cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)),
            cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)),
        )
    }

@Composable
private fun UpdateDownload(apk: UpdateApk) {
    val url = apk.url
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val downloads = remember(context) { context.getSystemService(DownloadManager::class.java) }
    val stored = remember(context) { context.getSharedPreferences("asl-update", Context.MODE_PRIVATE) }
    var id by remember(apk) {
        mutableStateOf(if (stored.getString("digest", null) == apk.sha256) stored.getLong("id", 0) else 0L)
    }
    var status by remember(url) { mutableStateOf<DownloadStatus?>(null) }
    var message by remember(url) { mutableStateOf<String?>(null) }
    var checking by remember(apk) { mutableStateOf(false) }
    val failed = status?.state == DownloadManager.STATUS_FAILED

    LaunchedEffect(id) {
        if (id == 0L) return@LaunchedEffect
        val downloadId = id
        while (true) {
            val result = withContext(Dispatchers.IO) {
                try { downloads.updateStatus(downloadId) }
                catch (_: SecurityException) { DownloadStatus(DownloadManager.STATUS_FAILED) }
            }
            status = result
            if (result.state == DownloadManager.STATUS_SUCCESSFUL ||
                result.state == DownloadManager.STATUS_FAILED
            ) break
            delay(750)
        }
    }

    if (id == 0L || failed) {
        Button(onClick = {
            try {
                val previous = stored.getLong("id", 0)
                if (previous != 0L) downloads.remove(previous)
                val filename = url.substringAfterLast('/')
                val request = DownloadManager.Request(Uri.parse(url))
                    .setTitle(filename)
                    .setMimeType("application/vnd.android.package-archive")
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                    .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, filename)
                val downloadId = downloads.enqueue(request)
                message = null
                status = null
                id = downloadId
                stored.edit().putString("digest", apk.sha256).putLong("id", id).apply()
            } catch (_: IllegalStateException) {
                message = "无法开始下载，请检查可用存储空间"
            } catch (_: SecurityException) {
                message = "系统未允许保存安装包，请前往 GitHub"
            }
        }) { Text(if (failed) "重新下载" else "下载更新") }
    }
    if (failed) Text("下载失败，请重试或前往 GitHub")
    if (id != 0L && !failed && status?.state != DownloadManager.STATUS_SUCCESSFUL) {
        val progress = status
        val downloaded = Formatter.formatShortFileSize(context, progress?.downloaded ?: 0)
        val detail = if (progress != null && progress.total > 0) {
            "$downloaded / ${Formatter.formatShortFileSize(context, progress.total)}"
        } else downloaded
        Text(if (progress?.state == DownloadManager.STATUS_PAUSED) "等待下载 · $detail" else "下载中 · $detail")
    }
    if (status?.state == DownloadManager.STATUS_SUCCESSFUL) {
        Button(enabled = !checking, onClick = {
            scope.launch {
                checking = true
                message = null
                try {
                    if (!context.packageManager.canRequestPackageInstalls()) {
                        message = "授权后请返回，并再次点击安装更新"
                        context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.fromParts("package", context.packageName, null)))
                    } else {
                        val uri = withContext(Dispatchers.IO) {
                            downloads.getUriForDownloadedFile(id)?.takeIf {
                                verifyUpdate(context, it, apk.sha256)
                            }
                        }
                        if (uri == null) {
                            status = DownloadStatus(DownloadManager.STATUS_FAILED)
                            message = "安装包校验失败，请重新下载"
                        } else {
                            context.startActivity(Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(uri, "application/vnd.android.package-archive")
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            })
                        }
                    }
                } catch (_: IOException) {
                    status = DownloadStatus(DownloadManager.STATUS_FAILED)
                    message = "无法读取安装包，请重新下载"
                } catch (_: ActivityNotFoundException) {
                    message = "找不到系统授权页或安装器，请用浏览器下载"
                } catch (_: SecurityException) {
                    message = "系统未允许安装，请检查安装权限"
                } finally {
                    checking = false
                }
            }
        }) { Text(if (checking) "正在校验安装包" else "安装更新") }
    }
    message?.let { Text(it) }
}

internal class ReleaseState(val version: String, val result: UpdateCheck, val retry: () -> Unit)

@Composable
internal fun rememberReleaseCheck(): ReleaseState {
    val context = LocalContext.current
    val version = remember(context) {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    }
    var retry by remember { mutableStateOf(0) }
    // 更新属于宿主应用，切换空间不需要重新访问 GitHub。
    val result by produceState<UpdateCheck>(UpdateCheck.Checking, version, retry) {
        value = UpdateCheck.Checking
        value = withContext(Dispatchers.IO) { checkForAslUpdate(version) }
    }
    return ReleaseState(version, result) { retry++ }
}

private fun verifyUpdate(context: Context, uri: Uri, expected: String): Boolean {
    val digest = MessageDigest.getInstance("SHA-256")
    context.contentResolver.openInputStream(uri)?.use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count == -1) break
            digest.update(buffer, 0, count)
        }
    } ?: return false
    return digest.digest().joinToString("") { "%02x".format(it) }.equals(expected, ignoreCase = true)
}
