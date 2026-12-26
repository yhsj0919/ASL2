package dev.asl.ng

import android.content.Context
import android.content.res.Configuration
import android.util.AtomicFile
import dev.asl.ng.runtime.LinuxSpace
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

object FusionAppearance {
    @JvmStatic
    fun isDark(context: Context) = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
        Configuration.UI_MODE_NIGHT_YES

    @JvmStatic
    fun chromeColor(dark: Boolean) = (if (dark) 0xff1c1c1e else 0xfff2f2f2).toInt()

    @JvmStatic
    @Throws(IOException::class)
    fun environment(context: Context, space: LinuxSpace, session: File): Map<String, String> {
        if (listOf("/usr/lib/aarch64-linux-gnu", "/usr/lib64", "/usr/lib").none {
                space.guestPath("$it/libgtk-3.so.0").isFile
            }) return emptyMap()
        val appearance = File(session, "fusion-appearance")
        Files.createDirectories(appearance.toPath())
        val module = File(appearance, "libng-gtk-session-theme.so")
        copyAsset(context, "fusion-window.css", File(appearance, "window.css"))
        copyAsset(context, module.name, module)
        update(context, session)
        return mapOf("NG_FUSION_APPEARANCE" to appearance.path, "GTK_MODULES" to module.path, "GTK_CSD" to "1")
    }

    private fun copyAsset(context: Context, name: String, target: File) {
        context.assets.open(name).use { Files.copy(it, target.toPath(), StandardCopyOption.REPLACE_EXISTING) }
    }

    @JvmStatic
    @Throws(IOException::class)
    fun update(context: Context, session: File) {
        val appearance = File(session, "fusion-appearance")
        if (!appearance.isDirectory) return
        val file = AtomicFile(File(appearance, "color-scheme"))
        val output = file.startWrite()
        try {
            output.write((if (isDark(context)) "prefer-dark" else "default").toByteArray(Charsets.US_ASCII))
            file.finishWrite(output)
        } catch (error: IOException) {
            file.failWrite(output)
            throw error
        }
    }
}
