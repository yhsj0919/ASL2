package dev.asl.ng

// 单独编译 PackageOutput.kt 和本文件，不依赖 Android、rootfs 或联网。
private const val root = "/data/data/dev.asl.ng.acceptance/files/ubuntu-root-51"
private const val aptFailure = "E: Sub-process /usr/bin/dpkg returned an error code (1)"

private fun outputOf(vararg input: String): List<String> {
    val output = PackageOutput()
    input.forEach(output::add)
    return output.details(root).lines()
}

fun main() {
    for ((command, error) in listOf(
        "hexdump" to "/var/lib/dpkg/info/example.postinst: 183: hexdump: not found",
        "readelf" to "/var/lib/dpkg/info/demo.preinst: line 7: readelf: command not found",
        "update-desktop-database" to "sh: 1: update-desktop-database: not found",
    )) {
        val log = PackageOutput()
        log.add(error)
        log.add("dpkg: error processing package example (--configure):")
        // 触发器可远多于保留的日志尾行。最初原因应保留在折叠状态可见的首行。
        repeat(500) {
            log.add("(Reading database ... ${it % 100}%")
            log.add("Processing triggers for package-$it ...")
        }
        log.add(aptFailure)
        val lines = log.details(root).lines()
        check(lines.first() == "缺少命令 $command") { lines }
        check(error in lines && aptFailure in lines)
        check(lines.none { "Reading database" in it })
        check(lines.distinct() == lines && lines.size <= 26)
    }
    val denied = "unable to make backup link of '$root/opt/example/lib.so': Permission denied"
    val output = outputOf("dpkg: error processing archive $root/tmp/example.deb", denied, aptFailure)
    check(output.first() == "unable to make backup link of '/opt/example/lib.so': Permission denied")
    check(output.none { root in it })
    check("dpkg: error processing archive /tmp/example.deb" in output)
    val alias = root.replaceFirst("/data/data/", "/data/user/0/")
    check(outputOf("'$root': Permission denied").first() == "'/': Permission denied")
    check(outputOf("dpkg: error $alias/opt/app").first() == "dpkg: error /opt/app")
    check(outputOf("dpkg: error ${root}0/tmp").first() == "dpkg: error ${root}0/tmp")
    check(outputOf("  ", "(Reading database ... 95%", aptFailure, aptFailure) == listOf(aptFailure))
    val full = "dpkg: error writing file: No space left on device"
    check(outputOf(full, "postinst: 5: foo: not found", aptFailure).first() == full)
    println("PASS package errors, triggers, paths and APT fallback")
}
