package dev.asl.ng

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin

internal val SettingsIcon = navigationIcon("Settings") {
    for (point in 0 until 32) {
        val angle = (point * 360.0 / 32 - 90) * Math.PI / 180
        val radius = if (point % 4 in 1..2) 10 else 8
        val x = 12 + (radius * cos(angle)).toFloat()
        val y = 12 + (radius * sin(angle)).toFloat()
        if (point == 0) moveTo(x, y) else lineTo(x, y)
    }
    close()
    moveTo(15f, 12f)
    arcToRelative(3f, 3f, 0f, true, true, -6f, 0f)
    arcToRelative(3f, 3f, 0f, true, true, 6f, 0f)
}

internal val BackIcon = navigationIcon("Back") {
    moveTo(14f, 5f); lineTo(7f, 12f); lineTo(14f, 19f)
}

internal enum class MainDestination(val label: String, val icon: ImageVector) {
    DASHBOARD("看板", navigationIcon("Dashboard") {
        for ((x, y) in listOf(3f to 3f, 14f to 3f, 3f to 14f, 14f to 14f)) {
            moveTo(x, y); lineTo(x + 7, y); lineTo(x + 7, y + 7); lineTo(x, y + 7); close()
        }
    }),
    TERMINAL("终端", navigationIcon("Terminal") {
        moveTo(3f, 4f); lineTo(21f, 4f); lineTo(21f, 20f); lineTo(3f, 20f); close()
        moveTo(7f, 8f); lineTo(11f, 12f); lineTo(7f, 16f)
        moveTo(13f, 16f); lineTo(17f, 16f)
    }),
    APPLICATIONS("应用", navigationIcon("Applications") {
        moveTo(3f, 3f); lineTo(21f, 3f); lineTo(21f, 16f); lineTo(3f, 16f); close()
        moveTo(12f, 16f); lineTo(12f, 21f)
        moveTo(7f, 21f); lineTo(17f, 21f)
    }),
    DOCKER("Docker", navigationIcon("Containers") {
        moveTo(12f, 2f); lineTo(21f, 7f); lineTo(21f, 17f)
        lineTo(12f, 22f); lineTo(3f, 17f); lineTo(3f, 7f); close()
        moveTo(3f, 7f); lineTo(12f, 12f); lineTo(21f, 7f)
        moveTo(12f, 12f); lineTo(12f, 22f)
        moveTo(7.5f, 4.5f); lineTo(16.5f, 9.5f)
    }),
}

internal val AddIcon = navigationIcon("Add") {
    moveTo(12f, 4f); lineTo(12f, 20f)
    moveTo(4f, 12f); lineTo(20f, 12f)
}

internal val StopSpaceIcon = navigationIcon("Stop space") {
    moveTo(5f, 5f); lineTo(19f, 5f); lineTo(19f, 19f); lineTo(5f, 19f); close()
}

internal val MoreIcon = ImageVector.Builder("More", 24.dp, 24.dp, 24f, 24f).apply {
    path(fill = SolidColor(Color.Black)) {
        for (x in listOf(5f, 12f, 19f)) {
            moveTo(x - 2f, 12f)
            arcToRelative(2f, 2f, 0f, false, true, 4f, 0f)
            arcToRelative(2f, 2f, 0f, false, true, -4f, 0f)
            close()
        }
    }
}.build()

internal val SwitchIcon = navigationIcon("Switch space") {
    moveTo(6f, 9f); lineTo(12f, 15f); lineTo(18f, 9f)
}

private fun navigationIcon(name: String, draw: PathBuilder.() -> Unit): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round, pathBuilder = draw)
    }.build()
