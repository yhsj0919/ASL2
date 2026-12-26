package dev.asl.ng

import android.app.Activity
import android.os.Bundle
import android.util.Log
import java.io.File
import java.security.MessageDigest

class NpuTrialActivity : Activity() {
    private external fun probe(matched: Boolean)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (packageName != "dev.asl.ng.acceptance" || !File(cacheDir, "allow-npu-trial").delete()) {
            finish()
            return
        }
        Thread({
            try {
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
