package dev.asl.ng

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.ViewTreeObserver
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import dev.asl.ng.runtime.Fusion
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.ComponentVersions
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import dev.asl.ng.runtime.SpaceDevices
import dev.asl.ng.runtime.SpaceSessions
import java.io.IOException

class MainActivity : ComponentActivity() {
    companion object {
        private val sessions = SpaceSessions<SpaceTerminal>()
        private const val EXPORT_BACKUP = 30
        private const val IMPORT_BACKUP = 31
        private const val IMPORT_DEB = 32

        @JvmStatic
        fun describeGuestOutcome(outcome: GuestExecution.Outcome): String = when (outcome.kind()) {
            GuestExecution.Kind.START_FAILED -> "启动失败"
            GuestExecution.Kind.ISOLATION_UNAVAILABLE -> "所需隔离能力不可用"
            GuestExecution.Kind.EXITED -> "已退出"
            GuestExecution.Kind.SIGNALED, GuestExecution.Kind.INTERRUPTED -> "异常中断"
            GuestExecution.Kind.STOPPED -> "已停止"
            GuestExecution.Kind.REAP_FAILED -> "进程回收失败"
        } + " · " + outcome.code()
    }

    private class SpaceTerminal(val space: LinuxSpace.Id, context: MainActivity, launch: GuestExecution) {
        var onExit: ((GuestExecution.Outcome) -> Unit)? = null
        val terminal = UbuntuTerminal(context, launch) { outcome ->
            Log.i("NGGuest", "$space $outcome")
            if (sessions.exited(space, this)) onExit?.invoke(outcome)
        }
    }

