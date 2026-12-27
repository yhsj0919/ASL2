package dev.asl.ng

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import dev.asl.ng.runtime.Fusion
import dev.asl.ng.runtime.LinuxSpace
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val roleTypes = linkedMapOf(
    FileAssociations.browserType to "浏览器",
    "x-scheme-handler/mailto" to "邮件",
    "inode/directory" to "文件管理器",
)

private val commonTypes = linkedMapOf(
    "text/*" to "文本", "application/pdf" to "PDF", "image/*" to "图片",
    "audio/*" to "音频", "video/*" to "视频",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to "Word",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to "Excel",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation" to "PowerPoint",
    "application/zip" to "ZIP 压缩包",
    "application/x-tar" to "TAR 归档",
    "text/html" to "网页文件",
)

@Composable
internal fun DefaultApplicationSettings(space: LinuxSpace) {
    key(space.id()) { ApplicationPreferences(space) }
}

@Composable
private fun ApplicationPreferences(space: LinuxSpace) {
    val context = LocalContext.current
    val result by produceState<Result<Pair<FileAssociations, List<Fusion.App>>>?>(null, space) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val apps = Fusion(space).apps()
                FileAssociations(context, space).also { it.load(apps) } to apps
            }
        }
    }
    val model = result?.getOrNull()
    if (model == null) {
        Text(result?.exceptionOrNull()?.message ?: "正在读取应用")
    } else {
        ApplicationChoices(model.first, model.second)
    }
}

@Composable
private fun ApplicationChoices(associations: FileAssociations, available: List<Fusion.App>) {
    val context = LocalContext.current
    val activity = requireNotNull(LocalActivity.current)
    val scope = rememberCoroutineScope()
    var adding by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var saved by remember(associations) { mutableStateOf(associations.saved()) }

    fun save(type: String, app: Fusion.App?) {
        if (saving) return
        saving = true
        saveError = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { associations.set(type, app) }
                saved = associations.saved()
            } catch (error: java.util.concurrent.CancellationException) {
                throw error
            } catch (error: Exception) {
                saveError = error.localizedMessage ?: "无法保存默认应用"
            } finally {
                saving = false
            }
        }
    }

    fun choose(type: String) {
        if (saving) return
        val mime = if (type.startsWith('.')) mimeForExtension(type.drop(1)) else type
        val matches = available.filter { app ->
            if (mime == FileAssociations.browserType) {
                return@filter mime in app.mimeTypes() && FileAssociations.secureBrowserType in app.mimeTypes()
            }
            mime == null || app.mimeTypes().any { declared ->
                declared == mime || (mime.endsWith("/*") && declared.startsWith(mime.dropLast(1))) ||
                    (declared.endsWith("/*") && mime.startsWith(declared.dropLast(1)))
            }
        }
        val actions = buildList {
            if (saved[type] != null) add(HomeAction("取消默认", Runnable { save(type, null) }))
            for (app in matches) {
                val label = app.title() + if (app.id() == saved[type]) " · 当前默认" else ""
                add(HomeAction(label, Runnable { save(type, app) }))
            }
        }
        if (actions.isEmpty()) {
            android.widget.Toast.makeText(context, "没有声明支持此类型的 Linux 应用", android.widget.Toast.LENGTH_SHORT).show()
        } else {
            WindowMenu.show(activity,
                SpaceDialog(roleTypes[type] ?: commonTypes[type] ?: type, actions = actions))
        }
    }

    if (saving) Text("正在更新 Linux 默认应用…")
    saveError?.let { Text(it) }
    SettingsGroup("常用应用") {
        AssociationGroup(roleTypes, available, saved, onChoose = ::choose)
    }
    SettingsGroup("常见文件类型") {
        AssociationGroup(commonTypes, available, saved, onChoose = ::choose)
    }
    SettingsGroup("自定义关联") {
        val custom = saved.keys.filterNot { it in commonTypes || it in roleTypes }.sorted().associateWith { it }
        AssociationGroup(custom, available, saved, onAdd = { adding = true }, onChoose = ::choose)
    }
    if (adding) {
        var input by remember { mutableStateOf("") }
        val normalized = FileAssociations.normalizeKey(input)
        PickerDialog("添加文件类型或扩展名", onDismiss = { adding = false }, action = {
            Button(enabled = normalized != null, onClick = {
                adding = false
                normalized?.let(::choose)
            }) { Text("选择应用") }
        }) {
            BasicTextField(
                value = input, onValueChange = { input = it }, singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                textStyle = MiuixTheme.textStyles.body1.copy(color = MiuixTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MiuixTheme.colorScheme.primary),
                decorationBox = { field ->
                    Box {
                        if (input.isEmpty()) Text("例如 .txt 或 text/plain")
                        field()
                    }
                },
            )

        }
    }
}

@Composable
private fun AssociationGroup(
    types: Map<String, String>,
    apps: List<Fusion.App>?,
    saved: Map<String, String?>,
    onAdd: (() -> Unit)? = null,
    onChoose: (String) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column {
            types.entries.forEachIndexed { index, (key, label) ->
                if (index > 0) SettingsDivider()
                val selected = saved[key]
                val detail = when {
                    selected == null -> "自动匹配"
                    apps == null -> "正在读取应用"
                    else -> apps.firstOrNull { it.id() == selected }?.title() ?: "已选应用不可用"
                }
                AssociationRow(label, detail) { onChoose(key) }
            }
            if (onAdd != null) {
                if (types.isNotEmpty()) SettingsDivider()
                AssociationRow("添加文件类型或扩展名", "›", onClick = onAdd)
            }
        }
    }
}

@Composable
private fun SettingsDivider() {
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(1.dp)
        .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.08f)))
}

@Composable
private fun PickerDialog(
    title: String,
    onDismiss: () -> Unit,
    action: (@Composable RowScope.() -> Unit)? = null,
    startAction: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        FileDialogPanel(
            title,
            Modifier.fillMaxWidth(),
            actions = {
                startAction()
                Spacer(Modifier.weight(1f))
                Button(onClick = onDismiss) { Text("关闭") }
                action?.invoke(this)
            },
            content = content,
        )
    }
}

@Composable
internal fun FileDialogPanel(
    title: String,
    modifier: Modifier,
    actions: @Composable RowScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier.heightIn(max = 520.dp).clip(RoundedCornerShape(24.dp))
            .background(MiuixTheme.colorScheme.background).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(title, style = MiuixTheme.textStyles.title3, color = MiuixTheme.colorScheme.onSurface)
        Column(
            Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content,
        )
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
            content = actions,
        )
    }
}
