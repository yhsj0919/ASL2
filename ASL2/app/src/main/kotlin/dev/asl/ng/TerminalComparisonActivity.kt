package dev.asl.ng

import android.content.ContentValues
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.IsolationProbe
import dev.asl.ng.runtime.ComponentVersions
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import java.io.IOException
import java.nio.file.Path

class TerminalComparisonActivity : ComponentActivity() {
    private var terminal: UbuntuTerminal? = null
    private var trial = 0
    private val acceptance get() = packageName == "dev.asl.ng.acceptance"
    private val distro get() = if (acceptance) intent.getStringExtra("distro") else null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (!acceptance) {
            home()
            return
        }
        when {
            flag("browserVideoTrial") -> openBrowserTrial()
            flag("g2VersionTrial") -> runTrial("NGDriverQA", "ng-driver-qa") {
                val space = space(intent.getIntExtra("space", 36))
                val g2 = ComponentVersions.Component.G2
                val output = when (intent.getStringExtra("operation")) {
                    "publish" -> ComponentVersions.installBundled(this, g2)
                    "stageSpace" -> ComponentVersions.stageSpaceDriver(
                        this, requireNotNull(intent.getStringExtra("sha256")))
                    "publishCandidate" -> ComponentVersions.installG2CandidateForAcceptance(
                        this, requireNotNull(intent.getStringExtra("sha256")))
                    "rollback" -> {
                        val policy = android.os.StrictMode.getThreadPolicy()
                        try {
                            android.os.StrictMode.setThreadPolicy(android.os.StrictMode.ThreadPolicy.Builder(policy)
                                .detectNetwork().penaltyDeathOnNetwork().build())
                            "no-network " + ComponentVersions.rollback(this, g2)
                        } finally {
                            android.os.StrictMode.setThreadPolicy(policy)
                        }
                    }
                    "select" -> {
                        ComponentVersions.selectDriver(this, space.id(), intent.getStringExtra("version"))
                        ComponentVersions.selectedDriver(this, space.id()) ?: "default"
                    }
                    "reject" -> {
                        val before = ComponentVersions.versions(this, g2)
                        val rejected = try {
                            ComponentVersions.rejectCandidateForAcceptance(this, g2)
                            false
                        } catch (_: IOException) { true }
                        check(rejected && ComponentVersions.versions(this, g2) == before)
                        "unchanged=$before"
                    }
                    "reclaim" -> ComponentVersions.reclaimDrivers(this)
                    else -> ComponentVersions.versions(this, g2)
                }
                Log.i("NGDriverQA", "PASS ${intent.getStringExtra("operation")} ${space.id()} $output")
            }
            flag("snapshotCrashTrial") -> runTrial("NGSnapshotQA", "ng-snapshot-crash-qa") {
                SnapshotTrial.crashRestore(this, requireNotNull(intent.getStringExtra("backupId")), flag("pauseRestore"))
            }
            flag("snapshotTrial") -> runTrial("NGSnapshotQA", "ng-snapshot-qa") {
                val distribution = distro
                if (distribution == null)
                    SnapshotTrial.run(this, intent.getIntExtra("space", 42), intent.getIntExtra("peerSpace", 43))
                else SnapshotTrial.distro(this, distribution)
            }
            flag("baselineTrial") -> runTrial("NGBaselineQA", "ng-baseline-qa") {
                val target = LinuxSpace(this, intent.getIntExtra("space", 40))
                SpaceInitialization.apply(this, target) { Log.i("NGBaselineQA", it) }
                Log.i("NGBaselineQA", "PASS ${target.id()}")
            }
            flag("componentTrial") -> runTrial("NGComponentQA", "ng-component-qa") { componentTrial() }
            flag("accountTrial") -> runTrial("NGAccountQA", "ng-account-qa", ::accounts)
            flag("fdPathTrial") -> runTrial("NGFdPathQA", "ng-fd-path-qa", ::fdPath)
            flag("hostDiscoveryTrial") -> runTrial("NGHostQA", "ng-host-discovery-qa") {
                HostDiscoveryTrial.run(this, space(36))
            }
            flag("networkTrial") -> runTrial("NGNetworkQA", "ng-network-qa", ::network)
            flag("deviceDiscoveryTrial") -> showAction("运行设备发现验收") {
                runTrial("NGDeviceQA", "ng-device-discovery-qa") { DeviceDiscoveryTrial.run(this, space(36)) }
            }
            flag("accelerometerTrial") -> openDevice(AccelerometerActivity::class.java, "accelerometerTrial")
            flag("audioTrial") -> openDevice(MicrophoneActivity::class.java, "audioTrial")
            flag("treeTrial") -> runTrial("NGTreeQA", "ng-tree-qa") {
                val target = space(intent.getIntExtra("space", 51))
                target.prepare()
                for (row in IsolationProbe.tree(target))
                    Log.i("NGTreeQA", "${target.id()} ${row.feature()} ${row.result()} ${row.evidence()}")
                Log.i("NGTreeQA", "COMPLETE ${target.id().distribution()}")
            }
            flag("isolationTrial") -> runTrial("NGIsolationQA", "ng-isolation-qa", ::isolation)
            flag("interfaceTrial") -> runTrial("NGInterfaceQA", "ng-interface-qa") {
                RuntimeInterfaceTrial.run(this, space(35), distro == null && !flag("skipSnapshot"))
            }
            flag("commandTrial") -> runTrial("NGCommandQA", "ng-command-qa", ::commandTrial)
            else -> home()
        }
    }

    private fun componentTrial() {
        for (component in ComponentVersions.Component.entries) {
            val before = ComponentVersions.versions(this, component).firstOrNull()
            val installed = ComponentVersions.installBundled(this, component)
            val published = ComponentVersions.versions(this, component)
            check(published.first() == installed)
            val rejected = try {
                ComponentVersions.rejectCandidateForAcceptance(this, component)
                false
            } catch (_: IOException) { true }
            check(rejected && ComponentVersions.versions(this, component) == published)
            if (before != null && before != installed) {
                check(ComponentVersions.rollback(this, component) == before)
                check(ComponentVersions.versions(this, component).first() == before)
            }
            Log.i("NGComponentQA", "PASS ${component.key} candidate=$installed invalidRetained=true before=$before active=${ComponentVersions.versions(this, component).first()}")
        }
    }

    private fun flag(name: String) = intent.getBooleanExtra(name, false)
    private fun space(number: Int) = distro?.let { LinuxSpace.distribution(this, it) } ?: LinuxSpace(this, number)

    // Only the acceptance APK can consume this single-use host marker. Keep
    // the executable and media location fixed and use the normal fusion path.
    private fun openBrowserTrial() {
        val distribution = distro
        val browser = intent.getStringExtra("browser")
        if (distribution !in setOf("ubuntu", "debian", "fedora") || browser !in setOf("chrome", "firefox")) {
            finish()
            return
        }
        val ubuntu = distribution == "ubuntu"
        val number = if (ubuntu) 51 else 1
        val account = if (ubuntu) "ngfusionqa" else "nguserqa"
        if (!java.io.File(cacheDir, "qa-browser-$distribution-$number-$browser").delete()) {
            finish()
            return
        }
        val directory = "/tmp/ng-scope-158"
        val page = "file:///home/$account/ng10-video/qa.html"
        val arguments = if (browser == "chrome") arrayOf(
            "$directory/opt/google/chrome/google-chrome", "--no-first-run", "--no-default-browser-check",
            "--enable-logging=stderr", "--v=1", "--user-data-dir=$directory/profiles/chrome",
            "--remote-debugging-port=0", page
        ) else arrayOf(
            "$directory/firefox/firefox", "--no-remote", "--profile", "$directory/profiles/firefox",
            "--remote-debugging-port", "0", page
        )
        startActivity(Intent(this, FusionActivity::class.java)
            .putExtra("requestedAtNanos", SystemClock.elapsedRealtimeNanos())
            .putExtra("space", number).putExtra("accountUid", if (ubuntu) 1001L else 1000L)
            .putExtra("qaClipboardDistro", distribution).putExtra("qaDisplayOnly", true)
            .putExtra("title", "$distribution · $browser").putExtra("startFullscreen", true)
            .putExtra("args", arguments))
        finish()
    }

    private fun openDevice(activity: Class<*>, trialName: String) {
        startActivity(Intent(this, activity).putExtra(trialName, true)
            .putExtra("distro", distro).putExtra("space", intent.getIntExtra("space", 36)))
        finish()
    }

    private fun showAction(label: String, action: () -> Unit) {
        val available = mutableStateOf(true)
        setContent {
            DeviceTerminalScreen("", label, available.value, null) {
                available.value = false
                action()
            }
        }
    }

    private fun runTrial(tag: String, name: String, action: () -> Unit) {
        Thread({
            try {
                action()
            } catch (failure: Exception) {
                if (failure is InterruptedException) Thread.currentThread().interrupt()
                Log.e(tag, "Trial failed", failure)
            } finally {
                runOnUiThread(::finish)
            }
        }, name).start()
    }

    private fun accounts() {
        val space = space(36)
        space.prepare()
        val users = SpaceAccounts(space)
        val name = "nguserqa"
        if (users.ordinary().none { it.name() == name }) users.createAndSelect(name) else users.select(name)
        val user = checkNotNull(users.selected())
        val workload = """
            set -eu
            trap 'rm -f ng-user-qa-file' EXIT
            rm -f ng-user-qa-file
            test "${'$'}(id -u)" = "${'$'}1"
            test "${'$'}(id -g)" = "${'$'}2"
            test "${'$'}(pwd -P)" = "${'$'}HOME"
            test "${'$'}HOME" = "${'$'}3"
            test "${'$'}USER" = "${'$'}4"
            if touch /root/ng-user-qa-denied 2>/dev/null; then exit 6; fi
            umask 077
            printf verified > ng-user-qa-file
            test "${'$'}(stat -c %u:%g:%a ng-user-qa-file)" = "${'$'}1:${'$'}2:600"
            test "${'$'}(cat ng-user-qa-file)" = verified
            rm ng-user-qa-file
            echo "PASS uid=${'$'}(id -u) gid=${'$'}(id -g) home=${'$'}HOME rootWriteDenied=true"
        """.trimIndent()
        repeat(2) { round ->
            val launch = users.launch()
            val args = launch.arguments().take(8) + listOf("--noprofile", "--norc", "-c", workload,
                "ng-user-qa", user.uid().toString(), user.gid().toString(), user.home(), user.name())
            GuestExecution.start(this, LinuxSpace.Launch(launch.executable(), launch.cwd(),
                args.toTypedArray(), launch.environment())).use { guest ->
                val response = guest.output().readAllBytes().toString(Charsets.UTF_8).trim()
                val outcome = guest.await()
                if (!outcome.succeeded() || !response.startsWith("PASS "))
                    throw IOException("普通用户验收失败 $outcome $response")
                Log.i("NGAccountQA", "${space.id()} session=${round + 1} $response")
            }
        }
        space.startCommand(listOf("/bin/bash", "-c", "id -u"), emptyMap()).use { admin ->
            val uid = admin.output().readAllBytes().toString(Charsets.UTF_8).trim()
            val outcome = admin.await()
            if (!outcome.succeeded() || uid != "0") throw IOException("管理身份验收失败 $outcome · $uid")
        }
        Log.i("NGAccountQA", "PASS ${space.id()} adminUid=0 ordinary=$name")
    }

    private fun fdPath() {
        val space = space(36)
        space.prepare()
        space.startCommand(listOf("/bin/bash", "-c", "echo \$\$; read -r done"), emptyMap()).use { peer ->
            val pid = peer.output().bufferedReader().readLine()
            if (pid?.matches(Regex("[1-9][0-9]*")) != true) throw IOException("旁路客体 PID 无效")
            val fixtures = if (flag("procViewTrial")) listOf("ng-proc-view-test", "ng-static-glibc-fd-test")
                else listOf("ng-fd-path-test", "ng-static-fd-path-test", "ng-static-glibc-fd-test")
            for (fixture in fixtures) {
                space.startCommand(listOf("/bin/bash", "-c", "exec /tmp/$fixture \"\$1\"", "fd-qa", pid), emptyMap()).use { guest ->
                    val output = guest.output().readAllBytes().toString(Charsets.UTF_8).trim()
                    val result = guest.await()
                    if (!result.succeeded() || !output.startsWith("PASS ")) throw IOException("$fixture $output $result")
                    Log.i("NGFdPathQA", "${space.id()} $output")
                }
            }
        }
    }

    private fun network() {
        val space = space(36)
        space.prepare()
        val script = """
            for ((round=1; round<=90; round++)); do
                dns=down
                http=down
                if timeout 4 getent ahostsv4 www.baidu.com >/dev/null; then
                    dns=up
                    if timeout 5 bash -c '
                        exec 3<>/dev/tcp/www.baidu.com/80 || exit 1
                        printf "GET / HTTP/1.0\r\nHost: www.baidu.com\r\n\r\n" >&3
                        read -r status <&3
                        [[ ${'$'}status == HTTP/* ]]
                    ' 2>/dev/null; then http=up; fi
                fi
                echo "pid=${'$'}${'$'} round=${'$'}round dns=${'$'}dns http=${'$'}http"
                sleep 1
            done
        """.trimIndent()
        space.startCommand(listOf("/bin/bash", "-c", script), emptyMap()).use { guest ->
            guest.output().bufferedReader().useLines { lines -> lines.forEach { Log.i("NGNetworkQA", "${space.id()} $it") } }
        }
    }

    private fun isolation() {
        val space = space(intent.getIntExtra("space", 35))
        space.prepare()
        for (row in IsolationProbe.host(this))
            Log.i("NGIsolationQA", "host ${row.feature()} ${row.result()} ${row.evidence()}")
        for (row in IsolationProbe.guest(this, space))
            Log.i("NGIsolationQA", "${space.id().distribution()} ${row.feature()} ${row.result()} ${row.evidence()}")
        Log.i("NGIsolationQA", "COMPLETE ${space.id().distribution()}")
    }

    private fun commandTrial() {
        val space = space(intent.getIntExtra("space", 35))
        space.prepare()
        for (expected in listOf(GuestExecution.Kind.EXITED, GuestExecution.Kind.STOPPED, GuestExecution.Kind.SIGNALED)) {
            val script = """sleep 40 & printf '%s %s\n' "${'$'}${'$'}" "${'$'}!"; IFS= read -r line || :; exit 7"""
            space.startCommand(listOf("/usr/bin/bash", "-c", script), emptyMap()).use { command ->
                val ready = command.output().bufferedReader().readLine()
                if (ready?.matches(Regex("[1-9][0-9]* [1-9][0-9]*")) != true)
                    throw IOException("Missing command PID evidence: $ready")
                val pids = ready.split(' ').map(String::toInt)
                val code = when (expected) {
                    GuestExecution.Kind.EXITED -> { command.input().close(); 7 }
                    GuestExecution.Kind.STOPPED -> { command.stop(); command.stop(); OsConstants.SIGTERM }
                    GuestExecution.Kind.SIGNALED -> { Os.kill(pids.first(), OsConstants.SIGKILL); OsConstants.SIGKILL }
                    else -> error("unexpected command result $expected")
                }
                val actual = command.await()
                if (actual != GuestExecution.Outcome(expected, code))
                    throw IOException("Expected $expected $code, got $actual")
                for (pid in pids) {
                    try {
                        Os.kill(pid, 0)
                        throw IOException("Guest process is still alive: $pid")
                    } catch (error: ErrnoException) {
                        if (error.errno != OsConstants.ESRCH) throw error
                    }
                }
                Log.i("NGCommandQA", "${space.id()} $actual reaped=$ready")
            }
        }
    }

    private fun home() = showAction("Run one terminal sample") {
        Thread({
            try {
                val number = if (acceptance) intent.getIntExtra("space", 1) else 1
                val space = space(number)
                if (distro == null && acceptance && space.isReady && flag("backupTrial")) {
                    downloadTrial(space, number)
                    runOnUiThread(::finish)
                } else {
                    if (distro != null || !space.isReady) space.prepare()
                    if (distro == null && trial == 0 && number == 1) checkCache(space)
                    runOnUiThread { sample(space) }
                }
            } catch (failure: Exception) {
                Log.e("NGPair", "import failed", failure)
            }
        }, "ng-terminal-sample").start()
    }

    private fun downloadTrial(space: LinuxSpace, number: Int) {
        val before = LinuxSpace.backups(this)
        space.backup(number)
        val backup = LinuxSpace.backups(this).first { it !in before }
        val values = ContentValues().apply {
            put("_display_name", "NG-Ubuntu26-${backup.id()}.tar.gz")
            put("mime_type", "application/gzip")
            put("is_pending", 1)
        }
        val uri = requireNotNull(contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
        try {
            LinuxSpace.exportBackup(this, backup, uri)
            values.clear()
            values.put("is_pending", 0)
            if (contentResolver.update(uri, values, null, null) != 1) throw IOException("发布备份失败")
        } catch (failure: Exception) {
            contentResolver.delete(uri, null, null)
            throw failure
        }
        Log.i("NGTiming", "Downloaded ${backup.id()}")
        Log.i("NGTiming", "Restored space ${LinuxSpace.restoreDocument(this, uri)}")
    }

    private fun checkCache(space: LinuxSpace) {
        val compat = Class.forName("dev.asl.ng.runtime.UbuntuLoaderCompatibility")
        val forget = compat.getDeclaredMethod("forget", Path::class.java).apply { isAccessible = true }
        repeat(12) { index ->
            forget.invoke(null, filesDir.toPath().resolve("ubuntu-root"))
            val start = SystemClock.elapsedRealtimeNanos()
            space.prepare()
            val middle = SystemClock.elapsedRealtimeNanos()
            space.prepare()
            val end = SystemClock.elapsedRealtimeNanos()
            Log.i("NGCache", "$index,${(middle - start) / 1000},${(end - middle) / 1000}")
        }
    }

    private fun sample(space: LinuxSpace) {
        var workload = """printf 'NG_READY\n'; t=${'$'}{EPOCHREALTIME/./};
            for ((i=0;i<500;i++)); do test -f /etc/os-release && IFS= read -r line < /etc/os-release && test -n "${'$'}line" || exit 1; done;
            e=${'$'}{EPOCHREALTIME/./}; printf 'NG_FILES=%s\n' "${'$'}((10#${'$'}e-10#${'$'}t))"
        """.trimIndent()
        val distribution = distro
        if (distribution in setOf("debian", "fedora")) {
            val check = if (flag("reopen")) {
                """cd /tmp/ng-pty-test; test ${'$'}(cat sym) = ${'$'}ID; test a -ef b; test ${'$'}(stat -c %u:%g:%a:%h b) = 1234:2345:640:2; echo updated > b; test ${'$'}(cat a) = updated; unlink a; test ${'$'}(cat sym) = updated; test ${'$'}(stat -c %h b) = 1; unlink b; unlink sym; cd ..; rmdir ng-pty-test;"""
            } else {
                """mkdir /tmp/ng-pty-test; cd /tmp/ng-pty-test; echo ${'$'}ID > a; chmod 640 a; chown 1234:2345 a; ln a b; ln -s b sym;"""
            }
            workload = "set -eu; test -t 0; source /etc/os-release; test \$ID = $distribution; id; $check cd /root; $workload"
        }
        val timing = flag("sessionTiming")
        if (timing) workload = workload.replace("t=\${EPOCHREALTIME", "read -r; t=\${EPOCHREALTIME")
        val start = SystemClock.elapsedRealtimeNanos()
        val launch = try {
            space.prepare()
            val raw = space.launch()
            val args = raw.arguments().dropLast(1) + listOf("-c", workload)
            LinuxSpace.Launch(raw.executable(), raw.cwd(), args.toTypedArray(), raw.environment())
        } catch (failure: Exception) {
            Log.e("NGPair", "prepare failed", failure)
            home()
            return
        }
        if (timing) {
            SessionTiming(this, "ng").run(launch, start)
            return
        }
        val prepared = SystemClock.elapsedRealtimeNanos()
        var text = 0L
        var draw = 0L
        val entry = UbuntuTerminal(this, launch, { result ->
            val previous = checkNotNull(terminal)
            previous.view.postDelayed({
                val files = Regex("NG_FILES=(\\d+)").find(previous.transcript())?.groupValues?.get(1)
                if (result == 0 && draw != 0L && files != null)
                    Log.i("NGPair", "ng,$distribution,${trial++},${(prepared - start) / 1000},${(draw - start) / 1000},$files")
                else Log.e("NGPair", "$result ${previous.transcript()}")
                home()
            }, 120)
        }, {
            if (text == 0L && terminal?.transcript()?.contains("NG_READY") == true)
                text = SystemClock.elapsedRealtimeNanos()
        })
        terminal = entry
        entry.view.viewTreeObserver.addOnDrawListener { if (text != 0L && draw == 0L) draw = SystemClock.elapsedRealtimeNanos() }
        setContentView(entry.view)
    }
}
