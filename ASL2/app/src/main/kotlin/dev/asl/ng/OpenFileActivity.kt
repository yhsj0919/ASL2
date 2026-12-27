package dev.asl.ng

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import dev.asl.ng.runtime.Fusion
import dev.asl.ng.runtime.LinuxSpace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Only accept a URI. Never take an executable, arguments, user or space from the sender. */
class OpenFileActivity : ComponentActivity() {
    private data class Target(val app: Fusion.App, val value: String)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            try {
                val uri = importUri(intent) ?: error("请选择一个可读取的 Android 文件或网页链接")
                val localName = android.content.ComponentName(this@OpenFileActivity, MainActivity::class.java)
                    .shortClassName.removePrefix(".")
                val prefs = getSharedPreferences(localName, MODE_PRIVATE)
                check(prefs.getString("selectedDistribution", "ubuntu") == "ubuntu") {
                    "请先在 ASL2 选择支持融合应用的 Ubuntu 空间"
                }
                val number = prefs.getInt("selectedUbuntuSpace", 1)
                val space = LinuxSpace(this@OpenFileActivity, number)
                check(space.isReady) { "请先初始化 Ubuntu" }
                // Check before the provider is opened, then check again at launch.
                // A rejected share must not leave a large unrequested copy behind.
                requireFusionSlot()
                val (uid, target) = withContext(Dispatchers.IO) {
                    val associations = FileAssociations(this@OpenFileActivity, space)
                    val apps = Fusion(space).apps()
                    associations.uid to when (uri.scheme) {
                        "http", "https", "mailto" -> {
                            if (uri.scheme != "mailto") require(!uri.host.isNullOrBlank()) { "网页地址无效" }
                            val type = if (uri.scheme == "mailto") "x-scheme-handler/mailto" else FileAssociations.browserType
                            val app = associations.resolve(apps, type, "") ?: error("没有可打开该链接的 Linux 应用")
                            Target(app, uri.toString())
                        }
                        "content" -> importFile(uri, associations, apps)
                        else -> error("无法打开此类型的链接")
                    }
                }
                openFusionTarget(space, uid, target.app, target.value)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Toast.makeText(this@OpenFileActivity, error.message ?: "无法打开文件", Toast.LENGTH_LONG).show()
            } finally {
                finish()
            }
        }
    }

    private fun importFile(uri: Uri, associations: FileAssociations, apps: List<Fusion.App>): Target {
        // Check the calling app's access at launch, before using our own storage privileges.
        // ComponentCaller also covers EXTRA_STREAM and ClipData on Android 15+.
        val authority = uri.authority?.substringAfterLast('@')
        require(!authority.isNullOrBlank() && authority != packageName && !authority.startsWith("$packageName.")) {
            "请选择外部文件"
        }
        val granted = runCatching {
            initialCaller.checkContentUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.getOrNull() == PackageManager.PERMISSION_GRANTED
        check(granted) { "未获得此文件的读取授权，请通过文件选择器重新打开" }
        val displayName = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
        val name = displayName?.substringAfterLast('/')?.takeIf {
            it.isNotBlank() && it !in listOf(".", "..") && it.none(Char::isISOControl)
        } ?: "document.txt"
        val mime = (contentResolver.getType(uri) ?: intent.type)
            ?.takeUnless { it == "application/octet-stream" || it.endsWith("/*") }
            ?: mimeForExtension(name.substringAfterLast('.').lowercase()).orEmpty()
        val app = associations.resolve(apps, mime, name)
            ?: error("没有可打开此文件的 Linux 应用，请先在 ASL 设置关联")
        val source = checkNotNull(contentResolver.openInputStream(uri)) { "无法读取 Android 文件" }
        val path = source.use { associations.importDocument(name, it) }
        return Target(app, if (app.uriTarget()) Uri.Builder().scheme("file").authority("").path(path).build().toString() else path)
    }

    private fun importUri(request: Intent): Uri? = when (request.action) {
        Intent.ACTION_VIEW -> request.data
        Intent.ACTION_SEND -> request.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            ?: request.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri
            ?: request.getStringExtra(Intent.EXTRA_TEXT)?.trim()?.let(Uri::parse)
                ?.takeIf { it.scheme in setOf("https", "http", "mailto") }
        else -> null
    }?.normalizeScheme()
}

private fun Context.requireFusionSlot(): Int {
    val occupied = FusionWindowRegistry.active(this)
    return FusionWindowRegistry.slots.indices.firstOrNull { it !in occupied }
        ?: error("两个融合窗口都在使用中，请先关闭其中一个")
}

internal fun Context.openFusionTarget(space: LinuxSpace, uid: Long, app: Fusion.App, value: String) {
    val slot = requireFusionSlot()
    val args = app.args().toMutableList()
    require(app.targetIndex() in 1..args.size) { "应用启动参数无效" }
    args.add(app.targetIndex(), value)
    startActivity(Intent(this, FusionWindowRegistry.slots[slot])
        .putExtra("space", space.id().number())
        .putExtra("desktopId", app.id())
        .putExtra("graphicsOverride", devicePrefs(space).getString("graphics.${app.id()}", "default"))
        .putExtra("title", app.title()).putExtra("x11", app.x11())
        .putExtra("args", args.toTypedArray())
        .putExtra("accountUid", uid).putExtra("requestedAtNanos", SystemClock.elapsedRealtimeNanos())
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
}
