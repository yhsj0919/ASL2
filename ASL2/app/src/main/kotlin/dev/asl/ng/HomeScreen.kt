package dev.asl.ng

import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.widget.doAfterTextChanged
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.NavigationBar
import top.yukonga.miuix.kmp.basic.NavigationBarItem
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme
import dev.asl.ng.runtime.Fusion
import dev.asl.ng.runtime.LinuxSpace

internal data class HomeGroup(val title: String, val actions: List<HomeAction>)

internal enum class HomePage(val title: String) {
    DASHBOARD("看板"), APPLICATIONS("融合应用"), SETTINGS("设置"), SETUP("初始化 Linux 空间")
}

internal object HomeScreen {
    @JvmStatic
    fun terminal(
        activity: ComponentActivity,
        terminalView: android.view.View,
        disconnect: Runnable,
        stop: Runnable,
    ): ComposeView = ComposeView(activity).apply {
        setContent {
            val colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            MiuixTheme(colors) {
                Column(Modifier.fillMaxSize().background(colors.surface).safeDrawingPadding().imePadding()) {
                    Row(Modifier.padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = disconnect::run) { Text("返回空间列表") }
                        Button(onClick = stop::run) { Text("结束会话") }
                    }
                    AndroidView(
                        factory = { terminalView },
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        update = { view -> if (!view.hasFocus()) view.requestFocus() },
                    )
                }
            }
        }
    }

    @JvmStatic
    fun create(
        activity: ComponentActivity,
        status: TextView,
        pageState: MutableState<HomePage>,
        currentSpace: String?,
        currentActions: List<HomeAction>,
        otherSpaces: List<HomeAction>,
        appActions: List<HomeAction>,
        images: List<HomeAction>,
        dashboard: List<HomeGroup>,
        settings: List<HomeGroup>,
        appSpace: LinuxSpace?,
        openApp: (Fusion.App) -> Unit,
        showAppActions: (Fusion.App) -> Unit,
        dialog: () -> SpaceDialog?,
        dismissDialog: () -> Unit,
        canCancel: () -> Boolean,
        cancel: () -> Unit,
    ): ComposeView = ComposeView(activity).apply {
        setContent {
            val dark = isSystemInDarkTheme()
            val colors = remember(dark) { if (dark) darkColorScheme() else lightColorScheme() }
            SideEffect {
                WindowCompat.getInsetsController(activity.window, this).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            var message by remember(status) { mutableStateOf(status.text.toString()) }
            DisposableEffect(status) {
                val watcher = status.doAfterTextChanged { message = it?.toString().orEmpty() }
                onDispose { status.removeTextChangedListener(watcher) }
            }
            var page by pageState
            val secondary = page == HomePage.SETTINGS || (page == HomePage.SETUP && currentSpace != null)
            val home = if (currentSpace == null) HomePage.SETUP else HomePage.DASHBOARD
            BackHandler(dialog() == null && (secondary || page == HomePage.APPLICATIONS)) { page = home }
            MiuixTheme(colors) {
                dialog()?.let { SpaceDialog(it, dismissDialog) }
                Box(
                    Modifier.fillMaxSize().background(colors.surface).safeDrawingPadding(),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Column(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            if (secondary) IconButton(onClick = { page = home }) {
                                Icon(BackIcon, contentDescription = "返回")
                            }
                            Text(page.title, Modifier.weight(1f), style = MiuixTheme.textStyles.title1)
                            if (page != HomePage.SETTINGS && (currentSpace != null || page == HomePage.SETUP)) {
                                IconButton(onClick = { page = HomePage.SETTINGS }) {
                                    Icon(SettingsIcon, contentDescription = "设置")
                                }
                            }
                        }
                        key(page) {
                            if (page == HomePage.APPLICATIONS && appSpace != null) {
                                ApplicationCenter(
                                    space = appSpace,
                                    actions = appActions,
                                    message = message,
                                    open = openApp,
                                    menu = showAppActions,
                                    modifier = Modifier.weight(1f).fillMaxWidth(),
                                )
                            } else {
                                Column(
                                    Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                                        .padding(horizontal = 20.dp, vertical = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(16.dp),
                                ) {
                                    if (message.isNotBlank()) {
                                        Card(Modifier.fillMaxWidth()) {
                                            Text(message, Modifier.padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite })
                                        }
                                    }
                                    if (canCancel()) Button(onClick = cancel) { Text("取消当前操作") }
                                    when (page) {
                                        HomePage.SETUP -> Section("选择初始化镜像", actions = images)
                                        HomePage.SETTINGS -> settings.filter { it.actions.isNotEmpty() }.forEach {
                                            Section(it.title, actions = it.actions)
                                        }
                                        HomePage.APPLICATIONS -> {
                                            Text("当前发行版支持终端")
                                        }
                                        HomePage.DASHBOARD -> {
                                            if (currentSpace != null) {
                                                Card(Modifier.fillMaxWidth()) {
                                                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                                        Text(currentSpace, style = MiuixTheme.textStyles.title2)
                                                        Text("Android 剩余存储 " + android.text.format.Formatter
                                                            .formatFileSize(activity, activity.filesDir.usableSpace))
                                                    }
                                                }
                                            }
                                            Card(Modifier.fillMaxWidth()) {
                                                ActionRow("新建 Linux 空间", !canCancel(), "›") { page = HomePage.SETUP }
                                                if (otherSpaces.isNotEmpty()) CollapsibleActions("切换空间", otherSpaces)
                                            }
                                            dashboard.filter { it.actions.isNotEmpty() }.forEach {
                                                Section(it.title, actions = it.actions)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (!secondary && currentSpace != null) {
                            NavigationBar(color = colors.surface) {
                                for (destination in MainDestination.entries) {
                                    NavigationBarItem(
                                        selected = when (destination) {
                                            MainDestination.DASHBOARD -> page == HomePage.DASHBOARD
                                            MainDestination.APPLICATIONS -> page == HomePage.APPLICATIONS
                                            MainDestination.TERMINAL -> false
                                        },
                                        onClick = {
                                            when (destination) {
                                                MainDestination.DASHBOARD -> page = HomePage.DASHBOARD
                                                MainDestination.APPLICATIONS -> page = HomePage.APPLICATIONS
                                                MainDestination.TERMINAL -> currentActions.firstOrNull()?.callback?.run()
                                            }
                                        },
                                        icon = destination.icon,
                                        label = destination.label,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Section(label: String, name: String? = null, actions: List<HomeAction>) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, Modifier.padding(start = 16.dp), style = MiuixTheme.textStyles.body2)
        Card(Modifier.fillMaxWidth()) {
            if (name != null) {
                Text(name, Modifier.padding(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 4.dp),
                    style = MiuixTheme.textStyles.title3)
            }
            actions.forEach { ActionRow(it.title, it.enabled, "›", it.callback::run) }
        }
    }
}

@Composable
private fun CollapsibleActions(title: String, actions: List<HomeAction>) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    ActionRow(title, true, if (expanded) "⌄" else "›") { expanded = !expanded }
    if (expanded) {
        Column(Modifier.padding(start = 12.dp)) {
            actions.forEach { ActionRow(it.title, it.enabled, "›", it.callback::run) }
        }
    }
}

@Composable
private fun ActionRow(title: String, enabled: Boolean, indicator: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val foreground = MiuixTheme.colorScheme.onSurface
        Text(title, Modifier.weight(1f), color = if (enabled) foreground else foreground.copy(alpha = 0.4f))
        if (enabled) Text(indicator, Modifier.padding(start = 12.dp), color = foreground.copy(alpha = 0.6f))
    }
}
