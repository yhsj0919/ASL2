package dev.asl.ng

import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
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
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme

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
        stop: () -> Unit,
    ) = pageView(activity) {
        BackHandler { navigate(MainDestination.DASHBOARD) }
        HomeFrame(MainDestination.TERMINAL, navigate) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { navigate(MainDestination.DASHBOARD) }) {
                    Icon(BackIcon, "返回空间列表")
                }
                SpaceSwitch(label, switchSpace, Modifier.weight(1f))
                Button(onClick = stop) { Text("结束会话") }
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
        images: List<HomeAction>,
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
    ): ComposeView = pageView(activity) {
        var message by remember(status) { mutableStateOf(status.text.toString()) }
        DisposableEffect(status) {
            val watcher = status.doAfterTextChanged { message = it?.toString().orEmpty() }
            onDispose { status.removeTextChangedListener(watcher) }
        }
        var page by pageState
        val home = if (current == null) HomePage.SETUP else HomePage.DASHBOARD
        val primary = when (page) {
            HomePage.DASHBOARD -> MainDestination.DASHBOARD
            HomePage.APPLICATIONS -> MainDestination.APPLICATIONS
            HomePage.DOCKER -> MainDestination.DOCKER
            else -> null
        }
        var previous by remember { mutableStateOf(home) }
        var section by remember(current?.key) { mutableStateOf<String?>(null) }
        val settingsScroll = androidx.compose.foundation.lazy.rememberLazyListState()
        fun back() {
            if (section != null) section = null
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
        BackHandler(dialog() == null && (page != home || busy())) { if (!busy()) back() }
        dialog()?.let { SpaceDialog(it, dismissDialog) }
        HomeFrame(primary, navigate = {
            if (!busy()) section = null
            if (!busy()) when (it) {
                MainDestination.DASHBOARD -> page = HomePage.DASHBOARD
                MainDestination.APPLICATIONS -> page = HomePage.APPLICATIONS
                MainDestination.DOCKER -> page = HomePage.DOCKER
                MainDestination.TERMINAL -> current?.terminal?.takeIf { a -> a.enabled }?.callback?.run()
            }
        }) {
            val maxWidth = if (primary != null) 1120.dp else 760.dp
            Column(Modifier.widthIn(max = maxWidth).fillMaxWidth().weight(1f)) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (primary == null && page != home) IconButton(onClick = { if (!busy()) back() }) {
                        Icon(BackIcon, contentDescription = "返回")
                    }
                    Text(section ?: page.title, style = MiuixTheme.textStyles.title1)
                    Spacer(Modifier.weight(1f))
                    if (page == HomePage.DASHBOARD) {
                        Button(onClick = { page = HomePage.SETUP }, enabled = !busy()) {
                            Icon(AddIcon, null, Modifier.size(18.dp), tint = colors.primary)
                            Text("新建空间", Modifier.padding(start = 4.dp), color = colors.primary)
                        }
                    }
                    if (current != null && page in setOf(HomePage.APPLICATIONS, HomePage.DOCKER, HomePage.SETTINGS)) {
                        val width = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp
                        SpaceSwitch(current.title, ::switch, Modifier.widthIn(max = (width - 232).coerceIn(78, 180).dp))
                    }
                    if (page != HomePage.SETTINGS) IconButton(onClick = {
                        if (!busy()) { previous = page; page = HomePage.SETTINGS }
                    }) { Icon(SettingsIcon, contentDescription = "设置") }
                }
                if (message.isNotBlank() || canCancel()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 22.dp).padding(bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(message, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                            style = MiuixTheme.textStyles.body2, maxLines = 4)
                        if (canCancel()) Button(onClick = cancel) { Text("取消当前操作") }
                    }
                }
                val main = Modifier.weight(1f).fillMaxWidth()
                key(page, current?.key) {
                    when {
                        page == HomePage.DASHBOARD && current != null -> {
                            val available = remember(status) { android.text.format.Formatter.formatFileSize(
                                activity, activity.filesDir.usableSpace) }
                            SpaceDashboard(spaces, current, grid, available, backups, !busy(), main)
                        }
                        page == HomePage.APPLICATIONS && current?.id?.distribution() == "ubuntu" ->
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
                        page == HomePage.SETTINGS -> LazyColumn(
                            main, state = settingsScroll, contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 40.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            settings.filter { it.actions.isNotEmpty() }.forEach { group ->
                                item {
                                    SettingsGroup(group.title) {
                                        if (current != null && group.title == "设备互通") DeviceSettings(current.space)
                                        if (current != null && group.title == "图形渲染") GraphicsSetting(current.space) { section = "应用渲染" }
                                        if (current != null && group.title == "开发调试") HostSetting(current.space)
                                        if (current != null && group.title == "基础环境") {
                                            Card(Modifier.fillMaxWidth()) {
                                                AssociationRow("软件源管理", "›") { section = "软件源管理" }
                                            }
                                        }
                                        if (group.title != "设备互通") ActionCard(group.actions)
                                    }
                                }
                                if (group.title == "设备互通") item { SettingsGroup("存储与 USB") {
                                    SharedStorageSettings()
                                    if (current != null) UsbStorageSetting(current.space)
                                } }
                                if (group.title == "图形渲染") {
                                    item { SettingsGroup("窗口") {
                                        FusionDisplay.WindowSettings(activity, current?.id?.distribution() == "ubuntu") {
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
                                    Text("选择 Linux 发行版", style = MiuixTheme.textStyles.title3)
                                    Text("推荐 Ubuntu 26.04。创建普通用户后即可进入终端，桌面可在看板选装。",
                                        color = colors.onSurface.copy(alpha = .65f))
                                    Section("可用镜像", actions = images)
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
