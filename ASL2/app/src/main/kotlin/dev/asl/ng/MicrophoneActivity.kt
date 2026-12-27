package dev.asl.ng

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import java.io.IOException

class MicrophoneActivity : ComponentActivity() {
    private lateinit var space: LinuxSpace
    private lateinit var audio: SpaceAudio
    private var terminal: UbuntuTerminal? = null
    private var status by mutableStateOf("正在准备 Linux 音频…")
    private var enabled by mutableStateOf(false)
    private var granted by mutableStateOf(false)
    private var view by mutableStateOf<View?>(null)
    private var server: String? = null
    private var qa = false
    private var trialStarted = false
    @Volatile private var destroyed = false

    private val requestRecording = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) changeGrant(true) else status = "Android 麦克风权限未授予"
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val acceptance = packageName == "dev.asl.ng.acceptance"
        val distro = intent.getStringExtra("distribution")?.takeIf { it == "debian" || it == "fedora" }
            ?: if (acceptance) intent.getStringExtra("distro") else null
        qa = acceptance && intent.getBooleanExtra("audioTrial", false)
        space = if (distro == null) LinuxSpace(this, intent.getIntExtra("space", 1)) else LinuxSpace.distribution(this, distro)
        audio = SpaceAudio(this, space, false)
        setContent {
            DeviceTerminalScreen(status, if (granted) "撤销麦克风授权" else "授权麦克风", enabled, view) {
                when {
                    granted -> changeGrant(false)
                    checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED -> changeGrant(true)
                    else -> requestRecording.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
        }
        Thread(::openAudio, "ng-audio-terminal").start()
    }

    private fun openAudio() {
        try {
            space.prepare()
            val endpoint = audio.start()
            val launch = if (qa) null else GuestExecution.prepare(this, withAudio(endpoint))
            runOnUiThread {
                if (destroyed) {
                    launch?.discard()
                } else {
                    server = endpoint
                    status = "麦克风未授权"
                    enabled = true
                    if (launch != null) {
                        terminal = UbuntuTerminal(this, launch) { status = "音频终端" + MainActivity.describeGuestOutcome(it) }
                            .also { it.attach(this) {}; view = it.view; it.view.requestFocus() }
                    }
                }
            }
        } catch (failure: Exception) {
            runOnUiThread { status = "音频启动失败 · ${failure.message}" }
        }
    }

    private fun withAudio(endpoint: String): LinuxSpace.Launch {
        val launch = SpaceAccounts(space).launch()
        val environment = launch.environment().associateTo(linkedMapOf()) {
            val split = it.indexOf('=')
            it.substring(0, split) to it.substring(split + 1)
        }
        environment["PULSE_SERVER"] = endpoint
        LinuxSpace.mapAudioEndpoint(environment)
        val args = launch.arguments().clone()
        val pulse = space.guestPath("/usr/lib/aarch64-linux-gnu/pulseaudio")
        if (pulse.isDirectory) {
            args[4] += ":${pulse.path}"
            environment["LD_LIBRARY_PATH"] = args[4]
        }
        return LinuxSpace.Launch(launch.executable(), launch.cwd(), args,
            environment.map { (key, value) -> "$key=$value" }.toTypedArray())
    }

    private fun changeGrant(enable: Boolean) {
        val endpoint = server ?: return
        try {
            if (enable) audio.authorize() else audio.revoke()
            granted = enable
            status = if (enable) "麦克风已授权" else "麦克风未授权"
            if (enable && qa && !trialStarted) {
                trialStarted = true
                Thread({ runTrial(endpoint) }, "ng-mic-qa").start()
            }
        } catch (denied: IOException) {
            status = denied.message.orEmpty()
        }
    }

    private fun runTrial(endpoint: String) {
        try {
            MicrophoneTrial.run(this, space, audio, endpoint)
            runOnUiThread { status = "麦克风录放与撤权验收通过" }
        } catch (failure: Exception) {
            Log.e("NGMicQA", "Microphone trial failed", failure)
            runOnUiThread { status = "音频验收失败 · ${failure.message}" }
        } finally {
            try { audio.revoke() } catch (error: IOException) { Log.w("NGMicQA", "Test microphone revoke failed", error) }
            runOnUiThread { granted = false }
        }
    }

    override fun onResume() {
        super.onResume()
        audio.visible(true)
    }

    override fun onStop() {
        audio.visible(false)
        if (granted) {
            granted = false
            status = "麦克风已撤权"
        }
        super.onStop()
    }

    override fun onDestroy() {
        destroyed = true
        terminal?.close()
        Thread(audio::close, "ng-audio-stop").start()
        super.onDestroy()
    }
}
