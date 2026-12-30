package dev.asl.components.docker

import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.FutureTask
import org.json.JSONObject

/** Always resolve the account and Unix socket in the selected space. */
class LocalDocker(private val space: LinuxSpace) {
    enum class Action(val command: String) { START("start"), STOP("stop"), RESTART("restart") }
    data class Usage(val rssKiB: Long, val threads: Int, val cpuMillis: Long)
    suspend fun usage(snapshot: Snapshot): Map<String, Usage> {
        val ids = snapshot.containers.filter { it.state == "running" && ID.matches(it.id) }.map { it.id }
        if (ids.isEmpty()) return emptyMap()
        val ticks = android.system.Os.sysconf(android.system.OsConstants._SC_CLK_TCK)
        if (ticks <= 0) return emptyMap()
        return execute("usage", requireNotNull(snapshot.socket), "-", snapshot.user, *ids.toTypedArray())
            .mapNotNull { line ->
                val v = line.split('|')
                if (v.size != 4 || v[0] !in ids) return@mapNotNull null
                v[0] to Usage(v[1].toLongOrNull() ?: return@mapNotNull null,
                    v[2].toIntOrNull() ?: return@mapNotNull null,
                    (v[3].toLongOrNull() ?: return@mapNotNull null) * 1000 / ticks)
            }.toMap()
    }
    data class Container(val id: String, val name: String, val image: String, val state: String)
    data class Snapshot(
        val user: String, val client: String?, val compose: String?, val buildx: String?,
        val engine: String?, val socket: String?, val storage: String?, val containers: List<Container>,
        val failure: String?, val installed: Boolean, val images: List<String>,
        val componentErrors: List<String> = emptyList(),
    )

    suspend fun inspect(): Snapshot {
        val lines = execute("inspect")
        fun field(name: String) = lines.firstOrNull { it.startsWith("$name=") }
            ?.substringAfter('=')?.takeIf(String::isNotBlank)
        val rows = lines.filter { it.startsWith("item=") }.map {
            val fields = it.substringAfter('=').split('|')
            if (fields.size != 4 || !ID.matches(fields[0])) throw IOException("无法读取容器信息")
            Container(fields[0], fields[1], fields[2], fields[3])
        }
        return Snapshot(field("user") ?: throw IOException("未读取到当前空间用户"),
            field("client"), field("compose"), field("buildx"), field("engine"), field("socket"),
            field("storage"), rows, field("failure"), field("service") == "installed",
            lines.filter { it.startsWith("image=") }.map { it.substringAfter('=') }.distinct(),
            lines.filter { it.startsWith("componentError=") }.map { it.substringAfter('=') })
    }

    suspend fun change(snapshot: Snapshot, container: Container, action: Action) {
        require(container in snapshot.containers && ID.matches(container.id))
        val socket = requireNotNull(snapshot.socket)
        val result = execute(action.command, socket, container.id, snapshot.user)
        if ("done=${container.id}" !in result) throw IOException("操作未完成，请刷新本空间的容器列表")
    }

    data class Project internal constructor(
        val name: String, val services: List<String>, val images: List<String>,
        val missing: List<String>, internal val yaml: ByteArray, val access: List<String>
    )

    suspend fun loadImage(snapshot: Snapshot, open: () -> InputStream) {
        execute("load", requireNotNull(snapshot.socket), "-", snapshot.user, input = open)
    }

