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
                    ApplicationIcon(space, app.icon())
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
            findIcon(space, icon)?.let { file -> runCatching { decodeIcon(file)?.asImageBitmap() }.getOrNull() }
        }
    }
    val bitmap = image
    if (bitmap != null) Image(bitmap, contentDescription = null, Modifier.size(38.dp))
    else Icon(MainDestination.APPLICATIONS.icon, contentDescription = null, Modifier.size(30.dp),
        tint = MiuixTheme.colorScheme.primary)
}

private fun findIcon(space: LinuxSpace, icon: String?): File? {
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
        }
    }
    return candidates.mapNotNull { path -> runCatching { space.guestPath(path) }.getOrNull() }
        .firstOrNull { it.isFile && it.length() in 1..1_048_576 }
}

private fun decodeIcon(file: File): Bitmap? {
    if (file.extension.equals("svg", ignoreCase = true)) {
        val size = 144
        val svg = file.inputStream().use(SVG::getFromInputStream)
        val width = svg.documentWidth
        val height = svg.documentHeight
        if (svg.documentViewBox == null && width > 0 && height > 0) svg.setDocumentViewBox(0f, 0f, width, height)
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
