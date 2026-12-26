package dev.asl.ng

import android.app.Activity
import android.os.SystemClock
import android.util.Log
import android.view.ViewTreeObserver
import android.widget.TextView
import dev.asl.ng.runtime.LinuxSpace

internal class SessionTiming(private val activity: Activity, private val backend: String) {
    private lateinit var terminal: UbuntuTerminal
    private var first = 0L
    private var reconnect = 0L

    fun run(launch: LinuxSpace.Launch, start: Long) {
        terminal = UbuntuTerminal(activity, launch) { code ->
            val transcript = terminal.transcript()
            val files = Regex("NG_FILES=(\\d+)").find(transcript)?.groupValues?.get(1)
            if (code == 0 && files != null && reconnect > 0)
                Log.i("NGTiming", "$backend,$first,$reconnect,$files")
            else Log.e("NGTiming", "$backend failed $code $transcript")
            activity.finish()
        }
        display(start, false)
    }

    private fun display(start: Long, again: Boolean) {
        terminal.attach(activity) {}
        val view = terminal.view
        view.viewTreeObserver.addOnDrawListener(object : ViewTreeObserver.OnDrawListener {
            private var done = false
            override fun onDraw() {
                if (done || !terminal.transcript().contains("NG_READY")) return
                done = true
                val elapsed = (SystemClock.elapsedRealtimeNanos() - start) / 1000
                if (again) {
                    reconnect = elapsed
                    view.post { terminal.resumeTiming() }
                } else {
                    first = elapsed
                    view.post {
                        terminal.detach()
                        val blank = TextView(activity)
                        activity.setContentView(blank)
                        blank.postDelayed({ display(SystemClock.elapsedRealtimeNanos(), true) }, 200)
                    }
                }
            }
        })
        activity.setContentView(view)
    }
}
