package dev.asl.ng

import android.app.Activity
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Bundle
import android.util.Log
import java.io.File
import java.security.MessageDigest

class NpuTrialActivity : Activity() {
    private external fun probe(matched: Boolean)

    private fun permissionState(name: String): String {
        val protection = try {
            val info = packageManager.getPermissionInfo(name, 0)
            val privileged = info.protectionFlags and PermissionInfo.PROTECTION_FLAG_PRIVILEGED != 0
            "base=${info.protection} privileged=$privileged"
        } catch (_: PackageManager.NameNotFoundException) {
            "not-visible"
        }
        return "$protection granted=${checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED}"
    }

    /** Reflection here is a visibility check. Do not call protected services. */
    @Suppress("DEPRECATION")
    private fun inspectProviders() {
        val tag = "NGNpuQA"
        val permission = "android.permission.USE_ON_DEVICE_INTELLIGENCE"
        Log.i(tag, "platform-permission ${permissionState(permission)}")
        try {
            val manager = Class.forName("android.app.ondeviceintelligence.OnDeviceIntelligenceManager",
                false, classLoader)
            val names = manager.methods.map { it.name }.filter {
                it in setOf("getVersion", "listFeatures", "getFeature", "processRequest")
            }.distinct().sorted()
            Log.i(tag, "platform-class=true service=${getSystemServiceName(manager)} methods=$names")
        } catch (e: ReflectiveOperationException) {
            Log.i(tag, "platform-class=false error=${e.javaClass.simpleName}")
        } catch (e: SecurityException) {
            Log.i(tag, "platform-class denied=${e.javaClass.simpleName}")
        }
        val relevant = Regex("model|inferen|intelligen|tensor|xnn|neural|npu|aicore|mimo|llm|visionlanguage|genai", RegexOption.IGNORE_CASE)
        for (pkg in listOf("com.xiaomi.aiservice", "com.xiaomi.aicr", "com.google.android.aicore")) {
            val info = try {
                packageManager.getPackageInfo(pkg, PackageManager.GET_SERVICES)
            } catch (_: PackageManager.NameNotFoundException) {
                Log.i(tag, "provider=$pkg unavailable")
                continue
            }
            val services = info.services.orEmpty().filter { it.enabled && it.exported }
            val candidates = services.filter { relevant.containsMatchIn(it.name.substringAfterLast('.')) }
            Log.i(tag, "provider=$pkg version=${info.versionName} exported=${services.size} namesMatched=${candidates.size}")
            for (candidate in candidates) {
                val state = candidate.permission?.let(::permissionState) ?: "no-manifest-permission"
                Log.i(tag, "component=${candidate.name} $state")
            }
        }
        for (library in listOf("xnn", "SEGModel")) {
            try {
                System.loadLibrary(library)
                Log.i(tag, "O1 library=$library load=true")
            } catch (_: UnsatisfiedLinkError) {
                Log.i(tag, "O1 library=$library load=false")
            }
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val discovery = intent.getBooleanExtra("discovery", false)
        val marker = if (discovery) "allow-npu-discovery" else "allow-npu-trial"
        if (packageName != "dev.asl.ng.acceptance" || !File(cacheDir, marker).delete()) {
            finish()
            return
        }
        Thread({
            try {
                if (discovery) {
                    inspectProviders()
                    Log.i("NGNpuQA", "END discovery")
                    return@Thread
                }
                val matched = runCatching {
                    val lib = File("/vendor/lib64/libxnn_runtime.so")
                    lib.length() == 765352L && MessageDigest.getInstance("SHA-256")
                        .digest(lib.readBytes()).joinToString("") { "%02x".format(it) } ==
                        "fb7c9eb14927e436ed3f417ca22626a6bad9df0baafc65a6b2535fa48c4613f4"
                }.getOrDefault(false)
                System.loadLibrary("ng_npu_probe")
                probe(matched)
                Log.i("NGNpuQA", "END trial")
            } catch (failure: LinkageError) {
                Log.e("NGNpuQA", "load failed", failure)
            } finally {
                runOnUiThread { finish() }
            }
        }, "ng-npu-qa").start()
    }
}
