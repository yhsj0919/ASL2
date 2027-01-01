package dev.asl.ng

import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.widget.doAfterTextChanged
import dev.asl.ng.runtime.Fusion
import dev.asl.ng.runtime.GuestImages
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme

internal data class Installation(val label: String, val steps: List<String>,
    val active: String = steps.first(), val error: String? = null,
    val download: Int = 0, val output: InstallOutput = InstallOutput(steps.first()))

internal class InstallOutput(first: String) {
    private val lines = mutableStateListOf<Pair<Long, String>>()
    private var sequence = 0L
    val entries: List<Pair<Long, String>> get() = lines.toList()

    init { append("> $first") }

    fun updateProgress(text: String) {
        if (lines.lastOrNull()?.second?.startsWith("  ↳ ") == true) {
            lines[lines.lastIndex] = lines.last().first to "  ↳ $text"
        } else append("  ↳ $text")
    }

    fun append(text: String) {
        text.lineSequence().filter { it.isNotBlank() }.forEach {
            if (lines.size >= 400) lines.removeAt(0)
            lines.add(++sequence to it.take(2048))
        }
    }
}

internal data class HomeGroup(val title: String, val actions: List<HomeAction>)

internal enum class HomePage(val title: String) {
    DASHBOARD("看板"), APPLICATIONS("应用"), DOCKER("Docker"), SETTINGS("设置"), SETUP("新建 Linux 空间")
}

