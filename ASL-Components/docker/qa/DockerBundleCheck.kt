package dev.asl.components.docker

import java.io.File

// 与 DockerBundle.kt 单独编译，参数依次为适配器 ZIP、锁定 deb 缓存目录和输出 tar。
fun main(args: Array<String>) {
    val tools = File(args[0])
    val packages = DockerBundle.packages(tools.inputStream())
    check(packages.size == 5)
    val files = packages.associateWith { pkg ->
        File(args[1], "${pkg.name}.deb").also { file ->
            check(DockerBundle.valid(file, pkg)) { pkg.name }
            check(!DockerBundle.valid(file, pkg.copy(sha = "0".repeat(64))))
        }
    }
    val progress = mutableListOf<String>()
    val output = File(args[2])
    check(output.createNewFile())
    output.outputStream().use { stream ->
        tools.inputStream().use { DockerBundle.write(stream, it, files) { step -> progress.add(step) } }
    }
    check(progress == packages.map { it.name } + "NG")
    println("DockerBundle PASS · ${output.length()} bytes")
}
