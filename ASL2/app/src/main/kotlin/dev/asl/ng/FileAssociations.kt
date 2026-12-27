package dev.asl.ng

import android.content.Context
import android.webkit.MimeTypeMap
import dev.asl.ng.runtime.Fusion
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import java.io.DataOutputStream
import java.io.InputStream
import java.util.Locale
import org.json.JSONObject

private const val DEFAULTS_BEGIN = "# ASL2 defaults begin"
private const val DEFAULTS_END = "# ASL2 defaults end"
private const val CHOICE = "# ASL2 choice "

/** Run as the selected account so NG resolves managed files and their ownership. */
internal class FileAssociations(context: Context, private val space: LinuxSpace) {
    private val account = SpaceAccounts(space).selected() ?: error("请先设置默认普通用户")
    val uid = account.uid()
    private val prefs = context.getSharedPreferences(prefName(space), Context.MODE_PRIVATE)
    private val prefix = "$uid."
    private val identity = LinuxSpace.Identity(uid, account.gid(), account.groups())

    private val helper by lazy {
        context.assets.open("file-associations.py").bufferedReader().use { it.readText() }
    }

    private fun run(action: String, name: String? = null, write: (DataOutputStream) -> Unit = {}): JSONObject {
        val command = listOfNotNull("/usr/bin/bash", "-ec", "exec /usr/bin/python3 -IBS -c \"\$@\"",
            "asl-defaults", helper, account.home(), action, name)
        return space.startCommandAs(identity, command, emptyMap()).use {
            DataOutputStream(it.input().buffered()).use(write)
            val result = it.output().bufferedReader().readText()
            check(it.await().succeeded()) { result.trim().ifBlank { "无法写入 Linux 用户文件" } }
            JSONObject(result)
        }
    }

    fun importDocument(name: String, source: InputStream): String {
        require(name.isNotBlank() && name !in setOf(".", "..") && !name.contains('/') && !name.contains('\u0000'))
        return run("import", name) { stream ->
            // An aborted content provider must not publish a truncated file as a successful import.
            val buffer = ByteArray(65536)
            while (true) {
                val count = source.read(buffer)
                if (count < 0) break
                if (count > 0) {
                    stream.writeInt(count)
                    stream.write(buffer, 0, count)
                }
            }
            stream.writeInt(0)
        }.getString("result")
    }

    private var choices: Map<String, String> = emptyMap()

    fun saved() = choices

    /** Called on the IO dispatcher. A restored space may have a new Android slot. */
    fun load(apps: List<Fusion.App>) {
        choices = readChoices(run("read").getJSONObject("result"), apps)
    }

    private fun readChoices(files: JSONObject, apps: List<Fusion.App>): Map<String, String> {
        val installed = apps.mapTo(mutableSetOf()) { it.id() }
        fun valid(type: String, id: String) = normalizeKey(type) == type && id in installed &&
            id.endsWith(".desktop") && id.none { it.isISOControl() || it in ";=" }
        val lines = files.optString("mimeapps.list").lines()
        val start = lines.indexOf(DEFAULTS_BEGIN)
        val end = lines.indexOf(DEFAULTS_END)
        // A reused space number must never inherit Android preferences on its own.
        if (start < 0 || end <= start) return emptyMap()
        val block = lines.subList(start + 1, end)
        val recorded = block.any { it.startsWith(CHOICE) }
        val accountMarker = if (recorded) "$CHOICE$uid " else ""
        val selected = mutableMapOf<String, String>()
        for (line in block) {
            if (!line.startsWith(accountMarker)) continue
            val type = line.removePrefix(accountMarker).substringBefore('=')
            val id = line.substringAfter('=', "").substringBefore(';')
            if (valid(type, id)) selected[type] = id
        }
        if (recorded) return selected

        // Old backups contain only expanded MIME entries. Recover wildcard and
        // extension keys from this account's old preferences only on an exact match.
        val legacy = prefs.all.entries.mapNotNull { (key, value) ->
            val type = key.removePrefix(prefix)
            if (key.startsWith(prefix) && value is String && valid(type, value)) type to value else null
        }.toMap()
        if (selected.isNotEmpty() && nativeDefaults(legacy, apps) == selected) return legacy
        if (selected[browserType] == selected[secureBrowserType]) selected.remove(secureBrowserType)
        return selected
    }

    private fun nativeDefaults(choices: Map<String, String>, apps: List<Fusion.App>): Map<String, String> {
        val native = mutableMapOf<String, String>()
        for ((type, id) in choices.entries.sortedBy { if (it.key.endsWith("/*")) 0 else 1 }) {
            val entry = apps.firstOrNull { it.id() == id } ?: continue
            require(id.endsWith(".desktop") && id.none { it.isISOControl() || it in ";=" })
            when {
                type == browserType -> {
                    native[browserType] = id
                    native[secureBrowserType] = id
                }
                type.endsWith("/*") -> entry.mimeTypes().filter {
                    it.startsWith(type.dropLast(1)) && normalizeKey(it) == it && !it.endsWith("/*")
                }.forEach { native[it] = id }
                type.startsWith('.') -> mimeForExtension(type.drop(1))?.let { native[it] = id }
                else -> native[type] = id
            }
        }
        return native
    }

