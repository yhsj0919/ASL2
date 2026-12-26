package dev.asl.ng

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.NgFailure
import dev.asl.ng.runtime.SpaceDevices
import java.io.FilterInputStream
import java.io.IOException
import java.nio.file.Files

internal object RuntimeInterfaceTrial {
    private const val TAG = "NGInterfaceQA"
    private data class CommandResult(val outcome: GuestExecution.Outcome, val text: String)

    @JvmStatic
    @Throws(Exception::class)
    fun run(context: Context, target: LinuxSpace, snapshot: Boolean) {
        target.prepare()
        val peer = LinuxSpace(context, 36)
        peer.prepare()
        peer.startCommand(listOf("/usr/bin/bash", "-c",
            """echo ${'$'}${'$'}; while IFS= read -r line; do printf '%s\n' "${'$'}line"; done"""), emptyMap()).use { heartbeat ->
            val reply = heartbeat.output().bufferedReader()
            val peerPid = reply.readLine()
            verify(peerPid?.matches(Regex("[1-9][0-9]*")) == true, "missing peer session")
            permissions(target)
            if (snapshot) restore(context)
            devices(context, target, peer)
            heartbeat.input().write("peer-alive\n".toByteArray())
            heartbeat.input().flush()
            verify(reply.readLine() == "peer-alive", "peer session stopped")
            Log.i(TAG, "PASS ${target.id()} peer=$peerPid")
        }
    }

    private fun permissions(space: LinuxSpace) {
        try {
            space.guestPath("/../../")
            throw IOException("accepted a path outside the space")
        } catch (failure: NgFailure) {
            verify(failure.operation() == NgFailure.Operation.PATH && failure.code() == NgFailure.Code.ACCESS_DENIED,
                "wrong path error: $failure")
        }
        try {
            space.startCommandAs(LinuxSpace.Identity(-1, 77), listOf("/usr/bin/true"), emptyMap()).close()
            throw IOException("accepted an invalid identity")
        } catch (failure: NgFailure) {
            verify(failure.operation() == NgFailure.Operation.IDENTITY && failure.code() == NgFailure.Code.INVALID_ARGUMENT,
                "wrong identity error: $failure")
        }
        val root = LinuxSpace.Identity(0, 0)
        val setup = runAs(space, root, """
            set -eu
            d=${'$'}(mktemp -d /tmp/ng-interface-qa.XXXXXX)
            chmod 755 "${'$'}d"
            printf protected > "${'$'}d/secret"
            chmod 640 "${'$'}d/secret"
            chown 1234:2345 "${'$'}d/secret"
            printf '%s\n' "${'$'}d"
        """.trimIndent())
        val path = setup.text.trim()
        verify(setup.outcome.succeeded() && path.matches(Regex("/tmp/ng-interface-qa\\.[A-Za-z0-9]+")), "fixture: $setup")
        try {
            val owner = runAs(space, LinuxSpace.Identity(1234, 2345),
                """id -u; id -g; stat -c '%u:%g:%a' "$1/secret"; cat "$1/secret"""".trimEnd(), listOf(path))
            verify(owner.outcome.succeeded() && owner.text == "1234\n2345\n1234:2345:640\nprotected",
                "wrong guest owner or mode: $owner")
            val member = runAs(space, LinuxSpace.Identity(4444, 77, listOf(2345L)), "cat \"$1/secret\"", listOf(path))
            verify(member.outcome.succeeded() && member.text == "protected", "supplementary group could not read: $member")
            val denied = runAs(space, LinuxSpace.Identity(4444, 77), "id -u; id -g; cat \"$1/secret\"", listOf(path))
            verify(denied.outcome == GuestExecution.Outcome(GuestExecution.Kind.EXITED, 1) &&
                denied.text.startsWith("4444\n77\n") && "Permission denied" in denied.text && "protected" !in denied.text,
                "guest did not enforce read permissions: $denied")
            Log.i(TAG, "${space.id()} path=ACCESS_DENIED invalidIdentity=INVALID_ARGUMENT groups=OK guest=EACCES")
        } finally {
            runAs(space, root, "rm -f \"$1/secret\"; rmdir \"$1\"", listOf(path))
        }
    }

    private fun runAs(space: LinuxSpace, identity: LinuxSpace.Identity, code: String,
                      args: List<String> = emptyList()): CommandResult {
        val command = listOf("/usr/bin/bash", "-c", code, "ng-interface-qa") + args
        space.startCommandAs(identity, command, mapOf("LC_ALL" to "C")).use { process ->
            process.input().close()
            val output = process.output().readAllBytes().toString(Charsets.UTF_8)
            return CommandResult(process.await(), output)
        }
    }

    private fun restore(context: Context) {
        val backup = LinuxSpace.backups(context).firstOrNull { it.label() == "NG-Cap34-Round" }
            ?: throw IOException("missing NG-Cap34-Round fixture")
        val archive = context.filesDir.toPath().resolve("ubuntu-backups").resolve(backup.id()).resolve("root.tar.gz")
        val before = LinuxSpace.installedSpaces(context)
        try {
            val reader = object : FilterInputStream(Files.newInputStream(archive)) {
                private var total = 0L
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val count = super.read(buffer, offset, length)
                    if (count > 0) {
                        total += count
                        if (total >= 1024 * 1024) Thread.currentThread().interrupt()
                    }
                    return count
                }
            }
            reader.use { LinuxSpace.restoreSnapshot(context, it) }
            throw IOException("interrupted restore returned success")
        } catch (failure: NgFailure) {
            verify(failure.operation() == NgFailure.Operation.SNAPSHOT_RESTORE && failure.code() == NgFailure.Code.INTERRUPTED,
                "wrong restore failure: $failure")
        } finally {
            Thread.interrupted()
        }
        verify(LinuxSpace.installedSpaces(context) == before, "interrupted restore published a space")
        Files.newDirectoryStream(context.filesDir.toPath(), ".restoring-*").use {
            verify(!it.iterator().hasNext(), "interrupted restore left staging data")
        }
        val restored = LinuxSpace.restore(context, backup)
        val space = LinuxSpace(context, restored)
        verify(restored !in before && space.capabilities().persistentFileIdentity() &&
            !space.capabilities().hostDiscoveryAuthorized() &&
            Files.readString(space.guestPath("/root/ng-caps-marker").toPath()).trim() == "NG_CAPS_34",
            "retry did not restore the fixture")
        Log.i(TAG, "snapshot=INTERRUPTED staging=clean retryReady=$restored")
    }

