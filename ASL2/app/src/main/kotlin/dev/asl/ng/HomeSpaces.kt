package dev.asl.ng

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import dev.asl.components.docker.SpaceEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.NavigationBar
import top.yukonga.miuix.kmp.basic.NavigationBarItem
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal data class HomeSpace(
    val space: LinuxSpace,
    val title: String,
    val system: String,
    val terminalState: String?,
    val select: () -> Unit,
    val manage: () -> Unit,
    val terminal: HomeAction,
    val desktop: HomeAction?,
    val setupPending: Boolean,
    val windows: Map<Int, FusionWindowRegistry.Window?>,
) {
    val id: LinuxSpace.Id = space.id()
    val key: String get() = "${id.distribution()}-${id.number()}"
    val desktopActive get() = id.distribution() == "ubuntu" &&
        windows[FusionWindowRegistry.DESKTOP_SLOT]?.space == id.number()
    val state get() = listOfNotNull(terminalState,
        "应用".takeIf { id.distribution() == "ubuntu" && windows.any { (slot, window) ->
            slot != FusionWindowRegistry.DESKTOP_SLOT && window?.space == id.number()
        } },
        "桌面".takeIf { desktopActive },
    ).joinToString(" · ")
}

@Composable
internal fun HomeFrame(
    selected: MainDestination?,
    navigate: (MainDestination) -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxSize().background(colors.surface).safeDrawingPadding()) {
        val rail = selected != null && maxWidth >= 780.dp && maxWidth > maxHeight
        Row(Modifier.fillMaxSize()) {
            if (rail) {
                Column(
                    Modifier.width(96.dp).fillMaxHeight().verticalScroll(rememberScrollState())
                        .padding(top = 16.dp, start = 12.dp, end = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("ASL", Modifier.padding(vertical = 12.dp), style = MiuixTheme.textStyles.title3)
                    MainDestination.entries.forEach { item ->
                        val active = selected == item
                        val color = if (active) colors.primary else colors.onSurface.copy(alpha = .72f)
                        Column(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
                                .then(if (active) Modifier.background(colors.primary.copy(alpha = .11f)) else Modifier)
                                .semantics { this.selected = active }
                                .clickable(role = Role.Tab) { navigate(item) }.padding(vertical = 12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(item.icon, null, Modifier.size(24.dp), tint = color)
                            Text(item.label, style = MiuixTheme.textStyles.body2, color = color)
                        }
                    }
                }
            }
            Column(Modifier.weight(1f).fillMaxHeight().imePadding(), horizontalAlignment = Alignment.CenterHorizontally) {
                content()
                if (!rail && selected != null && WindowInsets.ime.asPaddingValues().calculateBottomPadding() == 0.dp) {
                    NavigationBar(color = colors.surface) {
                        MainDestination.entries.forEach { item ->
                            NavigationBarItem(selected = selected == item, onClick = { navigate(item) },
                                icon = item.icon, label = item.label)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SpaceSwitch(title: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.clip(CircleShape).clickable(role = Role.Button, onClickLabel = "切换空间", onClick = onClick)
        .padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = MiuixTheme.colorScheme.primary)
        Icon(SwitchIcon, "切换空间", Modifier.padding(start = 4.dp).size(18.dp), tint = MiuixTheme.colorScheme.primary)
    }
}

@Composable
internal fun SpaceDashboard(
    spaces: List<HomeSpace>,
    current: HomeSpace,
    grid: LazyGridState,
    available: String,
    backups: List<HomeAction>,
    enabled: Boolean,
    modifier: Modifier,
) {
    val colors = MiuixTheme.colorScheme
    LaunchedEffect(current.key) { grid.scrollToItem(0) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val focused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    var stopping by remember { mutableStateOf<Int?>(null) }
    val windows by produceState(current.windows, current, focused, stopping) {
        if (!focused) return@produceState
        val target = stopping
        if (target != null) {
            for (attempt in 1..20) {
                kotlinx.coroutines.delay(200)
                value = withContext(Dispatchers.IO) { FusionWindowRegistry.active(context, withDesktop = true) }
                if (FusionWindowRegistry.DESKTOP_SLOT !in value) break
            }
            if (value[FusionWindowRegistry.DESKTOP_SLOT]?.space == target) {
                android.widget.Toast.makeText(context, "桌面尚未结束，请重试", android.widget.Toast.LENGTH_SHORT).show()
            }
            stopping = null
            return@produceState
        }
        // The desktop lives in a different process. Its slot can be released
        // just after Android has already returned focus to the dashboard.
        repeat(2) { attempt ->
            if (attempt != 0) kotlinx.coroutines.delay(700)
            value = withContext(Dispatchers.IO) { FusionWindowRegistry.active(context, withDesktop = true) }
        }
    }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(302.dp), state = grid, modifier = modifier,
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 28.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("${spaces.size} 个空间  ·  共享存储可用 $available", Modifier.padding(start = 4.dp).weight(1f),
                    color = colors.onSurface.copy(alpha = .62f), style = MiuixTheme.textStyles.body2)
                val activity = context as? android.app.Activity
                if (activity != null) Text("备份与恢复", Modifier.clip(CircleShape).clickable(enabled = enabled) {
                    WindowMenu.show(activity, SpaceDialog("备份与恢复", actions = backups))
                }.padding(horizontal = 10.dp, vertical = 7.dp),
                    style = MiuixTheme.textStyles.body2, color = colors.primary)
            }
        }
        items(spaces, key = HomeSpace::key) { item ->
            SpaceCard(item.copy(windows = windows), item.id == current.id, enabled, stopping == item.id.number()) {
                stopping = item.id.number()
                KdeDesktopActivity.stop(context, item.id.number())
            }
        }
    }
}

@Composable
private fun SpaceCard(item: HomeSpace, active: Boolean, enabled: Boolean, stopping: Boolean, stopDesktop: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    val shape = RoundedCornerShape(20.dp)
    val login by produceState<String?>(null, item.space, item.setupPending) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                SpaceAccounts(item.space).selected()?.name() ?: if (item.setupPending) "待设置账号" else "root"
            }.getOrDefault("用户不可用")
        }
    }
    Card(Modifier.fillMaxWidth().then(if (active) Modifier.border(1.5.dp, colors.primary, shape) else Modifier)) {
        Column(
            Modifier.fillMaxWidth().clip(shape).semantics { selected = active }
                .combinedClickable(enabled = enabled, role = Role.Button, onClickLabel = "切换到${item.title}",
                    onClick = item.select, onLongClickLabel = "管理空间", onLongClick = item.manage)
                .padding(start = 18.dp, end = 14.dp, top = 16.dp, bottom = 10.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val logo = when (item.id.distribution()) {
                    "ubuntu" -> R.drawable.distro_ubuntu
                    "fedora" -> R.drawable.distro_fedora
                    "debian" -> R.drawable.distro_debian
                    else -> null
                }
                if (logo != null) Image(painterResource(logo), null, Modifier.size(36.dp))
                else Icon(MainDestination.TERMINAL.icon, null, Modifier.size(36.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(item.title, style = MiuixTheme.textStyles.title3, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${item.system}  ·  ${login ?: "…"}", style = MiuixTheme.textStyles.body2,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, color = colors.onSurface.copy(alpha = .62f))
                }
                IconButton(onClick = item.manage, enabled = enabled) {
                    Icon(MoreIcon, "管理${item.title}", Modifier.size(22.dp))
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 17.dp, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                val engines by SpaceEngine.spaces.collectAsState()
                val running = listOfNotNull(item.state.takeIf(String::isNotBlank),
                    "Docker".takeIf { item.id in engines }).joinToString(" · ")
                val status = if (running.isBlank()) colors.onSurface.copy(alpha = .4f) else colors.primary
                Box(Modifier.size(7.dp).background(status, CircleShape))
                Text(running.ifBlank { if (item.setupPending) "初始化未完成" else "就绪" },
                    Modifier.weight(1f).padding(start = 8.dp),
                    style = MiuixTheme.textStyles.body2, color = colors.onSurface.copy(alpha = .7f))
                if (item.desktopActive) {
                    Text(if (stopping) "正在结束…" else "结束桌面会话",
                        Modifier.clip(CircleShape).clickable(enabled = enabled && !stopping,
                            role = Role.Button, onClick = stopDesktop).padding(horizontal = 8.dp, vertical = 6.dp),
                        style = MiuixTheme.textStyles.body2, color = colors.primary)
                } else if (active) Text("当前空间", style = MiuixTheme.textStyles.body2, color = colors.primary)
            }
            Spacer(Modifier.fillMaxWidth().height(1.dp).background(colors.onSurface.copy(alpha = .08f)))
            Row(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                CardAction(MainDestination.TERMINAL.icon, item.terminal, enabled, Modifier.weight(1f))
                item.desktop?.let {
                    val action = if (item.desktopActive) it.copy(title = "重连桌面") else it
                    CardAction(MainDestination.APPLICATIONS.icon, action, enabled && !stopping, Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun CardAction(icon: ImageVector, action: HomeAction, enabled: Boolean, modifier: Modifier) {
    val foreground = MiuixTheme.colorScheme.onSurface.copy(alpha = if (enabled && action.enabled) .9f else .38f)
    Row(modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(12.dp))
        .clickable(role = Role.Button, enabled = enabled && action.enabled, onClick = action.callback::run),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(18.dp), tint = foreground)
        Text(action.title, Modifier.padding(start = 7.dp), style = MiuixTheme.textStyles.body2, color = foreground)
    }
}