    private var attached: SpaceTerminal? = null
    private var preparing = false
    private lateinit var status: TextView
    private var selectedBackup: LinuxSpace.Backup? = null
    private var selected = 1
    private var selectedDistribution = "ubuntu"
    private val alternateImages = mapOf("debian" to "Debian 13", "fedora" to "Fedora 43")
    private val dialog = mutableStateOf<SpaceDialog?>(null)
    private val homePage = mutableStateOf(HomePage.DASHBOARD)
    private val packageWorker = mutableStateOf<Thread?>(null)
    private var packageSpace: Int? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        state?.getString("exportId")?.let { selectedBackup = LinuxSpace.Backup(it, state.getString("exportLabel")) }
        packageSpace = state?.getInt("packageSpace", -1)?.takeIf { it > 0 }
        homePage.value = state?.getString("homePage")?.let { HomePage.valueOf(it) } ?: HomePage.DASHBOARD
        selected = getPreferences(MODE_PRIVATE).getInt("selectedUbuntuSpace", 1)
        selectedDistribution = getPreferences(MODE_PRIVATE).getString("selectedDistribution", "ubuntu") ?: "ubuntu"
        if (selectedDistribution != "ubuntu") selected = 1
        showHome()
        if (state == null) {
            if (packageName == "dev.asl.ng.acceptance" && intent.getBooleanExtra("qaG2Cube", false)) {
                val activity = if (intent.getBooleanExtra("qaSecondWindow", false))
                    FusionActivity.SecondWindow::class.java else FusionActivity::class.java
                startActivity(Intent(this, activity).putExtra("space", intent.getIntExtra("qaServerSpace", selected))
                    .putExtra("title", "G2 Cube 验收")
                    .putExtra("args", arrayOf("/opt/ng-account-qa/vkcube", "--wsi", "wayland", "--c",
                        intent.getIntExtra("qaFrames", 7200).toString())))
            } else openClipboardTrial()
        }
    }

    private fun openClipboardTrial() {
        val distro = intent.getStringExtra("qaClipboardDistro") ?: return
        if (packageName != "dev.asl.ng.acceptance" || distro !in setOf("debian", "fedora")) return
        val x11 = intent.getBooleanExtra("qaClipboardX11", false)
        val displayOnly = intent.getBooleanExtra("qaDisplayOnly", false)
        val args = when {
            intent.getBooleanExtra("qaTouch", false) -> listOf("/tmp/ng-touch-gtk")
            x11 -> listOf("/usr/bin/bash", "-c", "sleep 90")
            displayOnly -> listOf("/tmp/ng-distro-x11/vkcube", "--wsi", "wayland", "--c",
                if (intent.getBooleanExtra("qaMicrophone", false)) "7200" else "240")
            else -> listOf("/usr/bin/bash", "/tmp/ng-clipboard-qa/roundtrip.sh", distro)
        }
        val command = if (intent.getBooleanExtra("qaBridgePaths", false))
            listOf("/bin/bash", "/tmp/ng-bridge-qa.sh") + args else args
        startActivity(Intent(this, FusionActivity::class.java)
            .putExtra("qaClipboardDistro", distro).putExtra("qaDisplayOnly", displayOnly)
            .putExtra("space", intent.getIntExtra("qaServerSpace", selected)).putExtra("x11", x11)
            .putExtra("title", "$distro ${if (x11) "XWayland" else "Wayland"} 剪贴板验收")
            .putExtra("args", command.toTypedArray()))
    }

    private fun select(number: Int, distribution: String = "ubuntu") {
        selected = number
        selectedDistribution = distribution
        getPreferences(MODE_PRIVATE).edit().putString("selectedDistribution", distribution).apply {
            if (distribution == "ubuntu") putInt("selectedUbuntuSpace", number)
        }.apply()
    }

    private fun begin(message: String, cancellable: Boolean = false, task: () -> Unit) {
        if (preparing) return
        preparing = true
        status.text = message
        val worker = Thread({
            try {
                task()
            } catch (failure: Exception) {
                if (failure is InterruptedException) Thread.currentThread().interrupt()
                runOnUiThread {
                    preparing = false
                    val cancelled = failure is InterruptedException ||
                        (failure is dev.asl.ng.runtime.NgFailure &&
                            failure.code() == dev.asl.ng.runtime.NgFailure.Code.INTERRUPTED)
                    val message = if (cancelled) "操作已取消，可以重试" else when (
                        (failure as? dev.asl.ng.runtime.NgFailure)?.code()
                    ) {
                        dev.asl.ng.runtime.NgFailure.Code.INVALID_SNAPSHOT -> "归档已损坏或格式不受支持"
                        dev.asl.ng.runtime.NgFailure.Code.NO_SPACE -> "可用存储不足，腾出空间后可以重试"
                        else -> failure.message
                    }
                    showHome(message)
                }
            } finally {
                val finished = Thread.currentThread()
                runOnUiThread { if (packageWorker.value === finished) packageWorker.value = null }
            }
        }, "linux-space")
        if (cancellable) packageWorker.value = worker
        worker.start()
    }

    private fun manage(success: String, cancellable: Boolean = false, task: () -> Unit) =
        begin("正在处理空间…", cancellable) {
        task()
        runOnUiThread { preparing = false; showHome(success) }
    }

    private fun choose(title: String, actions: List<HomeAction>, message: String? = null) {
        dialog.value = SpaceDialog(title, message, actions)
    }

    private fun action(title: String, enabled: Boolean = true, run: () -> Unit) =
        HomeAction(title, Runnable { if (!preparing) run() }, enabled)

    private fun showHome(message: String? = null) {
        if (isFinishing || isDestroyed) return
        dialog.value = null
        status = TextView(this).apply { text = message }
        val spaces = LinuxSpace.installedSpaces(this)
        val alternatives = alternateImages.mapValues { (distro, _) -> LinuxSpace.distribution(this, distro) }
            .filterValues { it.isReady }
        if (selectedDistribution !in alternatives && (selectedDistribution != "ubuntu" || selected !in spaces)) {
            if (spaces.isNotEmpty()) select(spaces.first())
            else alternatives.keys.firstOrNull()?.let { select(1, it) }
        }
        val space = if (selectedDistribution == "ubuntu") {
            selected.takeIf { it in spaces }?.let { LinuxSpace(this, it) }
        } else alternatives[selectedDistribution]
        val ubuntu = space?.id()?.distribution() == "ubuntu"
        val number = selected
        val title = space?.let { alternateImages[it.id().distribution()] ?: it.name(number) }
        if (space == null && homePage.value == HomePage.DASHBOARD) homePage.value = HomePage.SETUP
        val current = space?.let {
            val capabilities = it.capabilities()
            buildList {
                add(action(if (sessions.state(capabilities.id()) == SpaceSessions.State.ACTIVE) "返回终端" else "打开终端",
                    capabilities.canLaunch()) { openTerminal(it, requireNotNull(title)) })
                if (ubuntu) {
                    add(action("融合应用") { homePage.value = HomePage.APPLICATIONS })
                    add(action("KDE 桌面") { showKde(it, number) })
                }
            }
        }.orEmpty()
        val others = buildList {
            for (other in spaces.filterNot { ubuntu && it == number }) {
                add(action(LinuxSpace(this@MainActivity, other).name(other)) { select(other); showHome() })
            }
            for (distro in alternatives.keys.filterNot { it == selectedDistribution }) {
                add(action(alternateImages.getValue(distro)) { select(1, distro); showHome() })
            }
        }
        val workspaceSettings = buildList {
            if (space != null && ubuntu) {
                add(action("管理当前 Linux 空间") { showManagement(space, number) })
                add(action("初始化与修复") { initializeSpace(number) })
            }
        }
        val graphicsSettings = buildList {
            add(action("窗口分辨率与 DPI") { dialog.value = FusionDisplay.settings(this@MainActivity) { dialog.value = it } })
            add(action("共享组件版本") { showComponentVersions() })
            if (space != null) add(action("此空间的 G2 版本") { showSpaceDriver(space) })
        }
        val deviceSettings = space?.takeIf { ubuntu }?.let { target -> listOf(
            action("设备清单") { showDevices(target) },
            action("安卓宿主发现") { showHostDiscovery(target) },
            action("麦克风") { startActivity(Intent(this, MicrophoneActivity::class.java).putExtra("space", number)) },
            action("加速度计") { startActivity(Intent(this, AccelerometerActivity::class.java).putExtra("space", number)) },
        ) }.orEmpty()
        val images = listOf(action("Ubuntu 26.04 ARM64") {
            setupAccount("Ubuntu 26.04") { username -> initializeSpace(username = username) }
        }) +
            alternateImages.map { (distro, label) ->
                val pending = getPreferences(MODE_PRIVATE).getBoolean("setupPending.$distro", false)
                if (distro in alternatives && !pending) {
                    action("$label ARM64 · 已安装") { select(1, distro); showHome() }
                } else action("$label ARM64") {
                    setupAccount(label) { username -> initializeAlternate(distro, label, username) }
                }
            }
        val apps = if (ubuntu) listOf(
            action("安装本地 .deb") {
                packageSpace = number
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), IMPORT_DEB)
            },
        ) else emptyList()
        val backup = backupActions()
        val dashboard = buildList {
            if (space != null) {
                add(HomeGroup("使用空间", current))
                add(HomeGroup("空间管理", buildList {
                    if (ubuntu) {
                        add(action("管理空间") { showManagement(space, number) })
                        add(action("备份当前空间") { backupSpace(space, number) })
                    }
                    add(action("空间用户") { showSpaceUsers(space) })
                    add(action("此空间的 G2 版本") { showSpaceDriver(space) })
                    add(action("设备清单") { showDevices(space) })
                }))
            }
            add(HomeGroup("备份与恢复", backup))
            add(HomeGroup("测试空间", alternateImages.map { (distro, label) ->
                action(label) {
                    val installed = alternatives[distro]
                    if (installed == null) {
                        setupAccount(label) { name -> initializeAlternate(distro, label, name) }
                    } else {
                        select(installed.id().number(), distro)
                        showHome()
                        openTerminal(installed, label)
                    }
                }
            }))
        }
        setContentView(HomeScreen.create(this, status, homePage, title, current, others, apps, images,
            dashboard,
            listOf(
                HomeGroup("图形与窗口", graphicsSettings),
                HomeGroup("设备互通", deviceSettings),
                HomeGroup("空间用户", space?.let(::userActions).orEmpty()),
                HomeGroup("基础环境", workspaceSettings),
                HomeGroup("备份与恢复", backup),
            ),
            space?.takeIf { ubuntu },
            { app -> openFusionApp(number, app) },
            { app -> chooseFusionWindow(number, app) },
            { dialog.value }, { dialog.value = null }, { packageWorker.value != null },
            { packageWorker.value?.interrupt() },
        ))
    }

    private fun userActions(space: LinuxSpace) = listOf(
        action("默认普通用户") {
            if (sessions.state(space.id()) != SpaceSessions.State.ABSENT) {
                status.text = "请先结束该空间的终端会话再切换用户"
            } else showAccounts(space)
        },
        action("root 管理终端") {
            startActivity(Intent(this, AdminTerminalActivity::class.java)
                .putExtra("space", space.id().number())
                .putExtra("distribution", space.id().distribution()))
        },
    )

    private fun showSpaceUsers(space: LinuxSpace) = choose("空间用户", userActions(space))

    private fun setupAccount(label: String, value: String = "", invalid: Boolean = false, install: (String) -> Unit) {
        dialog.value = SpaceDialog(
            "初始化 $label", if (invalid) "用户名需以小写字母或下划线开头，可含数字和短横线。"
                else "创建此空间的默认普通用户。",
            dismissLabel = "取消",
            input = SpaceDialog.Input("Linux 用户名", value, "开始初始化") { input ->
                val name = input.trim()
                if (name.matches(Regex("[a-z_][a-z0-9_-]{0,31}"))) install(name)
                else setupAccount(label, name, true, install)
            },
        )
    }

    private fun applySetupAccount(space: LinuxSpace, username: String) {
        runOnUiThread { status.text = "正在创建 Linux 普通用户…" }
        val accounts = SpaceAccounts(space)
        if (accounts.ordinary().any { it.name() == username }) accounts.select(username)
        else accounts.createAndSelect(username)
    }

    private fun initializeAlternate(distro: String, label: String, username: String) =
        begin("正在导入 $label ARM64…", cancellable = true) {
            val preferences = getPreferences(MODE_PRIVATE)
            preferences.edit().putBoolean("setupPending.$distro", true).commit()
            val space = LinuxSpace.distribution(this, distro)
            space.prepare()
            applySetupAccount(space, username)
            preferences.edit().remove("setupPending.$distro").apply()
            runOnUiThread {
                select(space.id().number(), distro)
                preparing = false
                homePage.value = HomePage.DASHBOARD
                showHome("$label 空间已就绪")
            }
        }

    private fun initializeSpace(existing: Int? = null, username: String? = null) {
        val preferences = getPreferences(MODE_PRIVATE)
        val pending = preferences.getInt("pendingInitialization", -1)
            .takeIf { it in LinuxSpace.installedSpaces(this) }
        val resume = existing ?: pending
        if (resume != null && sessions.state(LinuxSpace(this, resume).id()) == SpaceSessions.State.ACTIVE) {
            status.text = "请先结束该空间的终端会话再初始化"
            return
        }
        begin(if (resume == null) "正在导入 Ubuntu 26.04…" else "正在准备 Ubuntu 组件…", cancellable = true) {
            val number = resume ?: LinuxSpace.createUbuntu(this).also {
                preferences.edit().putInt("pendingInitialization", it).commit()
            }
            val space = LinuxSpace(this, number)
            SpaceInitialization.apply(this, space) { line -> runOnUiThread { status.text = line } }
            if (username != null) applySetupAccount(space, username)
            if (preferences.getInt("pendingInitialization", -1) == number)
                preferences.edit().remove("pendingInitialization").apply()
            runOnUiThread {
                select(number)
                preparing = false
                homePage.value = HomePage.DASHBOARD
                showHome("Ubuntu 空间已就绪")
            }
        }
    }

    private fun openFusionApp(number: Int, app: Fusion.App) {
        if (preparing) return
        val uid = fusionAccount(number) { openFusionApp(number, app) } ?: return
        val occupied = FusionWindowRegistry.active(this)
        val matching = occupied.entries.firstOrNull { (_, window) ->
            window?.space == number && window.args == app.args()
        }
        if (matching != null && matching.value?.uid != uid) {
            status.text = "此应用仍在使用原账户，请先关闭窗口再重新打开"
            return
        }
        val slot = matching?.key ?: FusionWindowRegistry.slots.indices.firstOrNull { it !in occupied }
        if (slot == null) {
            status.text = "两个融合窗口都在使用中，请先关闭其中一个"
            return
        }
        launchFusionApp(number, app, FusionWindowRegistry.slots[slot], uid, restartTask = matching == null)
    }

    private fun chooseFusionWindow(number: Int, app: Fusion.App) {
        if (preparing) return
        val occupied = FusionWindowRegistry.active(this)
        choose(app.title(), listOf(action("打开或恢复") { openFusionApp(number, app) }) +
            FusionWindowRegistry.slots.mapIndexed { index, target ->
                action("在融合窗口 ${index + 1} 打开", index !in occupied) {
                    openFusionSlot(number, app, index, target)
                }
            })
    }

    private fun openFusionSlot(number: Int, app: Fusion.App, slot: Int, target: Class<out FusionActivity>) {
        val uid = fusionAccount(number) { openFusionSlot(number, app, slot, target) } ?: return
        if (slot in FusionWindowRegistry.active(this)) {
            status.text = "该融合窗口正在使用"
            return
        }
        launchFusionApp(number, app, target, uid, restartTask = true)
    }

    private fun fusionAccount(number: Int, retry: () -> Unit): Long? {
        val space = LinuxSpace(this, number)
        val account = runCatching { SpaceAccounts(space).selected() }.getOrNull()
        if (account != null) return account.uid()
        showAccounts(space, "融合应用使用此空间的普通用户。选择现有用户或新建后继续打开。", retry)
        return null
    }

    private fun launchFusionApp(number: Int, app: Fusion.App, target: Class<out FusionActivity>, uid: Long,
                                restartTask: Boolean) {
        status.text = ""
        val request = Intent(this, target).putExtra("space", number)
            .putExtra("title", app.title()).putExtra("x11", app.x11())
            .putExtra("args", app.args().toTypedArray())
            .putExtra("startFullscreen", true)
            .putExtra("accountUid", uid)
            .putExtra("requestedAtNanos", SystemClock.elapsedRealtimeNanos())
        // Android may keep a recents entry after an APK update without its launch extras.
        if (restartTask) request.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        startActivity(request)
    }

    private fun showManagement(space: LinuxSpace, number: Int) {
        fun requireStopped(message: String, task: () -> Unit) {
            if (sessions.state(space.id()) == SpaceSessions.State.ABSENT) task() else status.text = message
        }
        choose(space.name(number), listOf(
            action("重命名") {
                dialog.value = SpaceDialog("重命名空间", dismissLabel = "取消",
                    input = SpaceDialog.Input("空间名称", space.name(number), "保存") { name ->
                        manage("已重命名") { space.rename(name) }
                    })
            },
            action("备份") { backupSpace(space, number) },
            action("宿主发现授权") { showHostDiscovery(space) },
            action("麦克风音频终端") { startActivity(Intent(this, MicrophoneActivity::class.java).putExtra("space", number)) },
            action("加速度计终端") { startActivity(Intent(this, AccelerometerActivity::class.java).putExtra("space", number)) },
            action("设备清单") { showDevices(space) },
            action("默认普通用户") {
                requireStopped("请先结束当前终端会话，再切换默认用户") { showAccounts(space) }
            },
            action("root 管理终端") { startActivity(Intent(this, AdminTerminalActivity::class.java).putExtra("space", number)) },
            action("初始化与修复") {
                requireStopped("请先结束该空间的终端会话") {
                    begin("正在检查空间初始化…", cancellable = true) {
                        SpaceInitialization.apply(this, space) { line -> runOnUiThread { status.text = line } }
                        runOnUiThread { preparing = false; showHome("空间初始化完成") }
                    }
                }
            },
            action("共享组件版本") { showComponentVersions() },
            action("此空间的 G2 版本") { showSpaceDriver(space) },
            action("安装本地 .deb") {
                packageSpace = number
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), IMPORT_DEB)
            },
            action("删除") {
                requireStopped("请先结束该空间的终端会话") {
                    dialog.value = SpaceDialog("删除 ${space.name(number)}", "此操作会删除该空间及其文件。已有备份会保留。",
                        listOf(action("删除") { manage("已删除") { space.delete() } }), dismissLabel = "取消")
                }
            },
        ))
    }

    private fun backupSpace(space: LinuxSpace, number: Int) {
        if (sessions.state(space.id()) != SpaceSessions.State.ABSENT) {
            status.text = "请先结束该空间的会话再备份"
            return
        }
        manage("备份完成", cancellable = true) { space.backup(number) }
    }

    private fun showComponentVersions() {
        choose("共享组件版本", ComponentVersions.Component.entries.map { component ->
            action(component.label) {
                try {
                    val versions = ComponentVersions.versions(this, component)
                    choose(component.label, listOf(
                        action("安装并使用内置版本") {
                            manage("已发布 ${component.label} 版本，新会话生效") {
                                ComponentVersions.installBundled(this, component)
                            }
                        },
                        action("回退到上一版本", versions.size > 1) {
                            manage("已回退 ${component.label}，新会话生效") {
                                ComponentVersions.rollback(this, component)
                            }
                        },
                        action("回收未引用的旧 G2 版本", component == ComponentVersions.Component.G2) {
                            manage("G2 版本回收完成") { ComponentVersions.reclaimDrivers(this) }
                        },
                    ), versions.joinToString("\n").ifBlank { "尚未安装" })
                } catch (error: IOException) {
                    status.text = error.message
                }
            }
        })
    }

    private fun showSpaceDriver(space: LinuxSpace) = begin("正在读取 G2 版本…") {
        val active = ComponentVersions.selectedDriver(this, space.id())
        val versions = ComponentVersions.installedDrivers(this)
        runOnUiThread {
            preparing = false
            if (isFinishing || isDestroyed) return@runOnUiThread
            choose("此空间的 G2 版本", (listOf<String?>(null) + versions).map { version ->
                val label = version ?: "跟随共享默认版本"
                action(if (version == active) "$label · 已选" else label) {
                    manage("G2 版本选择已保存，新会话生效") {
                        ComponentVersions.selectDriver(this, space.id(), version)
                    }
                }
            })
        }
    }

    private fun showDevices(space: LinuxSpace) {
        val rows = SpaceDevices.get(this).discover(space).map { device ->
            val label = if (device.kind() == SpaceDevices.Kind.MICROPHONE) "麦克风" else "加速度计"
            val access = when (device.access()) {
                SpaceDevices.Access.UNAVAILABLE -> "不可用"
                SpaceDevices.Access.UNAUTHORIZED -> "当前空间未授权"
                SpaceDevices.Access.AVAILABLE -> "可用"
                SpaceDevices.Access.IN_USE -> "当前空间使用中"
                SpaceDevices.Access.BUSY -> "其他空间占用中"
            }
            (listOf("$label · $access", device.format()) + device.devices().map { it.name() }).joinToString("\n")
        }
        dialog.value = SpaceDialog("设备清单", rows.joinToString("\n\n"), dismissLabel = "关闭")
    }

    private fun showHostDiscovery(space: LinuxSpace) {
        val host = space.hostInfo()
        val message = host.map {
            "${it.manufacturer()} ${it.model()}\nAndroid ${it.androidVersion()} · SDK ${it.sdk()}\n" +
                if (it.usbHost()) "支持 USB Host" else "无 USB Host"
        }.orElse("未授权。授权后，本空间可以查询 Android 宿主的型号和系统版本。")
        choose("宿主发现授权", listOf(action(if (host.isPresent) "撤销授权" else "允许查询") {
            try {
                space.setHostDiscoveryAuthorized(host.isEmpty)
                showHostDiscovery(space)
            } catch (error: IOException) {
                status.text = "无法更新宿主发现授权 · ${error.message}"
            }
        }), message)
    }

    private fun showAccounts(space: LinuxSpace, message: String? = null, afterSelection: (() -> Unit)? = null) {
        val accounts = SpaceAccounts(space)
        fun changeAccount(success: String, change: () -> Unit) = begin("正在设置默认用户…") {
            change()
            runOnUiThread {
                preparing = false
                showHome(success)
                if (!isFinishing && !isDestroyed) afterSelection?.invoke()
            }
        }
        try {
            val selectedName = runCatching { accounts.selected()?.name() }.getOrNull()
            val choices = accounts.ordinary().map { user ->
                val selectedLabel = if (user.name() == selectedName) " · 已选" else ""
                action("${user.name()} · UID ${user.uid()}$selectedLabel") {
                    changeAccount("已选择 ${user.name()}") { accounts.select(user.name()) }
                }
            }
            choose("默认普通用户", choices + action("新建普通用户") {
                dialog.value = SpaceDialog("新建普通用户", dismissLabel = "取消",
                    input = SpaceDialog.Input("输入 Linux 用户名", "", "新建") { value ->
                        val name = value.trim()
                        changeAccount("默认用户已设为 $name") { accounts.createAndSelect(name) }
                    })
            }, message)
        } catch (failure: IOException) {
            status.text = "无法读取 Linux 用户 · ${failure.message}"
        }
    }

    private fun showKde(space: LinuxSpace, number: Int) {
        try {
            val ready = KdeInstallation.ready(space)
            val launch = action(if (ready) "打开桌面" else "安装桌面组件") {
                if (ready) {
                    KdeDesktopActivity.open(this, number, status)
                } else begin("准备安装 KDE 桌面组件…", cancellable = true) {
                    KdeInstallation.install(this, space) { line -> runOnUiThread { status.text = line } }
                    runOnUiThread {
                        preparing = false
                        if (!isFinishing && !isDestroyed) {
                            status.text = "KDE 桌面组件已安装"
                            KdeDesktopActivity.open(this, number, status)
                        }
                    }
                }
            }
            choose("KDE 桌面", listOf(launch), if (ready) "断开桌面显示后，会话和桌面内的任务继续运行。"
                else "按需安装 KDE Plasma、系统设置、声音与配套组件。")
        } catch (error: IOException) {
            status.text = "无法检查 KDE 桌面组件 · ${error.message}"
        }
    }

    private fun backupActions(): List<HomeAction> {
        val backups = LinuxSpace.backups(this)
        return listOf(
            action("从备份恢复", backups.isNotEmpty()) {
                choose("恢复为新空间", backups.map { backup ->
                    action(backup.label()) { manage("恢复完成", cancellable = true) {
                        val number = LinuxSpace.restore(this, backup)
                        runOnUiThread { select(number) }
                    } }
                })
            },
            action("导出备份到文件", backups.isNotEmpty()) {
                choose("选择要导出的备份", backups.map { backup ->
                    action(backup.label()) {
                        selectedBackup = backup
                        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT)
                            .addCategory(Intent.CATEGORY_OPENABLE).setType("application/gzip")
                            .putExtra(Intent.EXTRA_TITLE, "Ubuntu-${backup.id()}.tar.gz"), EXPORT_BACKUP)
                    }
                })
            },
            action("从文件恢复") {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), IMPORT_BACKUP)
            },
        )
    }

    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        state.putString("homePage", homePage.value.name)
        selectedBackup?.let { state.putString("exportId", it.id()); state.putString("exportLabel", it.label()) }
        packageSpace?.let { state.putInt("packageSpace", it) }
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        val backup = selectedBackup
        val number = packageSpace
        if (request == EXPORT_BACKUP) selectedBackup = null
        if (request == IMPORT_DEB) packageSpace = null
        if (result != RESULT_OK) return
        val uri = data?.data ?: return
        if (request == IMPORT_DEB && number != null) {
            begin("正在安装本地软件包…", cancellable = true) {
                val space = LinuxSpace(this, number)
                UbuntuPackages.transact(this, space, { line -> runOnUiThread { status.text = line } }) {
                    val directory = space.guestPath("/var/cache/asl-packages").toPath()
                    java.nio.file.Files.createDirectories(directory)
                    val pending = java.nio.file.Files.createTempFile(directory, "local-", ".deb")
                    val guestFile = "/var/cache/asl-packages/${pending.fileName}"
                    try {
                        val input = contentResolver.openInputStream(uri) ?: throw IOException("无法打开所选软件包")
                        input.use { java.nio.file.Files.copy(it, pending, java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
                        run(listOf("/usr/bin/dpkg-deb", "--info", guestFile))
                        refresh()
                        install(listOf(guestFile))
                    } finally {
                        java.nio.file.Files.deleteIfExists(pending)
                    }
                }
                runOnUiThread { preparing = false; showHome("本地软件包安装完成") }
            }
        } else if (request == EXPORT_BACKUP && backup != null) {
            manage("备份已导出") { LinuxSpace.exportBackup(this, backup, uri) }
        } else if (request == IMPORT_BACKUP) {
            manage("已从文件恢复", cancellable = true) {
                val number = LinuxSpace.restoreDocument(this, uri)
                runOnUiThread { select(number) }
            }
        }
    }

    private fun openTerminal(space: LinuxSpace, label: String) {
        if (preparing) return
        val started = SystemClock.elapsedRealtimeNanos()
        val id = space.id()
        if (sessions.state(id) == SpaceSessions.State.STOPPING) {
            status.text = "正在结束会话，请稍后重试"
            return
        }
        sessions.find(id)?.let { attachTerminal(label, it, started, true); return }
        begin("正在打开 $label 终端…") {
            val launch = try {
                space.prepare()
                GuestExecution.prepare(this, SpaceAccounts(space).launch())
            } catch (error: Exception) {
                Log.e("NGGuest", "$id START_FAILED", error)
                throw IOException("终端启动失败 · ${error.message}", error)
            }
            runOnUiThread {
                preparing = false
                if (isFinishing || isDestroyed || sessions.state(id) == SpaceSessions.State.STOPPING) {
                    launch.discard()
                    if (!isFinishing && !isDestroyed) status.text = "正在结束会话，请稍后重试"
                    return@runOnUiThread
                }
                val existing = sessions.find(id)
                if (existing != null) launch.discard()
                val entry = existing ?: sessions.getOrCreate(id) { SpaceTerminal(id, this, launch) }
                attachTerminal(label, entry, started, existing != null)
            }
        }
    }

    private fun attachTerminal(label: String, entry: SpaceTerminal, started: Long, reconnect: Boolean) {
        attached = entry
        entry.onExit = { outcome -> detachTerminal(); showHome("$label 终端${describeGuestOutcome(outcome)}") }
        entry.terminal.attach(this) {}
        val view = entry.terminal.view
        if (packageName == "dev.asl.ng.acceptance") {
            view.viewTreeObserver.addOnDrawListener(object : ViewTreeObserver.OnDrawListener {
                private var recorded = false
                override fun onDraw() {
                    if (recorded || entry.terminal.transcript().isBlank()) return
                    recorded = true
                    Log.i("NGReconnect", "${if (reconnect) "reconnect" else "first"},${entry.space.number()}," +
                        (SystemClock.elapsedRealtimeNanos() - started) / 1000)
                    view.post { if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnDrawListener(this) }
                }
            })
        }
        setContentView(HomeScreen.terminal(this, view, ::returnFromTerminal) {
            if (sessions.requestStop(entry.space, entry)) {
                returnFromTerminal()
                entry.terminal.close()
            }
        })
    }

    private fun detachTerminal() {
        attached?.let { it.onExit = null; it.terminal.detach() }
        attached = null
    }

    private fun returnFromTerminal() {
        val view = attached?.terminal?.view ?: return
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(view.windowToken, 0)
        detachTerminal()
        showHome()
    }

    override fun onBackPressed() {
        if (attached == null) super.onBackPressed() else returnFromTerminal()
    }

    override fun onDestroy() {
        detachTerminal()
        super.onDestroy()
    }
}
