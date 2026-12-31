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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import dev.asl.ng.runtime.Fusion
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.ComponentVersions
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import dev.asl.ng.runtime.SpaceDevices
import dev.asl.ng.runtime.SpaceSessions
import dev.asl.ng.runtime.SpaceServices
import dev.asl.components.docker.SpaceEngine
import java.io.IOException

class MainActivity : ComponentActivity() {
    companion object {
        private val sessions = SpaceSessions<SpaceTerminal>()
        private const val EXPORT_BACKUP = 30
        private const val IMPORT_BACKUP = 31
        private const val IMPORT_DEB = 32
        private const val APPLICATIONS_SPACE = "applicationsForSpace"

        fun applicationsIntent(window: FusionActivity): Intent =
            Intent(window, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(APPLICATIONS_SPACE, window.intent.getIntExtra("space", -1))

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

    private class SpaceTerminal(val space: LinuxSpace.Id, context: MainActivity, launch: GuestExecution, events: SpaceEvents) {
        // 终端可以跨页面重连。通知跟随 PTY 本身，不持有已断开的 Activity。
        private val app = context.applicationContext
        private val notice = BackgroundTask("终端")
        val exited = java.util.concurrent.CountDownLatch(1)
        var onExit: ((GuestExecution.Outcome) -> Unit)? = null
        val terminal = UbuntuTerminal(context, launch) { outcome ->
            notice.set(app, false)
            events.close()
            Log.i("NGGuest", "$space $outcome")
            val removed = sessions.exited(space, this)
            exited.countDown()
            if (removed) onExit?.invoke(outcome)
        }

        fun displayVisible(visible: Boolean) {
            notice.set(app, !visible && sessions.find(space) === this && sessions.state(space) == SpaceSessions.State.ACTIVE)
        }
    }

    private var attached: SpaceTerminal? = null
    private var displayStarted = false
    private val taskNotice = BackgroundTask("空间任务")
    private var spaceWorker: Thread? = null
    private var installation by mutableStateOf<Installation?>(null)

    private fun installLine(line: String) {
        runOnUiThread { installation?.output?.append(line) }
    }

    private fun imageObserver() = object : dev.asl.ng.runtime.GuestImages.Progress {
        private var next = 0L
        override fun accept(percent: Int) = imageProgress(percent)
        override fun bytes(current: Long, total: Long, cached: Boolean) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now < next && current != total) return
            next = now + 200
            val label = if (cached) "校验缓存" else "下载镜像"
            val text = String.format(java.util.Locale.ROOT, "%s  %d%%  ·  %.1f / %.1f MiB",
                label, current * 100 / total, current / 1048576.0, total / 1048576.0)
            runOnUiThread { installation?.output?.updateProgress(text) }
        }
        override fun entries(count: Int) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (count != 1 && now < next) return
            next = now + 250
            runOnUiThread { installation?.output?.updateProgress("正在导入 · 已读取 $count 个条目") }
        }
    }

    private fun imageProgress(percent: Int) {
        runOnUiThread {
            installation = installation?.copy(download = percent)
            if (percent == 100) installStage("导入系统镜像")
        }
    }

    private fun installStage(name: String) {
        runOnUiThread {
            installation = installation?.copy(active = name)
            installation?.output?.append("> $name")
        }
    }

    private var preparing by mutableStateOf(false)
    private val dashboardGrid = androidx.compose.foundation.lazy.grid.LazyGridState()
    private var currentCards: List<HomeSpace> = emptyList()
    private lateinit var status: TextView
    private var selectedBackup: LinuxSpace.Backup? = null
    private var selected = 1
    private var selectedDistribution = "ubuntu"
    private val alternateImages = mapOf("debian" to "Debian 13", "fedora" to "Fedora 43",
        "ubuntu24" to "Ubuntu 24.04", "debian12" to "Debian 12",
        "arch" to "Arch Linux ARM", "suse" to "openSUSE Tumbleweed",
        "kali" to "Kali Linux Rolling", "void" to "Void Linux Rolling",
        "rockylinux" to "Rocky Linux 9", "almalinux" to "AlmaLinux 9", "alpine" to "Alpine Linux 3.25",
        "chimera" to "Chimera Linux 20261103", "gentoo" to "Gentoo OpenRC 20261227", "openwrt" to "OpenWrt 24.10.5")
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
        if (state == null) selectApplications(intent)
        showHome()
        if (state == null) {
            if (isAcceptancePackage && intent.getBooleanExtra("qaG2Cube", false)) {
                val activity = if (intent.getBooleanExtra("qaSecondWindow", false))
                    FusionActivity.SecondWindow::class.java else FusionActivity::class.java
                startActivity(Intent(this, activity).putExtra("space", intent.getIntExtra("qaServerSpace", selected))
                    .putExtra("title", "G2 Cube 验收")
                    .putExtra("qaUseSpaceDriver", intent.getBooleanExtra("qaUseSpaceDriver", false))
                    .putExtra("args", arrayOf("/opt/ng-account-qa/vkcube", "--wsi", "wayland", "--c",
                        intent.getIntExtra("qaFrames", 7200).toString())))
            } else openClipboardTrial()
        }
    }

    // 融合窗口在独立任务中，唤回主任务时可能停在设置页、其他空间或终端。
    // 只接受仍有窗口的空间，不中断初始化、正在处理的请求和已连接的终端进程。
    private fun selectApplications(request: Intent): Boolean {
        val number = request.getIntExtra(APPLICATIONS_SPACE, -1)
        if (number <= 0 || preparing || installation != null || dialog.value != null) return false
        if (FusionWindowRegistry.active(this).values.none { it?.space == number }) return false
        select(number)
        homePage.value = HomePage.APPLICATIONS
        return true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (selectApplications(intent)) {
            if (attached != null) returnFromTerminal() else showHome()
        }
    }

    private fun openClipboardTrial() {
        val distro = intent.getStringExtra("qaClipboardDistro") ?: return
        if (!isAcceptancePackage || distro !in setOf("debian", "fedora")) return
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
            .putExtra("qaUseSpaceDriver", intent.getBooleanExtra("qaUseSpaceDriver", false))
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

    override fun onStart() {
        super.onStart()
        displayStarted = true
        attached?.displayVisible(true)
        taskNotice.set(this, false)
    }

    override fun onStop() {
        displayStarted = false
        attached?.displayVisible(false)
        taskNotice.set(this, spaceWorker != null)
        super.onStop()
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
                    installation?.output?.append("! " + (message ?: "初始化失败"))
                    installation = installation?.copy(error = message ?: "初始化失败")
                    showHome(message)
                }
            } finally {
                val finished = Thread.currentThread()
                runOnUiThread {
                    if (packageWorker.value === finished) packageWorker.value = null
                    // 启动空间完成后可能立即接着准备终端，旧任务的回调不能撤销后一个任务。
                    if (spaceWorker === finished) {
                        spaceWorker = null
                        taskNotice.set(this, false)
                    }
                }
            }
        }, "linux-space")
        if (cancellable) packageWorker.value = worker
        spaceWorker = worker
        taskNotice.set(this, !displayStarted)
        worker.start()
    }

    private fun manage(success: String, cancellable: Boolean = false, task: () -> Unit) =
        begin("正在处理空间…", cancellable) {
        task()
        runOnUiThread { preparing = false; showHome(success) }
    }

    internal var menuPoint = androidx.compose.ui.unit.IntOffset.Zero
        private set

    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
            menuPoint = androidx.compose.ui.unit.IntOffset(event.x.toInt(), event.y.toInt())
        }
        return super.dispatchTouchEvent(event)
    }

    private fun choose(title: String, actions: List<HomeAction>, message: String? = null) {
        dialog.value = SpaceDialog(title, message, actions, anchor = if (message != null && title == "安装 KDE 桌面") null else menuPoint)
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
        if (space == null && homePage.value != HomePage.SETTINGS) homePage.value = HomePage.SETUP
        val windows = FusionWindowRegistry.active(this, withDesktop = true)
        val cards = (spaces.map { LinuxSpace(this, it) } + alternatives.values).map { target ->
            val id = target.id()
            val system = alternateImages[id.distribution()] ?: "Ubuntu 26.04"
            val name = spaceTitle(target)
            val state = sessions.state(id)
            val isUbuntu = id.distribution() == "ubuntu"
            val incomplete = setupPending(id)
            val terminalState = when (state) {
                SpaceSessions.State.ACTIVE -> "终端"
                SpaceSessions.State.STOPPING -> "空间停止中"
                else -> null
            }
            fun activate() {
                if (preparing) return
                if (space?.id() != id) {
                    select(id.number(), id.distribution())
                    showHome()
                }
            }
            HomeSpace(target, name, system, terminalState, ::activate,
                { if (!preparing) showManagement(target, id.number()) },
                action(when {
                    incomplete -> "继续初始化"
                    state == SpaceSessions.State.ACTIVE -> "返回终端"
                    else -> "打开终端"
                },
                    state != SpaceSessions.State.STOPPING) {
                    activate()
                    if (incomplete) openTerminal(target, name)
                    else startSpace(target) { openTerminal(target, name) }
                },
                if (id.distribution() == "openwrt" && !incomplete) action("启动空间") {
                    activate()
                    startSpace(target) { showHome() }
                } else if (!incomplete) action("桌面") {
                    activate()
                    showDesktops(target)
                } else null,
                incomplete, windows,
            )
        }
        val counts = cards.groupingBy { it.title }.eachCount()
        currentCards = cards.map {
            if (counts.getValue(it.title) > 1) it.copy(title = "${it.title}  #${it.id.number()}") else it
        }.sortedWith(compareByDescending<HomeSpace> { it.id == space?.id() }
            .thenByDescending { it.state.isNotBlank() || SpaceEngine.owns(it.id) }
            .thenByDescending { it.id.distribution() != "ubuntu" }
            .thenByDescending { it.id.number() })
        BackgroundTask.observeSpaces(applicationContext, currentCards.map { it.id }.toSet())
        val current = currentCards.firstOrNull { it.id == space?.id() }
        val workspaceSettings = space?.let { target ->
            listOf(action("初始化与修复") {
                if (spaceInUse(target)) status.text = "请先结束该空间的终端、应用、桌面和 Docker 引擎"
                else if (resumeSetupIfNeeded(target)) return@action
                else if (ubuntu && KdeInstallation.ready(target)) {
                    manage("中文和桌面组件已修复，重新进入桌面后生效", cancellable = true) {
                        KdeInstallation.repairLanguage(this, target) { line -> runOnUiThread { status.text = line } }
                    }
                } else if (ubuntu) initializeSpace(number)
                else manage("基础环境已检查") { target.prepare() }
            })
        }.orEmpty()
        val graphicsSettings = buildList {
            // NG 自动校验和准备共享组件，手动回退只用于独立验收。
            if (isAcceptancePackage) add(action("XWayland 维护") { showXWaylandMaintenance() })
        }
        val deviceTests = space?.takeIf { isAcceptancePackage }?.let { target ->
            fun openDevice(type: Class<*>) {
                startActivity(Intent(this, type).putExtra("space", number)
                    .putExtra("distribution", target.id().distribution()))
            }
            listOf(
                action("测试音频输出") { showAudioOutput(target) },
                action("麦克风录放终端") { openDevice(MicrophoneActivity::class.java) },
                action("加速度计终端") { openDevice(AccelerometerActivity::class.java) },
            )
        }.orEmpty()
        val images = listOf("ubuntu" to action("Ubuntu 26.04") {
            val pending = getPreferences(MODE_PRIVATE).getInt("pendingInitialization", -1)
            if (pending !in spaces || !resumeSetupIfNeeded(LinuxSpace(this, pending))) {
                setupAccount("Ubuntu 26.04") { name, password -> initializeSpace(username = name, password = password) }
            }
        }) +
            alternateImages.map { (distro, label) ->
                val pending = getPreferences(MODE_PRIVATE).getBoolean("setupPending.$distro", false)
                distro to if (distro in alternatives && !pending) {
                    action("$label · 已安装") { select(1, distro); homePage.value = HomePage.DASHBOARD; showHome() }
                } else action(label) {
                    if (!pending || distro !in alternatives ||
                        !resumeSetupIfNeeded(LinuxSpace.distribution(this, distro))) {
                        setupAccount(label) { name, password -> initializeAlternate(distro, label, name, password) }
                    }
                }
            }
        val apps = if (ubuntu) listOf(
            action("安装本地 .deb") {
                packageSpace = number
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), IMPORT_DEB)
            },
        ) else emptyList()
        val restore = backupActions()
        val backup = buildList {
            if (space != null) add(action("备份当前空间", ubuntu && !setupPending(space.id())) {
                if (spaceInUse(space)) status.text = "请先结束当前空间的会话"
                else backupSpace(space, number)
            })
            addAll(restore)
        }
        setContentView(HomeScreen.create(this, status, homePage, current, currentCards, dashboardGrid,
            apps, images, backup, restore,
            listOf(
                HomeGroup("设备互通", space?.let { target ->
                    listOf(action("设备清单") { showDevices(target) })
                }.orEmpty()),
                HomeGroup("开发调试", space?.let { target ->
                    buildList {
                        add(action("查看宿主信息") { showHostDiscovery(target) })
                        // 旧版可能已经启用软件 TPM。保留一次停用入口，避免后台继续启动却无法关闭。
                        if (!isAcceptancePackage && devicePrefs(target).getBoolean("tpm", false)) {
                            add(action("停用旧版软件 TPM 2.0") {
                                manage("软件 TPM 2.0 已停用") { SoftwareTpm.configure(this@MainActivity, target, false) }
                            })
                        }
                    }
                }.orEmpty()),
                HomeGroup("图形渲染", graphicsSettings),
                HomeGroup("空间用户", space?.let(::userActions).orEmpty()),
                HomeGroup("基础环境", workspaceSettings),
                HomeGroup("备份与恢复", backup),
                HomeGroup("设备测试", deviceTests),
            ),
            { app -> openFusionApp(number, app) },
            { app -> chooseFusionWindow(number, app) },
            { dialog.value }, { dialog.value = null }, { preparing }, { packageWorker.value != null },
            { packageWorker.value?.interrupt() },
            { installation }, { installation = null; homePage.value = HomePage.SETUP },
        ))
    }

    private fun userActions(space: LinuxSpace) = listOf(
        action("默认普通用户") {
            if (spaceInUse(space)) {
                status.text = "请先结束该空间的会话再切换用户"
            } else showAccounts(space)
        },
        action("root 管理终端") {
            startSpace(space, asRoot = true) { startActivity(Intent(this, AdminTerminalActivity::class.java)
                .putExtra("space", space.id().number())
                .putExtra("distribution", space.id().distribution())) }
        },
    )

    // Only an interrupted first install must finish selecting a user. Existing
    // imported and explicitly root-managed spaces keep their current policy.
    private fun setupPending(id: LinuxSpace.Id): Boolean {
        val prefs = getPreferences(MODE_PRIVATE)
        return if (id.distribution() == "ubuntu") prefs.getInt("pendingInitialization", -1) == id.number()
            else prefs.getBoolean("setupPending.${id.distribution()}", false)
    }

    private fun resumeSetupIfNeeded(space: LinuxSpace): Boolean {
        val id = space.id()
        if (!setupPending(id)) return false
        val distro = id.distribution()
        val ubuntu = distro == "ubuntu"
        if (spaceInUse(space)) {
            status.text = "请先结束该空间的会话，再继续初始化"
            return true
        }
        val label = alternateImages[distro] ?: "Ubuntu 26.04"
        val accounts = SpaceAccounts(space)
        val unfinished = runCatching { accounts.unfinished().firstOrNull() }.getOrNull()
        fun resume() {
            if (ubuntu) initializeSpace(id.number())
            else initializeAlternate(distro, label, null, null)
        }
        when {
            runCatching { accounts.selected() }.getOrNull() != null -> resume()
            unfinished != null -> {
                dialog.value = SpaceDialog("继续初始化 $label", "上次创建账号时中断，请重新输入密码。",
                    setup = true, resumeName = unfinished.name(), dismissLabel = "取消", account = { name, password ->
                        if (ubuntu) initializeSpace(id.number(), name, password)
                        else initializeAlternate(distro, label, name, password)
                    })
            }
            runCatching { accounts.ordinary().any { distro != "arch" || it.name() != "alarm" } }.getOrDefault(false) ->
                showAccounts(space, "上次初始化未完成，请选择普通用户或新建账号后继续。", ::resume)
            else -> setupAccount(label) { name, password ->
                if (ubuntu) initializeSpace(id.number(), name, password)
                else initializeAlternate(distro, label, name, password)
            }
        }
        return true
    }

    private fun setupAccount(label: String, install: (String, String) -> Unit) {
        dialog.value = SpaceDialog("初始化 $label", "为此空间创建普通用户。终端和应用将使用这个账号。",
            setup = true, dismissLabel = "取消", account = install)
    }

    private fun applySetupAccount(space: LinuxSpace, username: String, password: String, admin: Boolean = true) {
        installStage("创建普通用户")
        // 未安装 sudo 时不自动加入其他管理工具使用的组。
        SpaceAccounts(space).createAndSelect(username, password, admin)
    }

    private fun initializeAlternate(distro: String, label: String, username: String?, password: String?) {
        installation = Installation(label, listOf("下载并校验镜像", "导入系统镜像", "安装基础软件包", "创建普通用户"))
        begin("正在导入 $label ARM64…", cancellable = true) {
            val preferences = getPreferences(MODE_PRIVATE)
            check(preferences.edit().putBoolean("setupPending.$distro", true).commit()) { "无法保存新空间的初始化进度" }
            val space = LinuxSpace.distribution(this, distro)
            space.prepare(imageObserver())
            installStage("安装基础软件包")
            val admin = BaseTools.install(space, ::installLine)
            if (username != null) applySetupAccount(space, username, requireNotNull(password), admin)
            checkNotNull(SpaceAccounts(space).selected()) { "尚未选择普通用户，请继续初始化" }
            check(preferences.edit().remove("setupPending.$distro").commit()) { "无法保存空间的初始化结果" }
            runOnUiThread {
                select(space.id().number(), distro)
                installation = null
                preparing = false
                homePage.value = HomePage.DASHBOARD
                showHome("$label 空间已就绪")
            }
        }
    }

    private fun initializeSpace(existing: Int? = null, username: String? = null, password: String? = null) {
        val preferences = getPreferences(MODE_PRIVATE)
        val pending = preferences.getInt("pendingInitialization", -1)
            .takeIf { it in LinuxSpace.installedSpaces(this) }
        val resume = existing ?: pending
        if (resume != null && sessions.state(LinuxSpace(this, resume).id()) == SpaceSessions.State.ACTIVE) {
            status.text = "请先结束该空间的终端会话再初始化"
            return
        }
        installation = Installation("Ubuntu 26.04", listOf(
            *if (resume == null) arrayOf("下载并校验镜像", "导入系统镜像") else arrayOf("检查已有空间"),
            "准备共享组件", "更新软件源", "安装基础软件包", "配置中文、字体和时区", "创建普通用户"))
        begin(if (resume == null) "正在导入 Ubuntu 26.04…" else "正在准备 Ubuntu 组件…", cancellable = true) {
            val number = resume ?: LinuxSpace.createUbuntu(this, {
                preferences.edit().putInt("pendingInitialization", it).commit()
            }, imageObserver())
            val space = LinuxSpace(this, number)
            installStage("准备共享组件")
            SpaceInitialization.apply(this, space, ::installLine, ::installStage)
            if (username != null) applySetupAccount(space, username, requireNotNull(password))
            if (preferences.getInt("pendingInitialization", -1) == number) {
                checkNotNull(SpaceAccounts(space).selected()) { "尚未选择普通用户，请继续初始化" }
                check(preferences.edit().remove("pendingInitialization").commit()) { "无法保存空间的初始化结果" }
            }
            runOnUiThread {
                select(number)
                installation = null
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
        val space = LinuxSpace(this, number)
        val request = Intent(this, target).putExtra("space", number)
            .putExtra("desktopId", app.id())
            .putExtra("graphicsOverride", devicePrefs(space).getString("graphics.${app.id()}", "default"))
            .putExtra("title", app.title()).putExtra("x11", app.x11())
            .putExtra("args", app.args().toTypedArray())
            .putExtra("accountUid", uid)
            .putExtra("requestedAtNanos", SystemClock.elapsedRealtimeNanos())
        // Android may keep a recents entry after an APK update without its launch extras.
        if (restartTask) request.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        startSpace(space) { startActivity(request) }
    }

    private fun spaceTitle(space: LinuxSpace): String {
        val id = space.id()
        val name = space.name(id.number())
        return if (id.distribution() != "ubuntu" && name == id.distribution().replaceFirstChar { it.uppercase() } + " 1")
            alternateImages.getValue(id.distribution()) else name
    }

    private fun spaceInUse(space: LinuxSpace): Boolean {
        if (SpaceServices.forSpace(space.id()).active.value.isNotEmpty()) return true
        if (SpaceEngine.owns(space.id()) || dev.asl.components.docker.DockerInstaller.installing(space.id())) return true
        if (sessions.state(space.id()) != SpaceSessions.State.ABSENT) return true
        return FusionWindowRegistry.active(this, withDesktop = true).values.any { it == null || it.id == space.id() }
    }

    private fun showManagement(space: LinuxSpace, number: Int) {
        val title = spaceTitle(space)
        val id = space.id()
        val ubuntu = id.distribution() == "ubuntu"
        fun requireStopped(task: () -> Unit) {
            if (spaceInUse(space)) status.text = "请先结束「$title」的终端、应用、桌面和 Docker 引擎"
            else task()
        }
        val choices = buildList {
            // 从目标卡片读取实时状态，长按非当前空间时也只停止该空间。
            if (sessions.state(id) == SpaceSessions.State.ACTIVE || SpaceServices.forSpace(id).active.value.isNotEmpty()) {
                add(action("停止空间", sessions.state(id) != SpaceSessions.State.STOPPING) { stopSpace(space) })
            }
            add(action("重命名") {
                dialog.value = SpaceDialog("重命名空间", dismissLabel = "取消",
                    input = SpaceDialog.Input("空间名称", title, "保存") { name ->
                        manage("已重命名") { space.rename(name) }
                    })
            })
            add(action("主机名") {
                dialog.value = SpaceDialog("空间主机名",
                    "默认使用 ${space.defaultHostname()}。可填英文字母、数字和连字符，留空恢复默认。重启空间后生效。",
                    dismissLabel = "取消", input = SpaceDialog.Input("自动", space.hostname(), "保存") { value ->
                        manage("主机名已保存，重启空间后生效") { space.setHostname(value) }
                    })
            })
            add(action("备份", ubuntu && !setupPending(id)) { requireStopped { backupSpace(space, number) } })
            add(action("删除") {
                requireStopped {
                    dialog.value = SpaceDialog("删除「$title」？", "该空间内的用户、软件和文件将被删除。已有备份、其他空间和共享组件将保留。",
                        listOf(action("删除") { requireStopped { manage("已删除 $title") {
                            SoftwareTpm.configure(this@MainActivity, space, false)
                            space.delete()
                            if (id.distribution() == "ubuntu") FusionChrome.clear(this@MainActivity, id.number())
                            FileAssociations.clear(this@MainActivity, space)
                            devicePrefs(space).edit().clear().apply()
                            java.io.File(noBackupFilesDir, "renderer-${id.distribution()}-${id.number()}").delete()
                            val preferences = getPreferences(MODE_PRIVATE)
                            if (ubuntu && preferences.getInt("pendingInitialization", -1) == number)
                                preferences.edit().remove("pendingInitialization").apply()
                            if (!ubuntu) preferences.edit().remove("setupPending.${id.distribution()}").apply()
                            runOnUiThread { homePage.value = HomePage.DASHBOARD }
                        } } }), dismissLabel = "取消")
                }
            })
        }
        choose(title, choices)
    }

    private fun backupSpace(space: LinuxSpace, number: Int) {
        if (setupPending(space.id())) {
            status.text = "请先完成空间初始化再备份"
            return
        }
        if (spaceInUse(space)) {
            status.text = "请先结束该空间的终端、应用、桌面和 Docker 引擎再备份"
            return
        }
        manage("备份完成", cancellable = true) { space.backup(number) }
    }

    private fun showXWaylandMaintenance() {
        val component = ComponentVersions.Component.XWAYLAND
        try {
            val versions = ComponentVersions.versions(this, component)
            choose(component.label, listOf(
                action("重新安装内置组件") {
                    manage("XWayland 已更新，新会话生效") { ComponentVersions.installBundled(this, component) }
                },
                action("回退到上一版本", versions.size > 1) {
                    manage("已回退 XWayland，新会话生效") { ComponentVersions.rollback(this, component) }
                },
            ))
        } catch (error: IOException) {
            status.text = error.message
        }
    }

    private fun showAudioOutput(space: LinuxSpace) {
        val sample = "/usr/share/sounds/freedesktop/stereo/audio-test-signal.oga"
        val available = space.hasExecutable("/usr/bin/paplay") && space.guestPath(sample).isFile
        dialog.value = SpaceDialog(
            "Linux 音频输出",
            if (available) "使用 Android 当前的扬声器或音频设备播放。可在这里测试当前空间的输出。"
            else "当前空间缺少 PulseAudio 播放工具或测试音，暂时无法播放测试音。",
            actions = listOf(action("播放测试音", available) {
                dialog.value = null
                manage("测试音已送到安卓音频输出") {
                    SpaceAudio(this, space, true).use { audio ->
                        val server = audio.start()
                        space.startCommand(listOf("/usr/bin/paplay", sample), mapOf("PULSE_SERVER" to server)).use { command ->
                            val diagnostics = command.output().bufferedReader().readText().trim()
                            if (!command.await().succeeded())
                                throw java.io.IOException(diagnostics.ifEmpty { "Linux 音频播放失败" })
                        }
                    }
                }
            }),
        )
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
        dialog.value = SpaceDialog("安卓宿主信息", message, dismissLabel = "关闭")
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
            val incomplete = accounts.unfinished().map { user ->
                action("继续创建 ${user.name()}") {
                    dialog.value = SpaceDialog("继续创建普通用户", "请重新输入密码。", dismissLabel = "取消",
                        resumeName = user.name(), account = { name, password ->
                            changeAccount("默认用户已设为 $name") { accounts.createAndSelect(name, password) }
                        })
                }
            }
            choose("默认普通用户", choices + incomplete + action("新建普通用户") {
                dialog.value = SpaceDialog("新建普通用户", dismissLabel = "取消",
                    account = { name, password ->
                        changeAccount("默认用户已设为 $name") { accounts.createAndSelect(name, password) }
                    })
            }, message)
        } catch (failure: IOException) {
            status.text = "无法读取 Linux 用户 · ${failure.message}"
        }
    }

    private fun showDesktops(space: LinuxSpace) {
        if (resumeSetupIfNeeded(space)) return
        val occupied = FusionWindowRegistry.active(this, withDesktop = true)
        val slot = FusionWindowRegistry.DESKTOP_SLOT
        if (slot in occupied) {
            val current = occupied[slot]
            if (current == null || current.id != space.id())
                status.text = "其他空间正在使用桌面，请先结束该桌面会话"
            else KdeDesktopActivity.reconnect(this, current)
            return
        }
        // 用户可能在终端自行安装或卸载桌面。只在点击时重新扫描，不依赖 ASL 安装标记。
        begin("正在识别桌面会话…") {
            val installed = DesktopSessions.installed(space)
            val canInstall = KdeInstallation.supports(space.id().distribution())
            val plasmaReady = canInstall && KdeInstallation.ready(space)
            runOnUiThread {
                preparing = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                status.text = ""
                val offerKde = canInstall && installed.none { it.standardPlasma }
                fun selectSession(session: DesktopSessions.Session) {
                    if (session.standardPlasma && canInstall && !plasmaReady) offerDesktopInstall(space)
                    else startDesktop(space, session)
                }
                when {
                    installed.isEmpty() && canInstall -> offerDesktopInstall(space)
                    installed.isEmpty() -> status.text = "未找到可用的 Wayland 或 X11 桌面会话"
                    installed.size == 1 && !offerKde -> selectSession(installed.single())
                    else -> choose("选择桌面", buildList {
                        installed.forEach { session ->
                            val protocol = if (session.x11) "X11" else "Wayland"
                            val title = if (session.title.contains(protocol, ignoreCase = true)) session.title
                                else "${session.title} · $protocol"
                            add(action(title) { selectSession(session) })
                        }
                        if (offerKde) add(action("安装 KDE Plasma") { offerDesktopInstall(space) })
                    })
                }
            }
        }
    }

    private fun startDesktop(space: LinuxSpace, session: DesktopSessions.Session) {
        fun open() = startSpace(space) { KdeDesktopActivity.open(this, space, status, session) }
        if (session.standardPlasma && space.id().distribution() == "ubuntu" && SpaceInitialization.needsMimeUpgrade(space)) {
            begin("正在更新桌面文件类型索引…") {
                SpaceInitialization.apply(this, space) { line -> runOnUiThread { status.text = line } }
                runOnUiThread {
                    preparing = false
                    if (!isFinishing && !isDestroyed) open()
                }
            }
        } else open()
    }

    private fun offerDesktopInstall(space: LinuxSpace) {
        val launch = action("安装桌面组件") {
            begin("准备安装 KDE 桌面组件…", cancellable = true) {
                KdeInstallation.install(this, space) { line -> runOnUiThread { status.text = line } }
                runOnUiThread {
                    preparing = false
                    if (!isFinishing && !isDestroyed) {
                        status.text = "KDE 桌面组件已安装"
                        startSpace(space) { KdeDesktopActivity.open(this, space, status) }
                    }
                }
            }
        }
        choose("安装 KDE 桌面", listOf(launch), "为 ${spaceTitle(space)} 安装 KDE Plasma、系统设置、声音与配套组件。")
    }

    // A cancelled unpack can leave an ID reserved before its root was
    // published. A restore may reuse that ID, but not the setup policy.
    private fun discardUnpublishedReservation() {
        val prefs = getPreferences(MODE_PRIVATE)
        val number = prefs.getInt("pendingInitialization", -1)
        if (number > 0 && !LinuxSpace(this, number).isReady) {
            check(prefs.edit().remove("pendingInitialization").commit()) { "无法清理未完成的导入记录" }
        }
    }

    private fun backupActions(): List<HomeAction> {
        val backups = LinuxSpace.backups(this)
        return listOf(
            action("从备份恢复", backups.isNotEmpty()) {
                choose("恢复为新空间", backups.map { backup ->
                    action(backup.label()) { manage("恢复完成", cancellable = true) {
                        discardUnpublishedReservation()
                        val number = LinuxSpace.restore(this, backup)
                        runOnUiThread { select(number); homePage.value = HomePage.DASHBOARD }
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
                        installLocal(guestFile)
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
                discardUnpublishedReservation()
                val number = LinuxSpace.restoreDocument(this, uri)
                runOnUiThread { select(number); homePage.value = HomePage.DASHBOARD }
            }
        }
    }

    private fun stopSpace(target: LinuxSpace) {
        val id = target.id()
        if (SpaceEngine.owns(id) || dev.asl.components.docker.DockerInstaller.installing(id) ||
                FusionWindowRegistry.active(this, withDesktop = true).values.any { it == null || it.id == id }) {
            status.text = "请先结束此空间的图形窗口和 Docker 引擎"
            return
        }
        val entry = sessions.find(id)
        if (entry != null && sessions.requestStop(id, entry)) entry.terminal.close()
        manage("空间已停止") {
            SpaceServices.forSpace(id).stopAll()
            // PTY 退出回调在主线程摘除会话。后台等待后再重建看板，
            // 避免进程已退出但卡片仍保留 STOPPING 快照。
            if (entry != null && !entry.exited.await(10, java.util.concurrent.TimeUnit.SECONDS))
                throw IOException("终端尚未退出，请稍后刷新看板")
        }
    }

    private fun startSpace(target: LinuxSpace, password: String? = null, asRoot: Boolean = false, ready: () -> Unit) {
        begin("正在启动空间…") {
            val needsPassword = target.id().distribution() == "openwrt" &&
                LuciService.start(applicationContext, target, password) == null
            if (!needsPassword) SpaceServices.forSpace(target.id()).startConfigured(target, asRoot)
            runOnUiThread {
                preparing = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                status.text = ""
                if (!needsPassword) ready()
                else dialog.value = SpaceDialog("首次设置 LuCI 管理密码",
                    "使用 root 登录，密码至少 12 位。以后可在 LuCI 中修改。HTTP 明文传输，仅在可信 Wi-Fi 使用。",
                    resumeName = "root", luci = true, account = { _, value -> startSpace(target, value, asRoot, ready) })
            }
        }
    }

    private fun openTerminal(space: LinuxSpace, label: String) {
        if (resumeSetupIfNeeded(space)) return
        if (preparing) return
        val started = SystemClock.elapsedRealtimeNanos()
        val id = space.id()
        if (sessions.state(id) == SpaceSessions.State.STOPPING) {
            status.text = "正在结束会话，请稍后重试"
            return
        }
        sessions.find(id)?.let { attachTerminal(label, it, started, true); return }
        begin("正在打开 $label 终端…") {
            val events = SpaceEvents(this, space, false)
            val launch = try {
                space.prepare()
                val base = events.apply(SpaceAccounts(space).launch())
                val tcti = SoftwareTpm.environment(this, space)
                GuestExecution.prepare(this, if (tcti == null) base else LinuxSpace.Launch(
                    base.executable(), base.cwd(), base.arguments(), base.environment() + "TPM2TOOLS_TCTI=$tcti"))
            } catch (error: Exception) {
                events.close()
                Log.e("NGGuest", "$id START_FAILED", error)
                throw IOException("终端启动失败 · ${error.message}", error)
            }
            runOnUiThread {
                preparing = false
                if (isFinishing || isDestroyed || sessions.state(id) == SpaceSessions.State.STOPPING) {
                    events.close()
                    launch.discard()
                    if (!isFinishing && !isDestroyed) status.text = "正在结束会话，请稍后重试"
                    return@runOnUiThread
                }
                val existing = sessions.find(id)
                if (existing != null) { events.close(); launch.discard() }
                val entry = existing ?: sessions.getOrCreate(id) { SpaceTerminal(id, this, launch, events) }
                attachTerminal(label, entry, started, existing != null)
            }
        }
    }

    private fun attachTerminal(label: String, entry: SpaceTerminal, started: Long, reconnect: Boolean) {
        attached = entry
        entry.displayVisible(displayStarted)
        entry.onExit = { outcome -> detachTerminal(); showHome("$label 终端${describeGuestOutcome(outcome)}") }
        entry.terminal.attach(this) {}
        val view = entry.terminal.view
        if (isAcceptancePackage) {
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
        fun navigate(destination: MainDestination) {
            if (destination == MainDestination.TERMINAL) return
            homePage.value = when (destination) {
                MainDestination.APPLICATIONS -> HomePage.APPLICATIONS
                MainDestination.DOCKER -> HomePage.DOCKER
                else -> HomePage.DASHBOARD
            }
            returnFromTerminal()
        }
        fun switchSpace() {
            WindowMenu.show(this, SpaceDialog("切换空间", actions = currentCards.map { item ->
                HomeAction(item.title + if (item.id == entry.space) " · 当前空间" else if (item.title == item.system) "" else " · ${item.system}",
                    Runnable {
                        if (item.id != entry.space && attached === entry) {
                            returnFromTerminal()
                            item.terminal.callback.run()
                        }
                    }, item.terminal.enabled)
            }))
        }
        // 终端属于空间。离开页面只解绑视图，停止操作统一由看板发起。
        setContentView(HomeScreen.terminal(this, view, label, ::switchSpace, ::navigate))
    }

    private fun detachTerminal() {
        attached?.let {
            it.onExit = null
            it.terminal.detach()
            it.displayVisible(false)
        }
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
