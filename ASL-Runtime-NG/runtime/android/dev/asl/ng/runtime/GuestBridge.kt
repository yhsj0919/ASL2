package dev.asl.ng.runtime

import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest

/** Translate normalized Compose bridge endpoints into the NG supervisor's
 * private per-job routes. Only declared TCP ports are reachable by peers. */
object GuestBridge {
    private data class Endpoint(val service: String, val ip: Int, val networks: Set<String>,
                                val ports: Map<Int, Int>)
    private fun reject(message: String): Nothing = throw IOException(message)
    private fun address(project: String, name: String): Int {
        val digest = MessageDigest.getInstance("SHA-256").digest("$project/$name".toByteArray())
        return 0x7f400000 or ((digest[0].toInt() and 63) shl 16) or
            ((digest[1].toInt() and 255) shl 8) or (1 + (digest[2].toInt() and 255) % 254)
    }

    fun translate(config: JSONObject, project: String, access: MutableList<String>): Boolean {
        val services = config.getJSONObject("services")
        val names = services.keys().asSequence().sorted().toList()
        val published = mutableSetOf<Int>()
        val endpoints = names.mapNotNull { name ->
            val s = services.getJSONObject(name)
            if (s.optJSONObject("annotations")?.has("dev.asl.ng.routes") == true)
                reject("路由表由 NG 按项目生成")
            if (s.has("network_mode") && !s.has("ports")) return@mapNotNull null
            if (s.has("network_mode") || s.optString("runtime") != "ng" ||
                !name.matches(Regex("[a-zA-Z0-9_-]{1,63}")) || s.optInt("scale",1) != 1 ||
                s.optJSONObject("deploy")?.optInt("replicas",1)?.let { it != 1 } == true)
                reject("网桥仅支持单实例 NG 服务")
            val nets = s.optJSONObject("networks")
            val groups = nets?.keys()?.asSequence()?.toSet() ?: setOf("default")
            for (group in groups) {
                val spec = config.optJSONObject("networks")?.optJSONObject(group)
                if (spec == null || spec.optBoolean("external") || spec.optString("driver","bridge") != "bridge" ||
                    spec.has("driver_opts") || (spec.optJSONObject("ipam")?.length() ?: 0) > 0 || spec.optBoolean("enable_ipv6") ||
                    (nets?.optJSONObject(group)?.length() ?: 0) > 0)
                    reject("仅支持项目内的 IPv4 bridge 和服务名")
                if (spec.optBoolean("internal") && s.optJSONObject("annotations")?.has("dev.asl.ng.outbound") == true)
                    reject("内部网络不能启用外部连接")
            }
            val ports = sortedMapOf<Int,Int>()
            s.optJSONArray("ports")?.let { array ->
                for (i in 0 until array.length()) {
                    val p = array.getJSONObject(i)
                    val guest = p.optInt("target")
                    val host = p.optString("published").toIntOrNull() ?: reject("请指定固定宿主端口")
                    if (p.optString("protocol","tcp") != "tcp" || p.optString("host_ip") !in listOf("", "127.0.0.1") ||
                        guest !in 1..65535 || host !in 1024..65535 || !published.add(host) || ports.put(guest,host)!=null)
                        reject("仅支持不重复的本机 TCP 端口，宿主端口从 1024 开始")
                    access.add("$name  ·  127.0.0.1:$host → $guest")
                }
            }
            s.optJSONArray("expose")?.let { array ->
                for (i in 0 until array.length()) {
                    val port = array.getString(i).removeSuffix("/tcp").toIntOrNull()
                    if (port == null || port !in 1024..65535) reject("请用 expose 声明内部 TCP 端口")
                    ports.putIfAbsent(port,0)
                }
            }
            if (ports.size > 16) reject("单服务最多 16 个端口")
            Endpoint(name,address(project,name),groups,ports)
        }
        if (endpoints.isEmpty()) return false
        if (endpoints.size != names.size || endpoints.distinctBy { it.ip }.size != names.size)
            reject("不能混用宿主网络或重复的客体地址")
        for (e in endpoints) {
            val service = services.getJSONObject(e.service)
            val routes = mutableListOf<String>()
            e.ports.forEach { (port,host) ->
                routes.add("B ${if(host==0) e.ip else 0x7f000001} $port ${if(host==0) port else host}")
            }
            for (p in endpoints) {
                if (e.networks.intersect(p.networks).isEmpty()) continue
                p.ports.forEach { (port,host) ->
                    routes.add("P ${p.ip} $port ${if(host==0) p.ip else 0x7f000001} ${if(host==0) port else host} ${p.service}")
                }
            }
            if (routes.size - e.ports.size > 64) reject("单服务最多 64 条对端路由")
            val annotations = service.optJSONObject("annotations") ?: JSONObject()
            if (annotations.has("dev.asl.ng.publish") || annotations.has("dev.asl.ng.inetd"))
                reject("网桥请使用 ports 或 expose")
            if (routes.isNotEmpty()) service.put("annotations",annotations.put("dev.asl.ng.routes",routes.joinToString(";")))
            listOf("networks","ports","expose").forEach { service.remove(it) }
            service.put("network_mode","host")
            access.add("${e.service}  ·  NG 网桥 ${e.networks.sorted().joinToString()}")
        }
        config.remove("networks")
        return true
    }
}