internal object HomeScreen {
    private fun pageView(activity: ComponentActivity, body: @Composable () -> Unit) = ComposeView(activity).apply {
        setContent {
            val dark = isSystemInDarkTheme()
            val colors = remember(dark) { if (dark) darkColorScheme() else lightColorScheme() }
            SideEffect {
                WindowCompat.getInsetsController(activity.window, this).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            MiuixTheme(colors) {
                Scaffold { _ -> body() }
            }
        }
    }

    fun terminal(
        activity: ComponentActivity,
        terminalView: android.view.View,
        label: String,
        switchSpace: () -> Unit,
        navigate: (MainDestination) -> Unit,
    ) = pageView(activity) {
        BackHandler { navigate(MainDestination.DASHBOARD) }
        HomeFrame(MainDestination.TERMINAL, navigate) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { navigate(MainDestination.DASHBOARD) }) {
                    Icon(BackIcon, "返回空间列表")
                }
                SpaceSwitch(label, switchSpace, Modifier.weight(1f))
            }
            AndroidView(
                factory = {
                    terminalView.apply {
                        post { if (isAttachedToWindow && !hasFocus()) requestFocus() }
                    }
                },
                modifier = Modifier.weight(1f).fillMaxWidth(),
                update = { view -> if (!view.hasFocus()) view.requestFocus() },
            )
        }
    }

    fun create(
        activity: ComponentActivity,
        status: TextView,
        pageState: MutableState<HomePage>,
        current: HomeSpace?,
        spaces: List<HomeSpace>,
        grid: LazyGridState,
        appActions: List<HomeAction>,
        images: List<Pair<String, HomeAction>>,
        backups: List<HomeAction>,
        restore: List<HomeAction>,
        settings: List<HomeGroup>,
        openApp: (Fusion.App) -> Unit,
        showAppActions: (Fusion.App) -> Unit,
        dialog: () -> SpaceDialog?,
        dismissDialog: () -> Unit,
        busy: () -> Boolean,
        canCancel: () -> Boolean,
        cancel: () -> Unit,
        installation: () -> Installation?,
        resetInstallation: () -> Unit,
    ): ComposeView = pageView(activity) {
        // 首次引导属于应用，不属于空间。切换发行版、删除最后一个空间或恢复备份都不重放。
        if (FirstLaunchEnvironment(activity, spaces.isNotEmpty())) return@pageView
        var message by remember(status) { mutableStateOf(status.text.toString()) }
        DisposableEffect(status) {
            val watcher = status.doAfterTextChanged { message = it?.toString().orEmpty() }
            onDispose { status.removeTextChangedListener(watcher) }
        }
        var page by pageState
        val release = rememberReleaseCheck()
        val progress = installation()
        val account = dialog()?.takeIf { it.setup }
        val home = if (current == null) HomePage.SETUP else HomePage.DASHBOARD
        val primary = if (account != null || progress != null) null else when (page) {
            HomePage.DASHBOARD -> MainDestination.DASHBOARD
            HomePage.APPLICATIONS -> MainDestination.APPLICATIONS
            HomePage.DOCKER -> MainDestination.DOCKER
            else -> null
        }
        var previous by remember { mutableStateOf(home) }
        var section by remember(current?.key) { mutableStateOf<String?>(null) }
        val settingsScroll = androidx.compose.foundation.lazy.rememberLazyListState()
        fun back() {
            if (account != null) dismissDialog()
            else if (progress != null) resetInstallation()
            else if (section != null) section = null
            else page = if (page == HomePage.SETTINGS) previous else home
        }
        fun switch() {
            if (busy()) return
            WindowMenu.show(activity, SpaceDialog("切换空间", actions = spaces.map { item ->
                HomeAction(item.title + if (item.id == current?.id) " · 当前空间" else if (item.title == item.system) "" else " · ${item.system}",
                    Runnable { item.select() })
            }))
        }
        val colors = MiuixTheme.colorScheme
        BackHandler(account != null || progress != null || (dialog() == null && (page != home || busy()))) { if (!busy()) back() }
        dialog()?.takeUnless { it.setup }?.let { SpaceDialog(it, dismissDialog) }
        HomeFrame(primary, navigate = {
            if (!busy()) section = null
            if (!busy()) when (it) {
                MainDestination.DASHBOARD -> page = HomePage.DASHBOARD
                MainDestination.APPLICATIONS -> page = HomePage.APPLICATIONS
                MainDestination.DOCKER -> page = HomePage.DOCKER
                MainDestination.TERMINAL -> current?.terminal?.takeIf { a -> a.enabled }?.callback?.run()
            }
        }) {
            val maxWidth = when {
                progress != null || account != null -> 600.dp
                primary != null -> 1120.dp
                else -> 760.dp
            }
            Column(Modifier.widthIn(max = maxWidth).fillMaxWidth().weight(1f)) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!busy() && (account != null || progress != null || (primary == null && page != home))) IconButton(onClick = { if (!busy()) back() }) {
                        Icon(BackIcon, contentDescription = "返回")
                    }
                    Text(if (progress != null) "初始化 ${progress.label}" else if (account != null) "创建普通用户" else section ?: page.title, style = MiuixTheme.textStyles.title1)
                    Spacer(Modifier.weight(1f))
                    if (page == HomePage.DASHBOARD && primary != null) {
                        Button(onClick = { page = HomePage.SETUP }, enabled = !busy()) {
                            Icon(AddIcon, null, Modifier.size(18.dp), tint = colors.primary)
                            Text("新建空间", Modifier.padding(start = 4.dp), color = colors.primary)
                        }
                    }
                    if (progress == null && account == null && current != null && section !in setOf("环境检测", "关于", "外接显示器") && page in setOf(HomePage.APPLICATIONS, HomePage.DOCKER, HomePage.SETTINGS)) {
                        val width = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp
                        SpaceSwitch(current.title, ::switch, Modifier.widthIn(max = (width - 232).coerceIn(78, 180).dp))
                    }
                    if (progress == null && account == null && page != HomePage.SETTINGS) IconButton(onClick = {
                        if (!busy()) { previous = page; page = HomePage.SETTINGS }
                    }) { Icon(SettingsIcon, contentDescription = "设置") }
                }
                if (progress == null && account == null && (message.isNotBlank() || canCancel())) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 22.dp).padding(bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (message.startsWith("软件包操作失败") && !canCancel()) {
                            var expanded by remember(message) { mutableStateOf(false) }
                            Column(Modifier.weight(1f)) {
                                Text(message, Modifier.fillMaxWidth()
                                    .then(if (expanded) Modifier.heightIn(max = 220.dp)
                                        .verticalScroll(rememberScrollState()) else Modifier)
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                                    style = MiuixTheme.textStyles.body2,
                                    maxLines = if (expanded) Int.MAX_VALUE else 4)
                                Text(if (expanded) "收起详情" else "查看详情", Modifier
                                    .clickable(role = Role.Button) { expanded = !expanded }
                                    .padding(vertical = 10.dp),
                                    style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.primary)
                            }
                        } else Text(message, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                            style = MiuixTheme.textStyles.body2, maxLines = 4)
                        if (canCancel()) Button(onClick = cancel) { Text("取消当前操作") }
                    }
                }
                val main = Modifier.weight(1f).fillMaxWidth()
                key(page, current?.key, account != null, progress != null) {
                    when {
                        progress != null -> InstallCards(main, progress, canCancel(), cancel, resetInstallation)
                        account != null -> Column(
                            main.imePadding().verticalScroll(rememberScrollState())
                                .padding(horizontal = 20.dp).padding(bottom = 24.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text("第 2 步 · 设置账号", Modifier.weight(1f),
                                    style = MiuixTheme.textStyles.body2, color = colors.onSurface.copy(alpha = .65f))
                                Text(account.title.substringAfter("初始化 "), color = colors.primary,
                                    style = MiuixTheme.textStyles.body2)
                            }
                            AccountFields(account, dismissDialog)
                        }
                        page == HomePage.DASHBOARD && current != null -> {
                            val available = remember(status) { android.text.format.Formatter.formatFileSize(
                                activity, activity.filesDir.usableSpace) }
                            SpaceDashboard(spaces, current, grid, available, backups, !busy(), main)
                        }
                        page == HomePage.APPLICATIONS && current != null && current.space.supportsFusionApps ->
                            ApplicationCenter(current.space, appActions, "", openApp, showAppActions, main)
                        page == HomePage.DOCKER && current != null ->
                            DockerPage(current, !busy(), main)
                        page == HomePage.SETTINGS && section == "应用渲染" && current != null ->
                            AppGraphics(current.space, main)
                        page == HomePage.SETTINGS && section == "右上角按钮" && current != null ->
                            WindowButtonsSetting(current.space, main)
                        page == HomePage.SETTINGS && section == "默认应用" && current != null ->
                            Column(main.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                DefaultApplicationSettings(current.space)
                            }
                        page == HomePage.SETTINGS && section == "软件源管理" && current != null ->
                            AptSourceSettings(current.space, main)
                        page == HomePage.SETTINGS && section == "外接显示器" ->
                            ExternalDesktop.Settings(activity, main)
                        page == HomePage.SETTINGS && section == "关于" ->
                            AboutSettings(release.version, release.result, release.retry, main)
                        page == HomePage.SETTINGS && section == "环境检测" ->
                            EnvironmentCheck(activity, main)
                        page == HomePage.SETTINGS -> LazyColumn(
                            main, state = settingsScroll, contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 40.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            // 宿主设置对所有空间生效，首次导入前也应能从设置里重新检测。
                            item {
                                Card(Modifier.fillMaxWidth()) {
                                    AssociationRow("环境检测", "›") { section = "环境检测" }
                                    AssociationRow("外接显示器", "›") { section = "外接显示器" }
                                    AssociationRow("关于", (release.result as? UpdateCheck.Available)?.let { "有新版本 ${it.tag}" }
                                        ?: "版本 ${release.version}  ›") { section = "关于" }
                                }
                            }
                            settings.filter { it.actions.isNotEmpty() || it.title == "图形渲染" }.forEach { group ->
                                // 正式包不显示 XWayland 维护，仍保留渲染选择、窗口与触屏选项。
                                if (current != null || group.actions.isNotEmpty()) item {
                                    SettingsGroup(group.title) {
                                        if (current != null && group.title == "设备互通") DeviceSettings(current.space)
                                        if (current != null && group.title == "图形渲染") GraphicsSetting(current.space) { section = "应用渲染" }
                                        if (current != null && group.title == "开发调试") HostSetting(current.space)
                                        if (current != null && group.title == "基础环境") {
                                            Card(Modifier.fillMaxWidth()) {
                                                AssociationRow("软件源管理", "›") { section = "软件源管理" }
                                            }
                                        }
                                        if (group.actions.isNotEmpty()) ActionCard(group.actions)
                                    }
                                }
                                if (group.title == "设备互通") item { SettingsGroup("存储与 USB") {
                                    SharedStorageSettings()
                                    if (current != null) UsbStorageSetting(current.space)
                                } }
                                if (group.title == "图形渲染") {
                                    item { SettingsGroup("窗口") {
                                        FusionDisplay.WindowSettings(activity, current?.space?.supportsFusionApps == true) {
                                            section = "右上角按钮"
                                        }
                                        Text("更改缩放或分辨率后，融合应用需退出后重新打开。请在看板点击「结束桌面会话」后重新打开 KDE，连续返回两次仅断开显示。",
                                            modifier = Modifier.padding(horizontal = 16.dp),
                                            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                                            style = MiuixTheme.textStyles.body2)
                                    } }
                                    item { SettingsGroup("触屏操作") { TouchModeSetting() } }
                                    if (current != null) item {
                                        SettingsGroup("应用") {
                                            Card(Modifier.fillMaxWidth()) {
                                                AssociationRow("默认应用", "›") { section = "默认应用" }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        else -> Column(
                            main.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            when (page) {
                                HomePage.SETUP -> {
                                    Text("1 / 3   选择 Linux 发行版", style = MiuixTheme.textStyles.title3)
                                    Text("需要桌面时，选择 Ubuntu 26.04，创建后可在看板选装 KDE。",
                                        color = colors.onSurface.copy(alpha = .65f))
                                    ImageChoices(images)
                                    Section("从备份恢复", actions = restore)
                                }
                                HomePage.SETTINGS -> settings.filter { it.actions.isNotEmpty() }.forEach {
                                    Section(it.title, actions = it.actions)
                                }
                                HomePage.APPLICATIONS -> {
                                    Text("${current?.system.orEmpty()} 当前提供终端，图形应用入口待接入。")
                                    current?.terminal?.let { Button(onClick = it.callback::run, enabled = it.enabled) {
                                        Text(it.title)
                                    } }
                                }
                                HomePage.DASHBOARD, HomePage.DOCKER -> Unit
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ImageChoices(images: List<Pair<String, HomeAction>>) {
    val colors = MiuixTheme.colorScheme
    val context = androidx.compose.ui.platform.LocalContext.current
    val fallback = remember { ImageCatalog.bundled(context) }
    var trials by remember { mutableStateOf(fallback) }
    var more by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<TrialImage?>(null) }
    LaunchedEffect(Unit) {
        trials = ImageCatalog.refresh(context.getString(R.string.image_catalog_url), fallback)
    }
    selected?.let { image ->
        val current = trials.find { it.source == image.source } ?: image
        val origin = if (current.online) "在线清单" else "内置清单"
        SpaceDialog(SpaceDialog(current.name,
            "实验性 · ARM64 · ${imageSize(current.bytes)}\n${current.source}\n大小来自$origin。\n\n尚未完成真机验证，暂未开放安装。")) { selected = null }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("可用镜像", Modifier.padding(start = 16.dp), style = MiuixTheme.textStyles.body2)
        Card(Modifier.fillMaxWidth()) {
            Column {
                images.filter { it.first in setOf("ubuntu", "debian", "fedora") }.forEach { (id, action) ->
                    ImageRow(id, GuestImages.downloadBytes(id), action, false)
                }
            }
        }
        Text("实验性镜像", Modifier.padding(start = 16.dp, top = 12.dp), style = MiuixTheme.textStyles.body2)
        Card(Modifier.fillMaxWidth()) {
            Column {
                images.filterNot { it.first in setOf("ubuntu", "debian", "fedora") || (!more && it.first in setOf("rockylinux", "almalinux")) }.forEach { (id, action) ->
                    ImageRow(id, GuestImages.downloadBytes(id), action, false)
                }
                trials.filter { it.installId == null }
                    .filter { !it.extra || more }.forEach { image ->
                    ImageRow(image.repo.substringAfter('/'), image.bytes,
                        HomeAction(image.name, Runnable { selected = image }), previewOnly = true)
                }
                if (trials.any { it.extra } || images.any { it.first in setOf("rockylinux", "almalinux") }) Row(Modifier.fillMaxWidth().clickable { more = !more }
                    .padding(16.dp), horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(if (more) "收起" else "更多发行版", color = colors.primary)
                    Icon(BackIcon, null, Modifier.size(16.dp).rotate(if (more) 90f else -90f), tint = colors.primary)
                }
            }
        }
    }
}

private fun imageSize(bytes: Long) = String.format(java.util.Locale.ROOT, "%.1f MiB", bytes / 1048576.0)

@Composable
private fun ImageRow(id: String, bytes: Long, action: HomeAction, previewOnly: Boolean = false) {
    val colors = MiuixTheme.colorScheme
    val logo = when (id.trimEnd { it.isDigit() }) {
        "ubuntu" -> R.drawable.distro_ubuntu
        "debian" -> R.drawable.distro_debian
        "fedora" -> R.drawable.distro_fedora
        "rockylinux" -> R.drawable.distro_rockylinux
        "almalinux" -> R.drawable.distro_almalinux
        "alpine" -> R.drawable.distro_alpinelinux
        "chimera" -> R.drawable.distro_chimera
        "gentoo" -> R.drawable.distro_gentoo
        "openwrt" -> R.drawable.distro_openwrt
        "nixos" -> R.drawable.distro_nixos
        "arch", "archlinuxarm" -> R.drawable.distro_archlinux
        "suse", "tumbleweed" -> R.drawable.distro_opensuse
        "kali", "kali-rolling" -> R.drawable.distro_kalilinux
        "void", "voidlinux" -> R.drawable.distro_voidlinux
        else -> null
    }
    val size = remember(bytes) { imageSize(bytes) }
    Row(Modifier.fillMaxWidth()
        .clickable(enabled = action.enabled, role = Role.Button, onClick = action.callback::run)
        .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        if (logo != null) Image(painterResource(logo), null, Modifier.size(36.dp))
        else Icon(MainDestination.TERMINAL.icon, null, Modifier.size(36.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(action.title)
            // MUSL-04: 默认终端已验证原版 sudo。区分根镜像大小与首次下载的启动桥。
            val status = when {
                id == "chimera" -> "终端已验证 · 仓库无 sudo"
                id == "gentoo" || id == "openwrt" -> "终端和 sudo 已验证"
                id == "nixos" -> "已校验 · 待适配系统激活"
                previewOnly -> "待验证"
                id == "alpine" -> "终端已验证 · 启动桥另需 26.8 MiB"
                else -> "终端已验证"
            }
            Text("ARM64  ·  $size  ·  $status", style = MiuixTheme.textStyles.body2,
                color = colors.onSurface.copy(alpha = .62f))
        }
        val desktop = !previewOnly && KdeInstallation.supports(id)
        Text(when {
            previewOnly -> "仅预览"
            desktop -> "可选装 KDE"
            id == "openwrt" -> "LuCI 管理"
            else -> "无预设桌面"
        }, style = MiuixTheme.textStyles.body2,
            color = if (desktop) colors.primary else colors.onSurface.copy(alpha = .65f))
        if (action.enabled) Icon(BackIcon, null, Modifier.size(16.dp).rotate(180f),
            tint = colors.onSurface.copy(alpha = .45f))
    }
}

@Composable
internal fun Section(label: String, actions: List<HomeAction>) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, Modifier.padding(start = 16.dp), style = MiuixTheme.textStyles.body2)
        ActionCard(actions)
    }
}

@Composable
private fun ActionCard(actions: List<HomeAction>) {
        Card(Modifier.fillMaxWidth()) {
            Column {
                actions.forEach { action ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 50.dp)
                        .clickable(enabled = action.enabled, role = Role.Button, onClick = action.callback::run)
                        .padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        val foreground = MiuixTheme.colorScheme.onSurface
                        Text(action.title, Modifier.weight(1f), color = if (action.enabled) foreground else foreground.copy(alpha = .4f))
                        if (action.enabled) Text("›", Modifier.padding(start = 12.dp), color = foreground.copy(alpha = .55f))
                    }
                }
            }
        }
}

@Composable
private fun InstallCards(
    modifier: Modifier, progress: Installation, cancellable: Boolean,
    cancel: () -> Unit, retry: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val muted = colors.onSurface.copy(alpha = .65f)
    val index = progress.steps.indexOf(progress.active)
    val stopped = progress.error != null
    val cancelled = progress.error?.contains("已取消") == true
    val accent = when {
        cancelled -> muted
        stopped -> androidx.compose.ui.graphics.Color(0xFFE35445)
        else -> colors.primary
    }
    var details by remember { mutableStateOf(false) }
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("第 3 步 · 安装系统", Modifier.weight(1f), style = MiuixTheme.textStyles.body2, color = muted)
            Text("已完成 $index / ${progress.steps.size}", style = MiuixTheme.textStyles.body2, color = muted)
        }
        progress.steps.forEachIndexed { i, name ->
            val active = i == index
            val done = i < index
            val ink = if (active) accent else if (done) colors.primary else muted
            val shape = RoundedCornerShape(16.dp)
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().then(if (active) Modifier.background(accent.copy(alpha = .11f), shape)
                    else Modifier).padding(horizontal = 16.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.size(26.dp).background(if (active) accent else ink.copy(alpha = .10f), CircleShape),
                        contentAlignment = Alignment.Center) {
                        Text(if (done) "✓" else if (active && stopped) "!" else (i + 1).toString(),
                            color = if (active) colors.surface else ink, style = MiuixTheme.textStyles.body2)
                    }
                    Text(name, Modifier.weight(1f), color = if (active) accent else colors.onSurface)
                    Text(when {
                        done -> "已完成"
                        !active -> "等待中"
                        cancelled -> "已取消"
                        stopped -> "失败"
                        name == "下载并校验镜像" -> "${progress.download}%"
                        else -> "进行中"
                    }, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = MiuixTheme.textStyles.body2, color = if (active) accent else muted)
                }
            }
        }
        progress.error?.let { Text(it.lineSequence().first(), color = accent, style = MiuixTheme.textStyles.body2) }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.clickable { details = !details }.heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(if (details) "收起详情" else "安装详情", color = colors.primary, style = MiuixTheme.textStyles.body2)
                Icon(BackIcon, null, Modifier.size(18.dp).rotate(if (details) 90f else -90f), tint = colors.primary)
            }
            Spacer(Modifier.weight(1f))
            if (stopped) Button(onClick = retry) { Text("返回重试") }
            else if (cancellable) Button(onClick = cancel) { Text("取消安装") }
        }
        if (details) InstallConsole(progress.output)
    }
}

