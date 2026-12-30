package dev.asl.ng

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.text.InputType
import android.text.Selection
import android.text.SpannableStringBuilder
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast

/** Android clipboard and IME endpoint for the focused fusion compositor. */
internal class FusionInput(private val activity: FusionActivity) : AutoCloseable {
    private val clipboard = requireNotNull(activity.getSystemService(ClipboardManager::class.java))
    private val keyboard = requireNotNull(activity.getSystemService(InputMethodManager::class.java))
    private val listener = ClipboardManager.OnPrimaryClipChangedListener(::syncClipboard)
    private var lastClipboard: String? = null
    private var open = true
    private var syncEnabled = clipboardEnabled(activity)
    private var generation = 0
    private var regressionDistro: String? = null
    private var previousClipboard: ClipData? = null
    private var regressionPassed = false
    private var x11Regression = false
    private val editor = object : View(activity) {
        override fun onCheckIsTextEditor() = canType()
        override fun onCreateInputConnection(info: EditorInfo): BaseInputConnection? {
            if (!canType()) return null
            info.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            info.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            info.initialSelStart = 0
            info.initialSelEnd = 0
            return EditorConnection(this)
        }
    }.apply {
        alpha = 0f
        isFocusableInTouchMode = true
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    init { clipboard.addPrimaryClipChangedListener(listener) }

    fun editor(): View = editor
    private fun canType() = open && activity.textTargetReady()
    private fun active() = open && activity.hasWindowFocus()

    fun focusChanged() {
        if (regressionDistro == null) syncEnabled = clipboardEnabled(activity)
        generation++
        lastClipboard = null
        syncClipboard()
        keyboard.restartInput(editor)
        if (!canType()) keyboard.hideSoftInputFromWindow(editor.windowToken, 0)
    }

    private var autoShown = false
    private var keyboardRequested = false

    fun showKeyboard(automatic: Boolean = false) {
        if (!automatic) {
            keyboardRequested = true
            resumeKeyboardRequest()
            return
        }
        if (!active() || !canType()) return
        autoShown = true
        editor.requestFocus()
        keyboard.showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
    }

    // 可聚焦的弹出菜单会暂时拿走窗口焦点。手动请求只在焦点交还且
    // 输入代理完成挂接后消费一次，不让普通点按或后台恢复触发补弹。
    fun resumeKeyboardRequest() {
        if (!keyboardRequested || !open) return
        editor.post {
            if (!keyboardRequested || !active()) return@post
            keyboardRequested = false
            if (!canType()) {
                Toast.makeText(activity, "请先点按应用中的输入框", Toast.LENGTH_SHORT).show()
                return@post
            }
            autoShown = false
            if (!editor.requestFocus() || !keyboard.showSoftInput(editor, 0))
                Toast.makeText(activity, "无法打开键盘，请重新点按输入框", Toast.LENGTH_SHORT).show()
        }
    }

    fun cancelKeyboardRequest() { keyboardRequested = false }

    fun hideAutomaticKeyboard() {
        if (!autoShown || !active()) return
        autoShown = false
        keyboard.hideSoftInputFromWindow(editor.windowToken, 0)
    }

    // 设置页和不同融合窗口分属不同进程。在菜单收起或切回前台时同步实际开关。
    fun refreshClipboard() {
        if (regressionDistro == null) {
            val enabled = clipboardEnabled(activity)
            if (syncEnabled != enabled) lastClipboard = null
            syncEnabled = enabled
        }
        syncClipboard()
    }

    fun setClipboardSync(enabled: Boolean) {
        try {
            setClipboardEnabled(activity, enabled)
        } catch (_: java.io.IOException) {
            Toast.makeText(activity, "无法保存剪贴板设置", Toast.LENGTH_SHORT).show()
            return
        }
        lastClipboard = null
        refreshClipboard()
        val text = when {
            syncEnabled != enabled -> "无法保存剪贴板设置"
            enabled -> "已开启双向剪贴板"
            else -> "已关闭双向剪贴板"
        }
        Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
    }

    private fun androidText(): String? {
        val clip = clipboard.primaryClip ?: return null
        if (clip.itemCount == 0 || clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
            return null
        return clip.getItemAt(0).text?.toString()
    }

    fun syncClipboard() {
        if (!active() || !syncEnabled) return
        val text = androidText() ?: return
        if (text.length <= 65536 && text != lastClipboard && activity.sendClipboard(text)) lastClipboard = text
    }

    fun startClipboardRegression(distro: String, x11: Boolean) {
        if (regressionDistro != null || !active()) return
        regressionDistro = distro
        x11Regression = x11
        previousClipboard = clipboard.primaryClip
        if (androidText() in setOf("Android-debian-剪贴板", "Linux-debian-回传", "Android-fedora-剪贴板", "Linux-fedora-回传"))
            previousClipboard = null
        syncEnabled = true
        clipboard.setPrimaryClip(ClipData.newPlainText("NG clipboard test", "Android-$distro-剪贴板"))
        syncClipboard()
    }

    fun fromGuest(text: String) {
        if (!active() || !syncEnabled || text.isEmpty()) return
        lastClipboard = text
        if (text != androidText()) clipboard.setPrimaryClip(ClipData.newPlainText("Linux", text))
        val distro = regressionDistro ?: return
        val actual = androidText()
        if (x11Regression && actual?.startsWith("Linux-") == true) {
            Log.i("NGClipboardQA", "XWayland selection observed: chars=${actual.length}, " +
                "prefix=${actual.startsWith("Linux-$distro-回传")}")
        }
        if (!regressionPassed && matchesRegressionReturn(actual)) {
            Log.i("NGClipboardQA", distro + (if (x11Regression) " XWayland" else "") + " Linux to Android PASS")
            regressionPassed = true
            restoreRegressionClipboard()
        }
    }

    fun handlePaste(event: KeyEvent): Boolean {
        if (!active() || !syncEnabled) return false
        if (event.action == KeyEvent.ACTION_DOWN &&
            ((event.keyCode == KeyEvent.KEYCODE_V && event.isCtrlPressed) ||
                (event.keyCode == KeyEvent.KEYCODE_INSERT && event.isShiftPressed))) syncClipboard()
        if (event.keyCode != KeyEvent.KEYCODE_PASTE) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            syncClipboard()
            activity.pasteKey()
        }
        return true
    }

    private fun matchesRegressionReturn(text: String?): Boolean {
        val expected = "Linux-$regressionDistro-回传"
        return expected == text || (x11Regression && expected == text?.trimEnd())
    }

    fun restoreRegressionClipboard() {
        val distro = regressionDistro ?: return
        if (!active()) return
        val current = androidText()
        if (current == "Android-$distro-剪贴板" || matchesRegressionReturn(current)) {
            previousClipboard?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip()
        }
    }

    override fun close() {
        restoreRegressionClipboard()
        open = false
        clipboard.removePrimaryClipChangedListener(listener)
        keyboard.hideSoftInputFromWindow(editor.windowToken, 0)
    }

    private inner class EditorConnection(view: View) : BaseInputConnection(view, true) {
        private val target = generation
        private val buffer = SpannableStringBuilder().apply { Selection.setSelection(this, 0) }
        private var composing = ""
        private fun valid() = target == generation && active() && canType()
        override fun getEditable() = buffer

        override fun setComposingText(text: CharSequence?, position: Int): Boolean {
            if (!valid()) return false
            super.setComposingText(text, position)
            composing = text?.toString().orEmpty()
            activity.sendText(composing, true)
            selectionChanged()
            return true
        }

        override fun commitText(text: CharSequence?, position: Int): Boolean {
            if (!valid()) return false
            super.finishComposingText()
            composing = ""
            buffer.clear()
            Selection.setSelection(buffer, 0)
            if (text == null) return true
            if (text.contentEquals("\n")) activity.editKey(28) else activity.sendText(text.toString(), false)
            selectionChanged()
            return true
        }

        private fun selectionChanged() {
            keyboard.updateSelection(editor, Selection.getSelectionStart(buffer), Selection.getSelectionEnd(buffer),
                getComposingSpanStart(buffer), getComposingSpanEnd(buffer))
        }

        override fun finishComposingText(): Boolean =
            if (composing.isEmpty()) super.finishComposingText() else commitText(composing, 1)

        override fun deleteSurroundingText(before: Int, after: Int): Boolean {
            if (!valid()) return false
            for (index in 0 until minOf(before, 1024)) activity.editKey(14)
            for (index in 0 until minOf(after, 1024)) activity.editKey(111)
            return true
        }

        override fun deleteSurroundingTextInCodePoints(before: Int, after: Int) = deleteSurroundingText(before, after)

        override fun performEditorAction(actionCode: Int): Boolean {
            if (!valid() || !finishComposingText()) return false
            activity.editKey(28)
            return true
        }
    }
}