    private fun devices(context: Context, space: LinuxSpace, peer: LinuxSpace) {
        val devices = SpaceDevices.get(context)
        devices.revokeAccelerometer(space.id())
        try {
            try {
                devices.openAccelerometer(space).use { throw IOException("accelerometer opened without a grant") }
            } catch (failure: NgFailure) {
                verify(failure.code() == NgFailure.Code.ACCESS_DENIED, "wrong device permission error")
            }
            devices.authorizeAccelerometer(space)
            devices.authorizeAccelerometer(peer)
            devices.openAccelerometer(space).use { lease ->
                devices.openAccelerometer(peer).use { other ->
                    val first = sample(lease, 0)
                    val otherFirst = sample(other, 0)
                    devices.revokeAccelerometer(space.id())
                    devices.revokeAccelerometer(space.id())
                    try {
                        lease.latest()
                        throw IOException("revoked device lease stayed readable")
                    } catch (failure: NgFailure) {
                        verify(failure.code() == NgFailure.Code.REVOKED, "wrong revoked lease error")
                    }
                    sample(other, otherFirst)
                    devices.authorizeAccelerometer(space)
                    devices.openAccelerometer(space).use { sample(it, first) }
                    Log.i(TAG, "${space.id()} device=ACCESS_DENIED,REVOKED freshLease=OK peerLease=OK")
                }
            }
        } finally {
            devices.revokeAccelerometer(space.id())
            devices.revokeAccelerometer(peer.id())
        }
    }

    private fun sample(lease: SpaceDevices.Accelerometer, after: Long): Long {
        val deadline = SystemClock.elapsedRealtime() + 3000
        while (SystemClock.elapsedRealtime() < deadline) {
            val sample = lease.latest()
            if (sample.isPresent && sample.get().timestampNanos() > after) return sample.get().timestampNanos()
            Thread.sleep(20)
        }
        throw IOException("accelerometer sample timeout")
    }

    private fun verify(valid: Boolean, message: String) {
        if (!valid) throw IOException(message)
    }
}