@Composable
private fun InstallConsole(output: InstallOutput) {
    val viewport = remember { BringIntoViewRequester() }
    val scroll = androidx.compose.foundation.lazy.rememberLazyListState()
    val lines = output.entries
    // In reverse layout item zero stays at the bottom. Stable keys preserve the
    // visible line while someone scrolls back through earlier package output.
    LazyColumn(
        Modifier.fillMaxWidth().height(196.dp).bringIntoViewRequester(viewport)
            .background(Color(0xFF171A20), RoundedCornerShape(16.dp)),
        state = scroll, reverseLayout = true,
        contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.Top),
    ) {
        items(lines.size, key = { lines[lines.lastIndex - it].first }) { index ->
            val line = lines[lines.lastIndex - index].second
            val ink = when {
                line.startsWith("> ") -> Color(0xFF81D9B4)
                line.startsWith("E:") || line.startsWith("Err:") || line.startsWith("! ") -> Color(0xFFFF9999)
                line.startsWith("W:") -> Color(0xFFFFD486)
                else -> Color(0xFFE1E6EF)
            }
            Text(line, color = ink, style = MiuixTheme.textStyles.body2.copy(
                fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 17.sp))
        }
    }
    LaunchedEffect(viewport) { viewport.bringIntoView() }
}
