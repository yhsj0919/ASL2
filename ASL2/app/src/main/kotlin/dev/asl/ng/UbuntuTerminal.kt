package dev.asl.ng

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.system.ErrnoException
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.LinuxSpace
import java.util.function.Consumer
import java.util.function.IntConsumer
import kotlin.math.roundToInt

internal class UbuntuTerminal private constructor(
    context: Context,
    launch: LinuxSpace.Launch,
    private val onExit: IntConsumer?,
    private val execution: GuestExecution?,
    private val onOutcome: Consumer<GuestExecution.Outcome>?,
) : TerminalSessionClient, TerminalViewClient, AutoCloseable {
    private val context = context.applicationContext
    private val session = TerminalSession(launch.executable(), launch.cwd(), launch.arguments(), launch.environment(), 3000, this)
    private var finished = false
    private var terminalView: TerminalView? = null
    private var onOutput = Runnable {}
    val view: TerminalView get() = checkNotNull(terminalView)

    constructor(context: Context, onExit: IntConsumer) : this(context, LinuxSpace(context).launch(), onExit, Runnable {})

    constructor(context: Context, launch: LinuxSpace.Launch, onExit: IntConsumer, onOutput: Runnable) :
        this(context, launch, onExit) { attach(context, onOutput) }

    constructor(context: Context, launch: LinuxSpace.Launch, onExit: IntConsumer) :
        this(context, launch, onExit, null, null)

    constructor(context: Context, execution: GuestExecution, onOutcome: Consumer<GuestExecution.Outcome>) :
        this(context, execution.launch(), null, execution, onOutcome)

    fun attach(context: Context, onOutput: Runnable) {
        this.onOutput = onOutput
        terminalView = TerminalView(context, null).apply {
            setBackgroundColor(Color.BLACK)
            setTextSize((15 * context.resources.displayMetrics.scaledDensity).roundToInt())
            setTerminalViewClient(this@UbuntuTerminal)
            isFocusableInTouchMode = true
        }
        view.attachSession(session)
    }

    fun detach() {
        terminalView = null
        onOutput = Runnable {}
    }

    fun transcript(): String = session.emulator?.screen?.transcriptText.orEmpty()
    fun resumeTiming() { session.write("\n") }
    fun interrupt() { if (session.isRunning) session.writeCodePoint(false, 3) }

    override fun close() {
        if (finished) return
        if (execution == null) {
            if (session.pid > 0) session.finishIfRunning()
        } else if (session.pid > 0) {
            try {
                execution.stop(session.pid)
            } catch (error: ErrnoException) {
                Log.e("NGGuest", "Unable to request session stop", error)
            }
        } else if (session.emulator == null) {
            execution.discard()
            finished = true
            onOutcome?.accept(GuestExecution.Outcome(GuestExecution.Kind.STOPPED, 0))
        }
    }

    override fun onTextChanged(value: TerminalSession) {
        terminalView?.let { it.onScreenUpdated(); onOutput.run() }
    }

    override fun onTitleChanged(value: TerminalSession) = Unit

    override fun onSessionFinished(value: TerminalSession) {
        terminalView?.onScreenUpdated()
        if (value !== session || finished) return
        finished = true
        if (execution == null) onExit?.accept(value.exitStatus)
        else onOutcome?.accept(execution.finish(value.exitStatus))
    }

    override fun onCopyTextToClipboard(value: TerminalSession, text: String) {
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Ubuntu", text))
    }

    override fun onPasteTextFromClipboard(value: TerminalSession) {
        val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip ?: return
        if (clip.itemCount == 0) return
        val bytes = clip.getItemAt(0).coerceToText(context)?.toString()?.toByteArray() ?: return
        value.write(bytes, 0, bytes.size)
    }

    override fun onBell(value: TerminalSession) = Unit
    override fun onColorsChanged(value: TerminalSession) { terminalView?.invalidate() }
    override fun onTerminalCursorStateChange(active: Boolean) = Unit
    override fun getTerminalCursorStyle(): Int? = TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK
    override fun onScale(scale: Float) = 1f

    override fun onSingleTapUp(event: MotionEvent) {
        terminalView?.let {
            it.requestFocus()
            it.context.getSystemService(InputMethodManager::class.java)?.showSoftInput(it, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    override fun shouldBackButtonBeMappedToEscape() = false
    override fun shouldEnforceCharBasedInput() = false
    override fun shouldUseCtrlSpaceWorkaround() = false
    override fun isTerminalViewSelected() = true
    override fun copyModeChanged(active: Boolean) = Unit

    override fun onKeyDown(code: Int, event: KeyEvent, value: TerminalSession): Boolean {
        if (code != KeyEvent.KEYCODE_PASTE) return false
        if (event.repeatCount == 0) onPasteTextFromClipboard(value)
        return true
    }

    override fun onKeyUp(code: Int, event: KeyEvent) = false
    override fun onLongPress(event: MotionEvent) = false
    override fun readControlKey() = false
    override fun readAltKey() = false
    override fun readShiftKey() = false
    override fun readFnKey() = false
    override fun onCodePoint(code: Int, ctrlDown: Boolean, value: TerminalSession) = false
    override fun onEmulatorSet() { terminalView?.onScreenUpdated() }
    override fun logError(tag: String, text: String) { Log.e(tag, text) }
    override fun logWarn(tag: String, text: String) { Log.w(tag, text) }
    override fun logInfo(tag: String, text: String) { Log.i(tag, text) }
    override fun logDebug(tag: String, text: String) { Log.d(tag, text) }
    override fun logVerbose(tag: String, text: String) { Log.v(tag, text) }
    override fun logStackTraceWithMessage(tag: String, text: String, failure: Exception) { Log.e(tag, text, failure) }
    override fun logStackTrace(tag: String, failure: Exception) { Log.e(tag, "Terminal error", failure) }
}
