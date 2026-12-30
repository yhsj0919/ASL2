package dev.asl.ng

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.asl.components.docker.DockerInstaller
import dev.asl.components.docker.LocalDocker
import dev.asl.components.docker.SpaceEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun DockerPage(current: HomeSpace, enabled: Boolean, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val api = remember(current.space) { LocalDocker(current.space) }
    val scope = rememberCoroutineScope()
    val installations by DockerInstaller.progress.collectAsState()
    val install = installations[current.id]
    val installing = install?.failed == false
    val services by SpaceEngine.spaces.collectAsState()
    val owned = current.id in services
    var data by remember(api) { mutableStateOf<LocalDocker.Snapshot?>(null) }
    var message by remember(api) { mutableStateOf<String?>(null) }
    var busy by remember(api) { mutableStateOf(true) }
    var confirm by remember(api) { mutableStateOf<SpaceDialog?>(null) }
    val colors = MiuixTheme.colorScheme
    val caption = MiuixTheme.textStyles.body2
    val muted = colors.onSurface.copy(alpha = .62f)
    suspend fun load(action: (suspend () -> Unit)? = null) {
        busy = true
        message = null
        try {
            action?.invoke()
            data = api.inspect()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            if (action == null) data = null
            message = if (e is java.io.IOException && !e.message.orEmpty().contains('/'))
                e.message else "无法读取本空间 Docker，请在终端检查"
        } finally {
            busy = false
        }
    }
    // 只在安装结束或切换空间后检测，下载进度更新不重复启动客体命令。
    LaunchedEffect(api, installing, current.setupPending) { if (!installing && !current.setupPending) load() }
    confirm?.let { SpaceDialog(it) { confirm = null } }
    val state = data
    val connected = state?.engine != null
    val prefs = LocalContext.current.getSharedPreferences("docker-monitor", 0)
    val spaceKey = "${current.id.distribution()}-${current.id.number()}"
    val key = "interval-$spaceKey"
    val graceKey = "grace-$spaceKey"
    var grace by remember(graceKey) { mutableIntStateOf(prefs.getInt(graceKey, 5)) }
    var interval by remember(key) { mutableIntStateOf(prefs.getInt(key, 5)) }
    var usage by remember(api, state, interval) { mutableStateOf(emptyMap<String, LocalDocker.Usage>()) }
    LaunchedEffect(api, state, interval, busy, enabled, installing) {
        if (!enabled || busy || installing || state?.engine == null || interval == 0) return@LaunchedEffect
        while (true) {
            usage = try { api.usage(state) } catch (e: CancellationException) { throw e }
                catch (_: Exception) { emptyMap() }
            kotlinx.coroutines.delay(interval * 1000L)
        }
    }
    val summary = when {
        current.setupPending -> "请先完成当前空间的初始化"
        installing -> "正在安装 Docker · ${install?.percent}%"
        install?.failed == true -> "Docker 安装失败"
        message != null -> message.orEmpty()
        busy -> "正在检查本机 Docker…"
        state?.failure == "client" -> "客户端运行失败"
        state?.failure == "permission" -> "当前用户无权访问本机引擎"
        state?.failure == "connection" -> "本机引擎连接失败"
        state?.failure == "list" -> "容器列表读取失败"
        state?.client == null -> "本空间尚未安装 Docker 客户端"
        !connected && state.installed -> "Docker 已安装 · 本机引擎未启动"
        !connected -> "未找到本空间的 Docker 套接字"
        else -> "本机引擎运行中"
    }
    val canAct = enabled && !busy && !installing && !current.setupPending
    val resolver = LocalContext.current.contentResolver
    var pending by remember(api) { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val kind = pending
        pending = null
        if (uri == null || kind == null || state?.engine == null) return@rememberLauncherForActivityResult
        val open = { resolver.openInputStream(uri) ?: throw java.io.IOException("无法读取选择的文件") }
        if (kind == "load") {
            confirm = SpaceDialog("导入本地镜像？", "导入到「${current.title}」。已有的同名镜像标签可能更新，请仅选择可信的 Docker 镜像归档。",
                listOf(HomeAction("导入", Runnable { scope.launch { load { api.loadImage(state, open) } } })),
                dismissLabel = "取消")
        } else {
            confirm = SpaceDialog("读取 Compose 配置？", "请只选择可信的独立 YAML 文件。将在「${current.title}」解析服务清单，确认后才会启动。",
                listOf(HomeAction("读取配置", Runnable {
                    scope.launch {
                        load {
                            val project = api.preview(state, uri.toString(), open)
                            val text = buildString {
                                appendLine(current.title + "  ·  " + project.services.joinToString())
                                appendLine(project.images.joinToString())
                                project.access.forEach { appendLine(it) }
                                if (project.missing.isEmpty()) append("使用本地镜像启动或更新项目，不在线拉取。")
                                else append("请先导入缺少的镜像 " + project.missing.joinToString())
                            }
                            fun applyProject(down: Boolean) = Runnable {
                                scope.launch { load { api.apply(state, project, down, grace) } }
                            }
                            confirm = SpaceDialog("Compose 项目", text, buildList {
                                if (project.missing.isEmpty()) add(HomeAction("启动或更新", applyProject(false)))
                                if (state.containers.any { it.name.startsWith(project.name + "-") }) {
                                    add(HomeAction("停止并移除项目", Runnable {
                                        confirm = SpaceDialog("停止并移除项目？", "等待容器正常退出最多 $grace 秒，超时后强制结束。保留镜像和卷。",
                                            listOf(HomeAction("移除", applyProject(true))), dismissLabel = "取消")
                                    }))
                                }
                            }, dismissLabel = "取消")
                        }
                    }
                })), dismissLabel = "取消")
        }
    }
    LazyColumn(modifier, contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(listOfNotNull(current.system, state?.user).joinToString("  ·  "), Modifier.weight(1f),
                    style = caption, color = muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Button(onClick = current.terminal.callback::run, enabled = enabled && current.terminal.enabled) {
                    Text(current.terminal.title)
                }
                Button(onClick = {
                    DockerInstaller.dismissFailure(current.id)
                    scope.launch { load() }
                }, enabled = canAct) { Text("刷新") }
            }
        }
        item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.size(9.dp).background(if (connected && !busy) Color(0xff27a36c) else muted, CircleShape))
                        Text(summary)
                    }
                    if (install != null) {
                        if (!install.failed) {
                            Box(Modifier.fillMaxWidth().height(5.dp).background(muted.copy(alpha = .12f), CircleShape)) {
                                Box(Modifier.fillMaxHeight().fillMaxWidth(install.percent / 100f)
                                    .background(colors.primary, CircleShape))
                            }
                        }
                        Text(install.text, color = muted, style = caption)
                    }
                    if (state != null && state.client != null && !installing) {
                        DockerDetail("客户端", state.client.removePrefix("Docker version ").substringBefore(","))
                        DockerDetail("本机引擎", listOfNotNull(state.engine, state.storage).joinToString("  ·  ").ifBlank { "未连接" })
                        DockerDetail("Compose", state.compose ?: "未检测到")
                        DockerDetail("Buildx", state.buildx?.substringAfter(' ')?.substringBefore(' ') ?: "未检测到")
                        state.socket?.let { DockerDetail("套接字", it) }
                    }
                    if (!installing && !owned && !current.setupPending && !busy && !connected &&
                            (install?.failed == true || state?.installed == false)) {
                        if (DockerInstaller.supported(current.id)) {
                            Text("为「${current.title}」安装 Docker、Compose 和 Buildx。首次下载约 79 MB，安装后可手动启动引擎。",
                                color = muted, style = caption)
                            Button(onClick = { DockerInstaller.install(context, current.space) }, enabled = canAct) {
                                Text(if (install?.failed == true) "重试安装" else "安装 Docker")
                            }
                        } else {
                            Text("此发行版暂不支持快捷安装。可在本空间终端安装客户端后刷新。", color = muted, style = caption)
                        }
                    }
                    if (owned || (state?.installed == true && state.socket == null && !installing && install == null)) {
                        val action = if (owned) "停止引擎" else "启动引擎"
                        Text("兼容模式仅用于可信的本机任务。使用 VFS 存储，不提供完整的容器隔离或网桥。",
                            color = muted, style = caption)
                        Button(onClick = {
                            val note = if (owned) "将停止本空间的引擎及其运行中的任务，保留镜像和数据。"
                                else "使用空间管理员启动引擎，允许当前用户组访问本地套接字。"
                            confirm = SpaceDialog("$action？", "${current.title}  ·  $note",
                                listOf(HomeAction(action, Runnable {
                                    scope.launch {
                                        load {
                                            if (owned) SpaceEngine.stop(current.id)
                                            else SpaceEngine.start(current.space, checkNotNull(state).user)
                                        }
                                    }
                                })), dismissLabel = "取消")
                        }, enabled = canAct) { Text(action) }
                    }
                }
            }
        }
        if (connected && state.failure == null) {
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("镜像（${state.images.size}）", Modifier.weight(1f), color = muted, style = caption)
                            Button(onClick = { pending = "load"; picker.launch(arrayOf("*/*")) },
                                enabled = canAct) { Text("导入镜像") }
                            Button(onClick = { pending = "compose"; picker.launch(arrayOf("*/*")) },
                                enabled = canAct && state.compose != null) { Text("Compose 配置") }
                        }
                        if (state.images.isEmpty()) Text("先选择 Docker 导出的镜像归档，再用 Compose 配置启动服务。",
                            color = muted, style = caption)
                        state.images.forEach { ref -> Text(ref, style = caption, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                    }
                }
            }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("资源监控 · 容器主进程")
                        Text("本空间采样间隔，CPU 显示累计用时", style = caption, color = muted)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(0, 5, 15, 60).forEach { seconds ->
                                Button(enabled = interval != seconds, onClick = {
                                    interval = seconds
                                    prefs.edit().putInt(key, seconds).apply()
                                }) { Text(if (seconds == 0) "关闭" else "$seconds 秒") }
                            }
                        }
                        Text("Compose 移除项目时的退出等待时间", style = caption, color = muted)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(5, 15, 30).forEach { seconds ->
                                Button(enabled = grace != seconds, onClick = {
                                    grace = seconds
                                    prefs.edit().putInt(graceKey, seconds).apply()
                                }) { Text("$seconds 秒") }
                            }
                        }
                    }
                }
            }
            item { Text("容器（${state.containers.size}）", Modifier.padding(start = 14.dp, top = 6.dp), color = muted, style = caption) }
            if (state.containers.isEmpty()) item {
                Card(Modifier.fillMaxWidth()) { Text("本空间还没有容器", Modifier.padding(18.dp), color = muted) }
            }
            items(state.containers, key = { it.id }) { container ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val active = container.state == "running"
                        val actions = when {
                            active -> listOf("停止" to LocalDocker.Action.STOP, "重启" to LocalDocker.Action.RESTART)
                            container.state in setOf("exited", "created") -> listOf("启动" to LocalDocker.Action.START)
                            else -> emptyList()
                        }
                        DockerDetail(container.name, when (container.state) {
                            "running" -> "运行中"
                            "created" -> "已创建"
                            "exited" -> "已退出"
                            "paused" -> "已暂停"
                            else -> container.state
                        })
                        Text(container.image, style = caption, color = muted)
                        if (active && interval > 0) {
                            val sample = usage[container.id]
                            Text(if (sample == null) "暂无进程采样" else
                                "RSS ${sample.rssKiB} KiB  ·  ${sample.threads} 线程  ·  CPU ${sample.cpuMillis} ms",
                                style = caption, color = muted)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            actions.forEach { (label, op) ->
                                Button(onClick = {
                                    confirm = SpaceDialog("${label}容器？", "${current.title}  ·  ${container.name}",
                                        listOf(HomeAction(label, Runnable {
                                            scope.launch { load { api.change(state, container, op) } }
                                        })), dismissLabel = "取消")
                                }, enabled = canAct) { Text(label) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DockerDetail(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(label, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(value, Modifier.weight(1.3f, fill = false), color = MiuixTheme.colorScheme.onSurface.copy(alpha = .65f))
    }
}