    suspend fun preview(snapshot: Snapshot, fileId: String, open: () -> InputStream): Project {
        val yaml = runInterruptible(Dispatchers.IO) {
            open().use { it.readNBytes(1024 * 1024 + 1) }
        }
        if (yaml.isEmpty() || yaml.size > 1024 * 1024 || 0.toByte() in yaml)
            throw IOException("请选择不超过 1 MiB 的 Compose 文本配置")
        // An Android document identifier is stable across edits. It never
        // becomes a guest pathname or a command line argument.
        val digest = MessageDigest.getInstance("SHA-256").digest(fileId.toByteArray())
        val name = "asl-" + digest.take(8).joinToString("") { "%02x".format(it) }
        val lines = execute("config", requireNotNull(snapshot.socket), name, snapshot.user,
            input = { yaml.inputStream() })
        val json = lines.dropWhile { it.trim() != "{" }.joinToString("\n")
        val config = JSONObject(json)
        val services = config.optJSONObject("services")
            ?: throw IOException("无法读取 Compose 的服务配置")
        val keys = services.keys().asSequence().sorted().toList()
        if (keys.isEmpty()) throw IOException("没有可启动的服务")
        val access = mutableListOf<String>()
        val bridge = dev.asl.ng.runtime.GuestBridge.translate(config,name,access)
        val images = keys.map { key ->
            val service = services.getJSONObject(key)
            if (service.has("build") || service.optBoolean("privileged") || service.has("devices") ||
                service.has("cap_add") || service.has("volumes_from") ||
                service.has("secrets") || service.has("configs") || service.has("ports"))
                throw IOException("仅支持本地镜像和本机 TCP 发布，不支持构建、提权或宿主挂载")
            service.optJSONArray("volumes")?.let { mounts ->
                if (mounts.length() > 16) throw IOException("最多支持 16 个卷")
                val targets = mutableSetOf<String>()
                for (i in 0 until mounts.length()) {
                    val mount = mounts.optJSONObject(i)
                    val target = mount?.optString("target").orEmpty()
                    val src = mount?.optString("source").orEmpty()
                    val spec = config.optJSONObject("volumes")?.optJSONObject(src)
                    if (mount == null || spec == null ||
                        mount.optString("type") != "volume" || !target.matches(Regex("(/[A-Za-z0-9_-][A-Za-z0-9_.-]*)+")) ||
                        target.length >= 128 || targets.any { it == target || it.startsWith("$target/") || target.startsWith("$it/") } ||
                        mount.optBoolean("read_only") || mount.optJSONObject("volume")?.has("subpath") == true ||
                        spec.optBoolean("external") || spec.has("driver_opts") || spec.optString("driver", "local") != "local" ||
                        spec.optString("name") != "${name}_$src" || service.optString("runtime") != "ng")
                        throw IOException("仅支持独立目录的项目本地命名卷，请勿指定子路径")
                    targets.add(target)
                    access.add("$key  ·  $src → $target（持久读写）")
                }
            }
            val annotations = service.optJSONObject("annotations")
            annotations?.optString("dev.asl.ng.publish")?.takeIf { it.isNotEmpty() }?.let {
                access.add("$key  ·  127.0.0.1:$it")
            }
            if (annotations?.optString("dev.asl.ng.outbound") == "ipv4") access.add("$key  ·  允许 IPv4 出站")
            service.optString("image").takeIf { it.isNotBlank() }
                ?: throw IOException("请为每个服务指定本地镜像")
        }.distinct()
        val missing = images.filter { ref ->
            val normalized = if (':' !in ref.substringAfterLast('/')) ref + ":latest" else ref
            normalized !in snapshot.images && ref !in snapshot.images
        }
        val normalized = if (bridge) config.toString().replace("$", "$").toByteArray() else yaml
        return Project(name, keys, images, missing, normalized, access)
    }

    suspend fun apply(snapshot: Snapshot, project: Project, down: Boolean, graceSeconds: Int = 5) {
        require(graceSeconds in 1..30)
        require(project.name.matches(Regex("asl-[a-f0-9]{16}")))
        if (!down && project.missing.isNotEmpty()) throw IOException("请先导入配置引用的镜像")
        execute(if (down) "down" else "up", requireNotNull(snapshot.socket), project.name,
            snapshot.user, graceSeconds.toString(), input = { project.yaml.inputStream() })
    }

    private suspend fun execute(vararg args: String, input: (() -> InputStream)? = null): List<String> = runInterruptible(Dispatchers.IO) {
        val user = SpaceAccounts(space).selected()
        val argv = listOf("/usr/bin/bash", "--noprofile", "--norc", "-c", QUERY, "asl-docker",
            user?.name() ?: "root", user?.home() ?: "/root") + args
        val env = mapOf("LC_ALL" to "C")
        val command = if (user == null) space.startCommand(argv, env)
            else space.startCommandAs(LinuxSpace.Identity(user.uid(), user.gid(), user.groups()), argv, env)
        command.use {
            val write = if (input == null) {
                command.input().close()
                null
            } else FutureTask {
                command.input().use { pipe -> input().use { source -> source.copyTo(pipe, 64 * 1024) } }
            }.also { task -> Thread(task, "asl-docker-input").start() }
            val output = it.output().readNBytes(512 * 1024)
            if (output.size == 512 * 1024) throw IOException("容器列表过长")
            val result = it.await()
            if (!result.succeeded()) throw IOException(when (result.code()) {
                74 -> "当前用户或本机套接字已变更，请刷新"
                124, 137 -> "本机 Docker 响应超时"
                else -> when (args[0]) {
                    "config" -> "Compose 配置解析失败，请使用自包含的 YAML 文件"
                    "load" -> "镜像导入失败，请检查归档格式和可用空间"
                    "up" -> "项目启动失败，请核对运行时、镜像和端口"
                    "down" -> "项目移除失败，请刷新重试"
                    else -> "本机 Docker 操作失败（退出码 ${result.code()}）"
                }
            })
            try { write?.get() } catch (e: java.util.concurrent.ExecutionException) {
                throw IOException("无法完整读取所选文件", e.cause)
            }
            output.decodeToString().lines()
        }
    }

