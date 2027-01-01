package dev.asl.ng

import org.json.JSONObject

// 使用已知 SHA-256 测试向量，避免由待测逻辑自己生成期望值。
private const val abcHash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
private const val downloads = "https://github.com/yhsj0919/ASL2/releases/download"
private const val fixture = """{"schema":1,"packageName":"dev.asl2","versionCode":16,"versionName":"0.2.14","apk":"ASL2-0.2.14-arm64.apk","sha256":"$abcHash","size":3,"notes":"修复在线更新"}"""

private fun parse(
    bytes: ByteArray = fixture.toByteArray(),
    tag: String = "v0.2.14",
    installed: String = "0.2.13",
    code: Long = 15,
) = parseUpdateManifest(bytes, tag, installed, code)

private fun manifestChecks() {
    val update = parse()
    check(update is UpdateCheck.Available && update.tag == "v0.2.14" && update.notes == "修复在线更新")
    val apk = checkNotNull(update.apk)
    check(apk == UpdateApk("$downloads/v0.2.14/ASL2-0.2.14-arm64.apk", abcHash, 3))
    check(parse(installed = "0.2.14", code = 16) is UpdateCheck.Current)
    check(parse(installed = "0.2.15", code = 17) is UpdateCheck.Current)
    check(parse(installed = "0.2.9", code = 11) is UpdateCheck.Available)
    // 名称较新但 Android 版本码不升时不能推送覆盖安装。
    check(parse(code = 16) == UpdateCheck.Unavailable)
    check(parse(code = 17) == UpdateCheck.Unavailable)
    check(parse(installed = "0.2.14", code = 15) == UpdateCheck.Unavailable)
    check(parse(installed = "0.02.13") == UpdateCheck.Unavailable)
    check(parse(installed = "0.2.2147483648") == UpdateCheck.Unavailable)
    for (tag in listOf("v0.2.15", "0.2.14", "v0.2.14-rc1", "v0.2.14/extra", "")) {
        check(parse(tag = tag) == UpdateCheck.Unavailable) { "accepted bad tag: $tag" }
    }
    for ((key, value) in listOf(
        "schema" to 2,
        "schema" to "1",
        "packageName" to "dev.asl.ng.acceptance",
        "versionCode" to 0,
        "versionCode" to 2147483648L,
        "versionCode" to "16",
        "versionName" to "0.2.15",
        "versionName" to "0.2.14-rc1",
        "apk" to "ASL2-0.2.13-arm64.apk",
        "apk" to "../ASL2-0.2.14-arm64.apk",
        "apk" to "https://example.invalid/ASL2-0.2.14-arm64.apk",
        "sha256" to abcHash.drop(1),
        "sha256" to "${abcHash}0",
        "sha256" to "z${abcHash.drop(1)}",
        "sha256" to abcHash.uppercase(),
        "size" to 0,
        "size" to -1,
        "size" to 3.5,
        "size" to "3",
    )) {
        val invalid = JSONObject(fixture).put(key, value).toString().toByteArray()
        check(parse(invalid) == UpdateCheck.Unavailable) { "accepted invalid $key=$value" }
    }
    for (key in listOf("schema", "packageName", "versionCode", "versionName", "apk", "sha256", "size")) {
        val invalid = JSONObject(fixture).apply { remove(key) }.toString().toByteArray()
        check(parse(invalid) == UpdateCheck.Unavailable) { "accepted missing $key" }
    }
    check(parse(byteArrayOf()) == UpdateCheck.Unavailable)
    check(parse(fixture.dropLast(1).toByteArray()) == UpdateCheck.Unavailable)
    val invalidUtf8 = fixture.toByteArray()
    invalidUtf8[invalidUtf8.indexOfFirst { it < 0 }] = 0xff.toByte()
    check(parse(invalidUtf8) == UpdateCheck.Unavailable)
    // 含中文时字符数小于字节数。补合法空白，确保拒绝源于字节上限而非 JSON 格式。
    val bytes = fixture.toByteArray()
    val limit = bytes + ByteArray(65536 - bytes.size) { 32 }
    check(parse(limit) is UpdateCheck.Available)
    check(parse(limit + byteArrayOf(32)) == UpdateCheck.Unavailable)

    fun accepts(content: String, expected: UpdateApk = apk) =
        content.byteInputStream().use { verifyUpdate(it, expected) }
    check(accepts("abc"))
    check(!accepts("abd"))
    check(!accepts("ab"))
    check(!accepts("abcd"))
    // 即使摘要正确，也要独立校验实际字节数，不能只对清单声明的前缀算摘要。
    check(!accepts("abc", apk.copy(size = 4)))
    check(!accepts("abc", apk.copy(size = 2)))
    val million = apk.copy(size = 1_000_000, sha256 = "cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0")
    check(accepts("a".repeat(1_000_000), million))
    println("PASS release manifest, version/tag, 65536-byte limit, APK size and SHA-256")
}

private fun onlineCheck() {
    // 只改变当前版本参数，访问生产代码固定的公开地址，不安装旧包，不使用模拟服务。
    val update = checkForAslUpdate("0.2.13", 15)
    check(update is UpdateCheck.Available) { "No update found for 0.2.13" }
    val apk = checkNotNull(update.apk) { "Found ${update.tag} but no verified APK metadata" }
    val version = update.tag.removePrefix("v")
    check(version.matches(Regex("""\d+\.\d+\.\d+""")))
    check(apk.url == "$downloads/${update.tag}/ASL2-$version-arm64.apk")
    check(apk.size > 0 && apk.sha256.matches(Regex("[0-9a-f]{64}")))
    println("PASS online 0.2.13 -> ${update.tag}, ${apk.size} bytes, SHA-256 ${apk.sha256}")
}

fun main(args: Array<String>) {
    manifestChecks()
    if ("--online" in args) onlineCheck()
}
