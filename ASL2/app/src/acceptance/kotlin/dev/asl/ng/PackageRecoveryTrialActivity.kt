package dev.asl.ng

import android.Manifest
import android.app.Activity
import android.os.Bundle
import android.util.Log
import dev.asl.ng.runtime.GuestPackages
import dev.asl.ng.runtime.LinuxSpace

/** 只在独立验收包中检查旧 Debian 的未完成包事务。没有任意命令、路径或空间参数。 */
class PackageRecoveryTrialActivity : Activity() {
    @Suppress("DEPRECATION")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (state != null || packageName != "dev.asl.ng.acceptance" ||
            packageManager.getActivityInfo(componentName, 0).permission != Manifest.permission.DUMP) return finish()
        val mode = when (intent.getStringExtra("test")) {
            "plan" -> AptRecovery.Mode.PLAN
            "repair" -> AptRecovery.Mode.REPAIR
            else -> return finish()
        }
        Thread({
            try {
                val space = LinuxSpace.distribution(this, "debian")
                check(space.isReady && space.guestPath("/").canonicalFile == filesDir.resolve("ng-debian").canonicalFile)
                Log.i(TAG, "START $mode " + space.id())
                // 与正式桌面安装器共用事务锁及恢复代码。规划时不补账号、不刷新源。
                PackageTransaction.transact(this, space, {}) {
                    if (mode == AptRecovery.Mode.REPAIR) {
                        run(GuestPackages.serviceAccount("messagebus", "/nonexistent", "System Message Bus"))
                    }
                    run(AptRecovery.command(listOf("/usr/bin/apt-get", "-o", "DPkg::Lock::Timeout=60"), mode))
                }
                Log.i(TAG, "PASS $mode")
            } catch (error: Exception) {
                Log.e(TAG, "FAIL $mode", error)
            } finally {
                runOnUiThread { finish() }
            }
        }, "ng-package-recovery").start()
    }

    private companion object {
        const val TAG = "NGPackageTest"
    }
}