    companion object {
        private val ID = Regex("[0-9a-f]{64}")
        // All script arguments are positional. No context, remote daemon,
        // container name or image text is evaluated by the shell.
        private val QUERY = """
            set -eu
            export USER="${'$'}1" HOME="${'$'}2" PATH=/usr/local/bin:/usr/bin:/bin:/usr/local/sbin:/usr/sbin:/sbin
            unset DOCKER_HOST DOCKER_CONTEXT DOCKER_TLS_VERIFY DOCKER_CERT_PATH DOCKER_CONFIG
            shift 2
            cd /
            echo "user=${'$'}USER"
            if ! command -v docker >/dev/null; then
                echo 'componentError=docker 不在当前用户的可执行路径中'
                [ "${'$'}1" = inspect ] && exit 0
                exit 74
            fi
            if command -v containerd >/dev/null && command -v dockerd >/dev/null; then
                echo service=installed
            else
                for service in dockerd containerd; do
                    command -v "${'$'}service" >/dev/null || echo "componentError=${'$'}service 不可执行"
                done
            fi
            uid=${'$'}(id -u)
            locate() {
                for file in "/run/user/${'$'}uid/docker.sock" /run/docker.sock /var/run/docker.sock; do
                    if [ -S "${'$'}file" ]; then echo "${'$'}file"; return; fi
                done
            }
            endpoint=${'$'}(locate)
            if [ "${'$'}1" != inspect ]; then
                [ "${'$'}USER" = "${'$'}4" ] && [ -n "${'$'}endpoint" ] && [ "${'$'}endpoint" = "${'$'}2" ] || exit 74
                local_docker() { timeout -k 2 120 docker -H "unix://${'$'}endpoint" "${'$'}@"; }
                export COMPOSE_DISABLE_ENV_FILE=1 COMPOSE_ANSI=never COMPOSE_PROGRESS=plain
                case "${'$'}1" in
                    usage)
                        shift 4
                        rows=${'$'}(timeout 5 docker -H "unix://${'$'}endpoint" inspect --type container --format '{{.Id}} {{.State.Pid}}' "${'$'}@")
                        while read -r id pid; do
                            [[ ${'$'}pid =~ ^[1-9][0-9]*$ ]] || continue
                            base=/proc/${'$'}pid
                            read -r first < "${'$'}base/stat" || continue
                            read -ra stat <<< "${'$'}{first##*) }"
                            rss=
                            while read -r field value rest; do
                                if [[ ${'$'}field == VmRSS: ]]; then rss=${'$'}value; break; fi
                            done < "${'$'}base/status" || continue
                            read -r last < "${'$'}base/stat" || continue
                            read -ra end <<< "${'$'}{last##*) }"
                            [[ -n ${'$'}rss && ${'$'}{stat[19]:-} == "${'$'}{end[19]:-}" && -n ${'$'}{stat[19]:-} ]] || continue
                            echo "${'$'}id|${'$'}rss|${'$'}{stat[17]}|${'$'}((stat[11]+stat[12]))"
                        done <<< "${'$'}rows"
                        exit 0 ;;
                    load) local_docker image load; exit 0 ;;
                    config|up|down)
                        case "${'$'}3" in asl-*) ;; *) exit 74 ;; esac
                        project() { local_docker compose --project-name "${'$'}project_id" --file - "${'$'}@"; }
                        project_id=${'$'}3
                        case "${'$'}1" in
                            config) project config --format json ;;
                            up) project up --pull never --no-build -d ;;
                            down) project down --timeout "${'$'}5" ;;
                        esac
                        exit 0 ;;
                    start|stop|restart) timeout -k 1 18 docker -H "unix://${'$'}endpoint" "${'$'}1" "${'$'}3" >/dev/null ;;
                    *) exit 74 ;;
                esac
                echo "done=${'$'}3"
                exit 0
            fi
            # 首次检查要启动 Go 程序和 CLI 插件。只向界面返回具体组件和退出码，
            # 不把第三方插件的原始错误或客体配置内容带进设置页面。
            probe() {
                local key=${'$'}1 status out
                shift
                if out=${'$'}(timeout -k 2 10 docker "${'$'}@" 2>/dev/null); then
                    if [ -n "${'$'}out" ]; then echo "${'$'}key=${'$'}out"; return 0; fi
                    echo "componentError=docker ${'$'}* 未返回版本"
                else
                    status=${'$'}?
                    echo "componentError=docker ${'$'}* 退出码 ${'$'}status"
                fi
                return 1
            }
            probe client --version || { echo 'failure=client'; exit 0; }
            probe compose compose version --short || :
            probe buildx buildx version || :
            [ -n "${'$'}endpoint" ] || exit 0
            echo "socket=${'$'}endpoint"
            local_cli() { timeout -k 1 4 docker -H "unix://${'$'}endpoint" "${'$'}@"; }
            info=${'$'}(local_cli info --format '{{.ServerVersion}}|{{.Driver}}' 2>&1) || {
                case "${'$'}info" in
                    *'permission denied'*) echo 'failure=permission' ;;
                    *) echo 'failure=connection' ;;
                esac
                exit 0
            }
            echo "engine=${'$'}{info%%|*}"
            echo "storage=${'$'}{info#*|}"
            local_cli image ls --format 'image={{.Repository}}:{{.Tag}}' || echo 'failure=list'
            local_cli ps -a --no-trunc --format 'item={{.ID}}|{{.Names}}|{{.Image}}|{{.State}}' || echo 'failure=list'
        """.trimIndent()
    }
}