    fun set(key: String, app: Fusion.App?) {
        require(normalizeKey(key) == key)
        check(SpaceAccounts(space).selected()?.uid() == uid) { "默认用户已更改，请重新打开设置" }
        val apps = Fusion(space).apps()
        check(app == null || apps.any { it.id() == app.id() }) { "所选应用已不可用，请重新打开设置" }
        val previous = run("read").getJSONObject("result")
        val next = readChoices(previous, apps).toMutableMap()
        if (app == null) next.remove(key) else next[key] = app.id()
        val native = nativeDefaults(next, apps)
        val relayed = native.keys.filter {
            it == "inode/directory" || (it.startsWith("x-scheme-handler/") &&
                it.substringAfter('/').matches(Regex("[a-z][a-z0-9+.\\-]*")))
        }.associateWith { "asl-ng-open.desktop" }
        // KDE uses the Linux application directly. Only an ASL fusion session has
        // a window dispatcher and XDG_CURRENT_DESKTOP=ASL.
        val legacy = """
            [Desktop Entry]
            Type=Application
            Name=ASL2
            NoDisplay=true
            OnlyShowIn=ASL;
            Exec=/usr/bin/python3 /run/ng-display/open-target.py %u
        """.trimIndent() + "\n"
        val relay = if (relayed.isEmpty()) "" else legacy + "X-ASL2-Managed=1\nMimeType=" +
            relayed.keys.sorted().joinToString(";", postfix = ";")
        fun defaults(name: String, changes: Map<String, String>): String {
            val current = if (previous.isNull(name)) "" else previous.getString(name)
            // Keep the original keys in the same atomic file as the expanded
            // MIME entries. Linux clients ignore comments, backups preserve them.
            val metadata = if (name == "mimeapps.list") next.toSortedMap().map { (type, id) ->
                "$CHOICE$uid $type=$id"
            } else emptyList()
            return mergeDefaults(current, changes, metadata)
        }
        val payload = JSONObject()
            .put("previous", previous)
            .put("mimeapps.list", defaults("mimeapps.list", native))
            .put("asl-mimeapps.list", defaults("asl-mimeapps.list", relayed))
            .put("relay", relay)
            .put("legacy", legacy)
        run("write") { it.write(payload.toString().toByteArray()) }
        choices = next
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith(prefix) }.forEach { editor.remove(it) }
        editor.apply()
    }

    fun resolve(apps: List<Fusion.App>, mime: String, name: String): Fusion.App? {
        val normalized = mime.substringBefore(';').trim().lowercase(Locale.ROOT)
        val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val keys = listOfNotNull(
            extension.takeIf { it.isNotEmpty() }?.let { ".$it" },
            normalized,
            normalized.substringBefore('/') + "/*",
        )
        load(apps)
        for (key in keys) {
            val preferred = choices[key] ?: continue
            apps.firstOrNull { it.id() == preferred }?.let { return it }
        }
        return apps.firstOrNull { normalized in it.mimeTypes() }
            ?: if (normalized.startsWith("text/")) apps.firstOrNull { "text/plain" in it.mimeTypes() } else null
    }

    companion object {
        const val browserType = "x-scheme-handler/http"
        const val secureBrowserType = "x-scheme-handler/https"
        private fun prefName(space: LinuxSpace) = "associations-${space.id().distribution()}-${space.id().number()}"
        fun clear(context: Context, space: LinuxSpace) {
            context.getSharedPreferences(prefName(space), Context.MODE_PRIVATE).edit().clear().apply()
        }

        fun normalizeKey(value: String): String? {
            val key = value.trim().lowercase(Locale.ROOT)
            if (key.matches(Regex("[a-z0-9][a-z0-9.+_-]*/(?:[a-z0-9][a-z0-9.+_-]*|\\*)"))) return key
            val extension = key.removePrefix(".")
            return extension.takeIf { it.matches(Regex("[a-z0-9][a-z0-9_+-]{0,31}")) }?.let { ".$it" }
        }
    }
}

internal fun mimeForExtension(extension: String): String? = when (extension) {
    "md", "markdown" -> "text/markdown"
    "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
}

/** Keep user-defined sections and restore overwritten defaults on deselection. */
internal fun mergeDefaults(source: String, overrides: Map<String, String>, metadata: List<String> = emptyList()): String {
    val start = DEFAULTS_BEGIN
    if (overrides.isEmpty() && metadata.isEmpty() && start !in source) return source
    val end = DEFAULTS_END
    val backup = "# ASL2 previous "
    val result = mutableListOf<String>()
    var section = false
    var skip = false
    var insertion = -1
    for (raw in source.lines()) {
        if (section && raw == start) { skip = true; continue }
        if (skip && raw == end) { skip = false; continue }
        if (skip) continue
        if (raw.startsWith('[')) section = raw.trim() == "[Default Applications]"
        val line = if (section) raw.removePrefix(backup) else raw
        result += if (section && line.substringBefore('=').trim() in overrides) backup + line else line
        if (line.trim() == "[Default Applications]") insertion = result.size
    }
    check(!skip) { "现有默认应用配置不完整，请先检查 mimeapps.list" }
    if (overrides.isNotEmpty() || metadata.isNotEmpty()) {
        if (insertion < 0) {
            result.add(0, "[Default Applications]")
            insertion = 1
        }
        result.addAll(insertion, listOf(start) + metadata + overrides.toSortedMap().map { (type, id) -> "$type=$id;" } + end)
    }
    return result.joinToString("\n").trimEnd('\n') + "\n"
}
