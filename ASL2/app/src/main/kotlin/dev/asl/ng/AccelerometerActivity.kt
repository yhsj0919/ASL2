package dev.asl.ng

import android.os.Bundle
import android.util.Log
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.asl.ng.runtime.GuestAccelerometer
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import dev.asl.ng.runtime.SpaceDevices
import java.io.IOException

class AccelerometerActivity : ComponentActivity() {
    private lateinit var space: LinuxSpace
    private lateinit var devices: SpaceDevices
    private var endpoint: GuestAccelerometer? = null
    private var terminal: UbuntuTerminal? = null
    private var status by mutableStateOf("当前空间的加速度计未授权")
    private var enabled by mutableStateOf(false)
    private var label by mutableStateOf("授权加速度计")
    private var view by mutableStateOf<View?>(null)
    private var authorized = false
    private var active = false
    private var qa = false
    private val consent = Any()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        qa = packageName == "dev.asl.ng.acceptance" && intent.getBooleanExtra("accelerometerTrial", false)
        val distro = intent.getStringExtra("distribution")?.takeIf { it == "debian" || it == "fedora" }
            ?: if (qa) intent.getStringExtra("distro") else null
        space = if (distro == null) LinuxSpace(this, intent.getIntExtra("space", 1)) else LinuxSpace.distribution(this, distro)
        devices = SpaceDevices.get(this)
        if (qa) label = "运行加速度计验收"
        setContent { DeviceTerminalScreen(status, label, enabled, view, ::changeGrant) }
        val bridge = try { GuestAccelerometer(this, space) } catch (error: IOException) {
            status = error.message.orEmpty()
            return
        }
        endpoint = bridge
        enabled = true
        if (!qa) Thread({ openTerminal(bridge) }, "ng-accelerometer-terminal").start()
    }

    private fun openTerminal(bridge: GuestAccelerometer) {
        try {
            space.prepare()
            val launch = SpaceAccounts(space).launch()
            val env = launch.environment() + "${GuestAccelerometer.ENVIRONMENT}=${bridge.address()}"
            val execution = GuestExecution.prepare(this, LinuxSpace.Launch(
                launch.executable(), launch.cwd(), launch.arguments(), env,
            ))
            runOnUiThread {
                if (isDestroyed || isFinishing) {
                    execution.discard()
                } else {
                    terminal = UbuntuTerminal(this, execution) { status = MainActivity.describeGuestOutcome(it) }.also {
                        it.attach(this) {}
                        view = it.view
                    }
                }
            }
        } catch (error: Exception) {
            runOnUiThread { status = error.message.orEmpty() }
        }
    }

    private fun changeGrant() {
        val bridge = endpoint ?: return
        if (qa) {
            enabled = false
            Thread({
                try {
                    AccelerometerTrial.run(this, space, bridge, ::authorize)
                    runOnUiThread { status = "加速度计验收通过" }
                } catch (error: Exception) {
                    Log.e("NGAccelQA", "Accelerometer trial failed", error)
                    runOnUiThread { status = "验收失败 · ${error.message}" }
                } finally {
                    authorize(false)
                }
            }, "ng-accelerometer-qa").start()
        } else {
            try {
                authorize(!authorized)
                devicePrefs(space).edit().putBoolean("sensor", authorized).apply()
                refreshGrant()
            } catch (error: IOException) {
                status = error.message.orEmpty()
            }
        }
    }

    private fun authorize(value: Boolean) = synchronized(consent) {
        if (value && !active) throw IOException("请在当前空间的加速度计页面授权")
        if (value) devices.authorizeAccelerometer(space)
        else if (authorized) devices.revokeAccelerometer(space.id())
        authorized = value
    }

    private fun refreshGrant() {
        label = if (authorized) "撤销加速度计授权" else "授权加速度计"
        status = if (authorized) "当前空间的加速度计已授权" else "当前空间的加速度计未授权"
    }

    override fun onStart() {
        super.onStart()
        synchronized(consent) { active = true }
        if (!qa && endpoint != null && devicePrefs(space).getBoolean("sensor", false)) {
            try { authorize(true); refreshGrant() } catch (error: IOException) { status = error.message.orEmpty() }
        }
    }

    override fun onStop() {
        synchronized(consent) { active = false; authorize(false) }
        if (!qa && endpoint != null) refreshGrant()
        super.onStop()
    }

    override fun onDestroy() {
        endpoint?.close()
        terminal?.close()
        super.onDestroy()
    }
}
