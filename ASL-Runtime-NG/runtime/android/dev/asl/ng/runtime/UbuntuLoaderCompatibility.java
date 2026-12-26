package dev.asl.ng.runtime;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.Map;
import java.nio.file.attribute.BasicFileAttributes;

/** Applies the old ASL loader compatibility to the fixed Resolute ARM64 image. */
final class UbuntuLoaderCompatibility {
    private static final Map<Path, FileStamp> verified = new HashMap<>();

    private record FileStamp(Object key, long size, java.nio.file.attribute.FileTime modified) {
        static FileStamp read(Path path) throws IOException {
            var attrs = Files.readAttributes(path, BasicFileAttributes.class);
            return new FileStamp(attrs.fileKey(), attrs.size(), attrs.lastModifiedTime());
        }
    }

    private static final int SVC = 0xd4000001;
    private static final int RETURN_ENOSYS = 0x928004a0;

    static void prepare(Path root) throws IOException {
        Path libs = root.resolve("usr/lib/aarch64-linux-gnu");
        prepareFile(libs.resolve("ld-linux-aarch64.so.1"),
                "68ebd4663bc9febdf9a12640c1e5266123da66e46bf890b4b0106ee58176ffa5",
                0x114f4, 0x11594);
        prepareFile(libs.resolve("libc.so.6"),
                "6a1058bb2b4ff41de40dec5bf243ed0728ed81268cb04be4cf23523fc1f60ba5",
                0x8bf70, 0x8c28c, 0xc6e64, 0xf6b30);
    }

    // Exact ARM64 builds only. Use libc's ENOSYS fallback for unsupported
    // set_robust_list and rseq calls, keeping the Android policy unchanged.
    static void prepare(Path root, String distribution) throws IOException {
        switch (distribution) {
            case "ubuntu" -> prepare(root);
            case "debian" -> {
                Path lib=root.resolve("usr/lib/aarch64-linux-gnu");
                prepareFile(lib.resolve("ld-linux-aarch64.so.1"),
                        "e2fa552fc16cd677a7a2642944da3c00f8e53613d49d39ae6274c2e551d0fade",
                        0x10754, 0x107f8);
                prepareFile(lib.resolve("libc.so.6"),
                        "fc40e38df5df54fccfaa4fc3040dba6e299721a3d3e7b1024da8ae0ccd584170",
                        0x85fec, 0x862a4, 0xbfc88);
            }
            case "fedora" -> {
                prepareFile(root.resolve("usr/lib/ld-linux-aarch64.so.1"),
                        "85fc863b5dba18ecd56cec07b76e3baa9f719db63bc49d6d157b76e017c17b52",
                        0x114f0, 0x11590);
                prepareFile(root.resolve("usr/lib64/libc.so.6"),
                        "390407ef8a68849aad86cc5a4feee999c13dcb417db94e090ae8dcaccc1feead",
                        0x8eba4, 0x8eec4, 0xca5a4);
            }
            default -> throw new IOException("Unsupported distribution");
        }
    }

    private static void prepareFile(Path file, String originalHash, int... offsets) throws IOException {
        // LinuxSpace serializes preparation. Revalidate after a process restart or file replacement.
        FileStamp before = FileStamp.read(file);
        if (before.key() != null && before.equals(verified.get(file))) return;
        verified.remove(file);
        byte[] data = Files.readAllBytes(file);
        ByteBuffer code = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        boolean needsWrite = false;
        for (int offset : offsets) {
            if (offset > data.length - Integer.BYTES) throw new IOException("Unexpected ELF size: " + file);
            int opcode = code.getInt(offset);
            if (opcode == SVC) needsWrite = true;
            else if (opcode != RETURN_ENOSYS) throw new IOException("Unexpected loader instruction: " + file);
            code.putInt(offset, SVC);
        }
        if (!sha256(data).equals(originalHash)) throw new IOException("Unsupported guest library: " + file);
        if (!before.equals(FileStamp.read(file))) throw new IOException("Ubuntu library changed: " + file);
        if (!needsWrite) {
            if (before.key() != null) verified.put(file, before);
            return;
        }
        // The unavailable calls return ENOSYS. Android's process policy remains installed.
        for (int offset : offsets) code.putInt(offset, RETURN_ENOSYS);
        Path temp = Files.createTempFile(file.getParent(), ".ng-loader-", ".tmp");
        try {
            Files.write(temp, data);
            Files.setPosixFilePermissions(temp, Files.getPosixFilePermissions(file));
            FileStamp replacement = FileStamp.read(temp);
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            if (replacement.key() != null) verified.put(file, replacement);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static void forget(Path root) {
        verified.keySet().removeIf(path -> path.startsWith(root));
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private UbuntuLoaderCompatibility() {}
}
