package dev.asl.ng

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.caverock.androidsvg.PreserveAspectRatio
import com.caverock.androidsvg.SVG
import dev.asl.ng.runtime.Fusion
import dev.asl.ng.runtime.LinuxSpace
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun ApplicationCenter(
    space: LinuxSpace,
    actions: List<HomeAction>,
    message: String,
    open: (Fusion.App) -> Unit,
    menu: (Fusion.App) -> Unit,
    modifier: Modifier = Modifier,
) {
    var refresh by remember { mutableIntStateOf(0) }
    val catalog by produceState<Result<List<Fusion.App>>?>(null, space, refresh) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                Fusion(space).apply { if (refresh > 0) invalidateApps() }.apps()
            }
        }
    }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(104.dp),
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    actions.forEach { action ->
                        Button(onClick = action.callback::run, enabled = action.enabled) { Text(action.title) }
                    }
                    Spacer(Modifier.weight(1f))
                    Button(onClick = { refresh++ }) { Text("刷新") }
                }
                if (message.isNotBlank()) Text(message)
            }
        }
        val applications = catalog?.getOrNull()
        if (applications.isNullOrEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Text(when {
                    catalog == null -> "正在读取应用…"
                    catalog?.isFailure == true -> "无法读取融合应用列表"
                    else -> "当前空间没有已安装的图形应用"
                }, Modifier.padding(vertical = 10.dp))
            }
        } else items(applications, key = Fusion.App::id) { app ->
            val colors = MiuixTheme.colorScheme
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
                    .combinedClickable(
                        onClick = { open(app) },
                        onLongClickLabel = "应用操作",
                        onLongClick = { menu(app) },
                    ).padding(vertical = 10.dp, horizontal = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier.size(58.dp).clip(RoundedCornerShape(17.dp)).background(colors.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    key(space, app.icon(), refresh) { ApplicationIcon(space, app.icon()) }
                }
                Text(app.title(), style = MiuixTheme.textStyles.body2, textAlign = TextAlign.Center,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun ApplicationIcon(space: LinuxSpace, icon: String?) {
    val image by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, space, icon) {
        value = withContext(Dispatchers.IO) {
            loadIcon(space, icon)?.asImageBitmap()
        }
    }
    val bitmap = image
    if (bitmap != null) Image(bitmap, contentDescription = null, Modifier.size(38.dp))
    else Icon(MainDestination.APPLICATIONS.icon, contentDescription = null, Modifier.size(30.dp),
        tint = MiuixTheme.colorScheme.primary)
}

private fun loadIcon(space: LinuxSpace, icon: String?): Bitmap? {
    if (icon.isNullOrBlank()) return null
    val candidates = if (icon.startsWith("/")) sequenceOf(icon) else {
        if (!icon.matches(Regex("[A-Za-z0-9_.+-]{1,160}"))) return null
        sequence {
            for (size in listOf("48x48", "64x64", "32x32", "128x128", "256x256", "scalable")) {
                yield("/usr/share/icons/hicolor/$size/apps/$icon.png")
                yield("/usr/share/icons/hicolor/$size/apps/$icon.svg")
            }
            yield("/usr/share/pixmaps/$icon")
            yield("/usr/share/pixmaps/$icon.png")
            yield("/usr/share/pixmaps/$icon.svg")
            // 一些桌面应用只在系统主题中提供通用图标。优先使用应用自带的资源，
            // 缺失时按主题的目录布局查找，避免递归扫描整个图标库。
            for (group in listOf("apps", "preferences")) {
                for (size in listOf(48, 64, 32)) {
                    yield("/usr/share/icons/breeze/$group/$size/$icon.svg")
                }
            }
            for (group in listOf("apps", "categories")) {
                yield("/usr/share/icons/Adwaita/scalable/$group/$icon.svg")
                yield("/usr/share/icons/Adwaita/48x48/$group/$icon.png")
            }
        }
    }
    return candidates.firstNotNullOfOrNull { path ->
        // 主题可能通过相对软链接提供别名。每次都由空间解析路径，损坏的候选不挡住后续图标。
        runCatching {
            val file = space.guestPath(path)
            if (file.isFile && file.length() in 1..1_048_576) decodeIcon(file) else null
        }.getOrNull()
    }
}

private fun decodeIcon(file: File): Bitmap? {
    if (file.extension.equals("svg", ignoreCase = true)) {
        val size = 144
        val svg = file.inputStream().use(SVG::getFromInputStream)
        val width = svg.documentWidth
        val height = svg.documentHeight
        // AndroidSVG 会按根元素的固定宽高绘制，单独放大 Picture 会让 48px 图标缩在左上角。
        // 先保留原始坐标系，再让视口占满画布，非方形图标等比居中。
        if (svg.documentViewBox == null && width > 0 && height > 0) svg.setDocumentViewBox(0f, 0f, width, height)
        svg.setDocumentWidth(size.toFloat())
        svg.setDocumentHeight(size.toFloat())
        svg.setDocumentPreserveAspectRatio(PreserveAspectRatio.LETTERBOX)
        val picture = svg.renderToPicture(size, size)
        return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { Canvas(it).drawPicture(picture) }
    }
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, options)
    if (options.outWidth !in 1..8192 || options.outHeight !in 1..8192) return null
    options.inJustDecodeBounds = false
    options.inSampleSize = Integer.highestOneBit(maxOf(options.outWidth, options.outHeight) / 144).coerceAtLeast(1)
    return BitmapFactory.decodeFile(file.path, options)
}
