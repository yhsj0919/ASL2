package dev.asl.ng

import android.app.Activity
import android.os.Bundle
import android.util.Log
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import java.io.File

/** Only compiled for the acceptance APK. The host selects a bundled case once. */
class ContainerTrialActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val distribution = intent.getStringExtra("distro")
        val test = intent.getStringExtra("test")
        if (packageName != "dev.asl.ng.acceptance" || distribution == null || test == null ||
            distribution !in setOf("ubuntu", "debian", "fedora") ||
            test !in setOf("client", "rootless", "engine", "cleanup") ||
            !File(cacheDir, "allow-container-$distribution-$test").delete()
        ) {
            finish()
            return
        }
        Thread({
            val tag = "NGDockerQA"
            try {
                val space = if (distribution == "ubuntu") LinuxSpace(this, 51)
                    else LinuxSpace.distribution(this, distribution)
                val account = checkNotNull(SpaceAccounts(space).selected())
                check(account.name() == if (distribution == "ubuntu") "ngfusionqa" else "nguserqa")
                val code = assets.open("container/trial.sh").bufferedReader().use { it.readText() }
                val argv = listOf("/usr/bin/bash", "--noprofile", "--norc", "-c",
                    code, "container-test", test, account.name())
                val env = mapOf("LC_ALL" to "C")
                val trial = if (test == "engine") space.startCommand(argv, env)
                    else space.startCommandAs(
                        LinuxSpace.Identity(account.uid(), account.gid(), account.groups()), argv, env)
                trial.use {
                    it.input().close()
                    it.output().bufferedReader().useLines { lines ->
                        lines.forEach { line -> Log.i(tag, line.take(1600)) }
                    }
                    Log.i(tag, "END $distribution $test ${it.await()}")
                }
            } catch (e: Exception) {
                Log.e(tag, "TRIAL_ERROR $distribution $test", e)
            } finally {
                runOnUiThread { finish() }
            }
        }, "ng-container-qa").start()
    }
}
