package dev.asl.ng

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.WindowManager
import androidx.activity.ComponentDialog
import androidx.compose.foundation.border
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme
import java.util.function.IntConsumer

internal data class HomeAction(val title: String, val callback: Runnable, val enabled: Boolean = true)

internal data class SpaceDialog(
    val title: String,
    val message: String? = null,
    val actions: List<HomeAction> = emptyList(),
    val input: Input? = null,
    val account: ((String, String) -> Unit)? = null,
    val dismissLabel: String = "返回",
    val anchor: androidx.compose.ui.unit.IntOffset? = null,
    val resumeName: String? = null,
) {
    data class Input(val hint: String, val value: String, val confirm: String, val submit: (String) -> Unit)
}

internal object WindowMenu {
    @JvmStatic
    fun options(activity: Activity, title: String, labels: Array<String>, selected: Int, choose: IntConsumer) {
        show(activity, SpaceDialog(title, actions = labels.mapIndexed { index, label ->
            HomeAction(if (index == selected) "$label · 已选" else label, Runnable { choose.accept(index) })
        }))
    }

    fun show(activity: Activity, model: SpaceDialog) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (model.message == null && model.input == null && model.account == null && model.actions.isNotEmpty()) {
            val anchor = when (activity) {
                is MainActivity -> activity.menuPoint
                is FusionActivity -> activity.menuPoint
                else -> androidx.compose.ui.unit.IntOffset.Zero
            }
            val root = activity.findViewById<android.view.ViewGroup>(android.R.id.content)
            val host = ComposeView(activity)
            host.setContent {
                MiuixTheme(if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                    SpaceDialog(model.copy(anchor = anchor)) { root.removeView(host) }
                }
            }
            root.addView(host, 1, 1)
            return
        }
        val menu = ComponentDialog(activity)
        menu.setContentView(ComposeView(menu.context).apply {
            setContent {
                MiuixTheme(if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                    SpaceDialogContent(model, menu::dismiss)
                }
            }
        })
        menu.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        menu.show()
        menu.window?.setLayout((activity.resources.displayMetrics.widthPixels * 0.85f).toInt()
            .coerceAtMost(FusionChrome.dp(activity, 400)), WindowManager.LayoutParams.WRAP_CONTENT)
    }
}

@Composable
internal fun SpaceDialog(model: SpaceDialog, dismiss: () -> Unit) {
    val point = model.anchor
    if (point != null && model.actions.isNotEmpty()) {
        val position = object : androidx.compose.ui.window.PopupPositionProvider {
            override fun calculatePosition(anchorBounds: androidx.compose.ui.unit.IntRect,
                windowSize: androidx.compose.ui.unit.IntSize, layoutDirection: androidx.compose.ui.unit.LayoutDirection,
                popupContentSize: androidx.compose.ui.unit.IntSize) = androidx.compose.ui.unit.IntOffset(
                    point.x.coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0)),
                    point.y.coerceIn(0, (windowSize.height - popupContentSize.height).coerceAtLeast(0)))
        }
        androidx.compose.ui.window.Popup(popupPositionProvider = position, onDismissRequest = dismiss,
            properties = androidx.compose.ui.window.PopupProperties(focusable = true)) {
            Card(Modifier.padding(12.dp).width(208.dp).shadow(10.dp, RoundedCornerShape(16.dp))) {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    model.message?.let { Text(it, Modifier.padding(16.dp), style = MiuixTheme.textStyles.body2) }
                    model.actions.forEach { action ->
                        AssociationRow(action.title, enabled = action.enabled) {
                            dismiss()
                            action.callback.run()
                        }
                    }
                }
            }
        }
        return
    }
    Dialog(onDismissRequest = dismiss) {
        SpaceDialogContent(model, dismiss)
    }
}

@Composable
internal fun SpaceDialogContent(model: SpaceDialog, dismiss: () -> Unit) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.then(if (model.account != null) Modifier.verticalScroll(rememberScrollState()) else Modifier).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(model.title, style = MiuixTheme.textStyles.title3)
                model.message?.let { Text(it) }
                if (model.actions.isNotEmpty()) {
                    Column(
                        Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        model.actions.forEach { action ->
                            Button(
                                onClick = { dismiss(); action.callback.run() },
                                enabled = action.enabled,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(action.title) }
                        }
                    }
                }
                model.account?.let { submit ->
                    var name by remember(model) { mutableStateOf(model.resumeName.orEmpty()) }
                    var password by remember(model) { mutableStateOf("") }
                    var confirmation by remember(model) { mutableStateOf("") }
                    val valid = name.matches(Regex("[a-z_][a-z0-9_-]{0,31}")) && name != "root"
                    val match = password.isNotBlank() && password == confirmation
                    val colors = MiuixTheme.colorScheme
                    val field = Modifier.fillMaxWidth().border(1.dp, colors.onSurface.copy(alpha=.25f),
                        RoundedCornerShape(14.dp)).padding(14.dp)
                    val style = MiuixTheme.textStyles.body1.copy(color = colors.onSurface)
                    Text("账号")
                    BasicTextField(name, { name = it }, field, singleLine = true, textStyle = style,
                        readOnly = model.resumeName != null)
                    if (name.isNotEmpty() && !valid) Text("请用小写字母或下划线开头，可含数字和短横线，不能使用 root")
                    for (repeat in listOf(false, true)) {
                        Text(if (repeat) "确认密码" else "密码")
                        BasicTextField(if (repeat) confirmation else password, { value ->
                            if (value.none { it.code in listOf(0, 10, 13) })
                                if (repeat) confirmation = value else password = value
                        }, field, singleLine = true, textStyle = style,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                    }
                    if (confirmation.isNotEmpty() && !match) Text("请确认密码非空且两次输入一致")
                    Button(onClick = { dismiss(); submit(name, password) }, enabled = valid && match,
                        modifier = Modifier.fillMaxWidth()) {
                        Text(if (model.resumeName == null) "创建用户并继续" else "设置密码并继续")
                    }
                }
                val input = model.input
                if (input != null) {
                    var value by remember(input) {
                        mutableStateOf(TextFieldValue(input.value, TextRange(0, input.value.length)))
                    }
                    val colors = MiuixTheme.colorScheme
                    BasicTextField(
                        value, { value = it },
                        modifier = Modifier.fillMaxWidth().border(1.dp, colors.onSurface).padding(12.dp),
                        textStyle = MiuixTheme.textStyles.body1.copy(color = colors.onSurface),
                        singleLine = true,
                        decorationBox = { field ->
                            Box {
                                if (value.text.isEmpty()) Text(input.hint)
                                field()
                            }
                        },
                    )
                    Button(onClick = { dismiss(); input.submit(value.text) }) { Text(input.confirm) }
                }
                Button(onClick = dismiss) { Text(model.dismissLabel) }
            }
        }
}
