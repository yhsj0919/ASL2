package dev.asl.ng

import android.content.Context
import android.os.SystemClock
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.NgFailure
import java.io.FilterInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

internal object SnapshotTrial {
    private const val TAG = "NGSnapshotQA"

    fun run(context: Context, firstNumber: Int, secondNumber: Int) {
        val first = LinuxSpace(context, firstNumber)
        val second = LinuxSpace(context, secondNumber)
        check(first.isReady && second.isReady && firstNumber != secondNumber)
        first.prepare()
        second.prepare()
        val sample = runGuest(first, """
            set -eu
            dir=$(mktemp -d /root/ng-snapshot-qa.XXXXXX)
            printf preserved > "${'$'}dir/payload"
            chmod 0640 "${'$'}dir/payload"
            chown 1234:2345 "${'$'}dir/payload"
            ln "${'$'}dir/payload" "${'$'}dir/hard"
            ln -s payload "${'$'}dir/symbolic"
            touch -d @1700000000 "${'$'}dir/payload"
            printf '%s' "${'$'}dir"
        """.trimIndent()).trim()
        check(sample.matches(Regex("/root/ng-snapshot-qa\\.[a-zA-Z0-9]+")))
        val files = context.filesDir.toPath()
        val backups = files.resolve("ubuntu-backups")
        val before = LinuxSpace.backups(context).toSet()
        val cancelled = FutureTask {
            try {
                first.backup(firstNumber)
                error("cancelled backup returned success")
            } catch (_: InterruptedException) {
                Unit
            } catch (failure: NgFailure) {
                check(failure.code() == NgFailure.Code.INTERRUPTED)
            }
        }
        val worker = Thread(cancelled, "snapshot-qa-cancel")
        val heartbeat = """echo ready; while IFS= read -r line; do echo "${'$'}line"; done"""
        second.startCommand(listOf("/usr/bin/bash", "-c", heartbeat), emptyMap()).use { peer ->
            val output = peer.output().bufferedReader()
            check(generateSequence(output::readLine).take(12).any { line ->
                if (line != "ready") Log.i(TAG, "peer startup: $line")
                line == "ready"
            }) { "peer launch failed" }
            worker.start()
            try {
                awaitPending(backups, firstNumber)
                expect(NgFailure.Code.BUSY) { first.backup(firstNumber) }
                peer.input().write("peer-alive\n".toByteArray())
                peer.input().flush()
                check(output.readLine() == "peer-alive")
            } finally {
                worker.interrupt()
                cancelled.get(45, TimeUnit.SECONDS)
            }
        }
        check(LinuxSpace.backups(context).toSet() == before)
        check(pending(backups, firstNumber).isEmpty())
        Log.i(TAG, "backup cancellation=PASS sameSpace=BUSY peer=alive staging=clean")

        val a = FutureTask { first.backup(firstNumber) }
        val b = FutureTask { second.backup(secondNumber) }
        Thread(a, "snapshot-qa-first").start()
        Thread(b, "snapshot-qa-second").start()
        awaitPending(backups, firstNumber)
        awaitPending(backups, secondNumber)
        check(!a.isDone && !b.isDone)
        a.get(90, TimeUnit.SECONDS)
        b.get(90, TimeUnit.SECONDS)
        val committed = LinuxSpace.backups(context).filterNot(before::contains)
        check(committed.size == 2)
        Log.i(TAG, "parallel backups=PASS ids=${committed.map { it.id() }}")

        val archive = backups.resolve(committed.first { it.label() == first.name(firstNumber) }.id())
            .resolve("root.tar.gz")
        val spaces = LinuxSpace.installedSpaces(context)
        expect(NgFailure.Code.INVALID_SNAPSHOT) {
            LinuxSpace.restoreSnapshot(context, "invalid backup".byteInputStream())
        }
        val oversized = org.apache.commons.compress.archivers.tar.TarArchiveEntry("oversized")
        oversized.size = android.os.StatFs(files.toString()).availableBytes + 1024 * 1024
        val header = ByteArray(512)
        oversized.writeEntryHeader(header,
            org.apache.commons.compress.archivers.zip.ZipEncodingHelper.getZipEncoding("UTF-8"), true)
        val lowSpace = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(lowSpace).use { it.write(header) }
        expect(NgFailure.Code.NO_SPACE) {
            LinuxSpace.restoreSnapshot(context, lowSpace.toByteArray().inputStream())
        }
        for (code in listOf(NgFailure.Code.NO_SPACE, NgFailure.Code.INTERRUPTED)) {
            val input = object : FilterInputStream(Files.newInputStream(archive)) {
                private var remaining = 1024 * 1024
                override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
                    if (remaining <= 0) {
                        if (code == NgFailure.Code.NO_SPACE) {
                            throw IOException(ErrnoException("snapshot QA injection", OsConstants.ENOSPC))
                        }
                        Thread.currentThread().interrupt()
                        throw java.io.InterruptedIOException("snapshot QA cancellation")
                    }
                    return super.read(bytes, offset, minOf(remaining, count)).also {
                        if (it > 0) remaining -= it
                    }
                }
            }
            try {
                expect(code) { input.use { LinuxSpace.restoreSnapshot(context, it) } }
            } finally {
                Thread.interrupted()
            }
            check(LinuxSpace.installedSpaces(context) == spaces)
            Files.newDirectoryStream(files, ".restoring-*").use { check(!it.iterator().hasNext()) }
        }
        val restored = Files.newInputStream(archive).use { LinuxSpace.restoreSnapshot(context, it) }
        check(restored !in spaces && LinuxSpace(context, restored).isReady)
        val target = LinuxSpace(context, restored)
        target.prepare()
        val metadata = runGuest(target, """
            set -eu
            test "$(stat -c '%u:%g:%a:%h:%Y' '$sample/payload')" = 1234:2345:640:2:1700000000
            test "$(stat -c %i '$sample/payload')" = "$(stat -c %i '$sample/hard')"
            test "$(readlink '$sample/symbolic')" = payload
            test "$(cat '$sample/symbolic')" = preserved
            printf changed > '$sample/hard'
            test "$(cat '$sample/payload')" = changed
            printf metadata-preserved
        """.trimIndent())
        check(metadata.trim() == "metadata-preserved")
        Log.i(TAG, "restore invalid=PASS capacityPreflight=PASS injectedENOSPC=PASS cancellation=PASS retry=$restored")
        Log.i(TAG, "metadata preserved uid=1234 gid=2345 mode=640 mtime=1700000000 hardlink=PASS symlink=PASS")
    }

    private fun runGuest(space: LinuxSpace, script: String): String =
        space.startCommand(listOf("/usr/bin/bash", "-c", script), mapOf("LC_ALL" to "C")).use { process ->
            process.input().close()
            val output = process.output().readAllBytes().toString(Charsets.UTF_8)
            check(process.await().succeeded()) { "snapshot guest check failed: $output" }
            output
        }

    fun distro(context: Context, distro: String) {
        val source = LinuxSpace.distribution(context, distro)
        source.prepare()
        val before = LinuxSpace.backups(context).toSet()
        source.backup(source.id().number())
        val backup = LinuxSpace.backups(context).single { it !in before }
        val archive = context.filesDir.toPath().resolve("ubuntu-backups").resolve(backup.id()).resolve("root.tar.gz")
        try {
            Thread.currentThread().interrupt()
            expect(NgFailure.Code.INTERRUPTED) {
                Files.newInputStream(archive).use { LinuxSpace.restoreSnapshot(context, it, distro) }
            }
        } finally {
            Thread.interrupted()
        }
        val target = Files.newInputStream(archive).use { LinuxSpace.restoreSnapshot(context, it, distro) }
        check(target.id().distribution() == distro && target.id() != source.id())
        if (distro == "fedora") {
            for (path in listOf("/etc/shadow", "/etc/gshadow")) {
                val original = android.system.Os.lstat(source.guestPath(path).path)
                val restored = android.system.Os.lstat(target.guestPath(path).path)
                check(original.st_mode == restored.st_mode && original.st_size == restored.st_size &&
                    original.st_uid == restored.st_uid && original.st_gid == restored.st_gid)
            }
        }
        target.prepare()
        target.startCommand(listOf("/usr/bin/bash", "-c", "printf snapshot-restored"), emptyMap()).use { process ->
            process.input().close()
            val text = process.output().readAllBytes().toString(Charsets.UTF_8)
            check(process.await().succeeded() && "snapshot-restored" in text) { "restored guest failed: $text" }
        }
        Log.i(TAG, "PASS $distro cancelled and retried ${target.id()}")
    }

    fun crashRestore(context: Context, id: String, pause: Boolean) {
        require(id.matches(Regex("[0-9a-f-]{36}")))
        val archive = context.filesDir.toPath().resolve("ubuntu-backups").resolve(id).resolve("root.tar.gz")
        val slots = LinuxSpace.installedSpaces(context)
        val stream = object : FilterInputStream(Files.newInputStream(archive)) {
            private var total = 0L
            override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
                val read = super.read(bytes, offset, count)
                if (read > 0) total += read
                if (pause && total >= 1024 * 1024) {
                    Log.i(TAG, "crash checkpoint pid=${android.os.Process.myPid()} slots=$slots")
                    Thread.sleep(120_000)
                }
                return read
            }
        }
        val restored = stream.use { LinuxSpace.restoreSnapshot(context, it) }
        check(restored !in slots && LinuxSpace(context, restored).isReady)
        Files.newDirectoryStream(context.filesDir.toPath(), ".restoring-*").use {
            check(!it.iterator().hasNext())
        }
        Log.i(TAG, "crash retry=PASS restored=$restored previous=$slots")
    }

    private fun pending(parent: Path, number: Int): List<Path> {
        val key = if (number == 1) "ubuntu-root" else "ubuntu-root-$number"
        return Files.newDirectoryStream(parent, ".pending-$key-*").use { it.toList() }
    }

    private fun awaitPending(parent: Path, number: Int) {
        val deadline = SystemClock.elapsedRealtime() + 12_000
        while (pending(parent, number).isEmpty()) {
            check(SystemClock.elapsedRealtime() < deadline) { "missing backup staging for $number" }
            Thread.sleep(10)
        }
    }

    private inline fun expect(code: NgFailure.Code, operation: () -> Unit) {
        try {
            operation()
            error("expected $code")
        } catch (failure: NgFailure) {
            check(failure.code() == code) { "expected $code, got ${failure.code()}: $failure" }
        }
    }
}
