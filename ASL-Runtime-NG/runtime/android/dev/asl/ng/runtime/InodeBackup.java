package dev.asl.ng.runtime;

import android.system.ErrnoException;
import android.system.Os;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;

final class InodeBackup {
    private static final String OWNER = "user.ng.owner.v1";
    private static final String MODE = "user.ng.mode.v1";
    private static final String INDEX = ".ng-object-attributes-v1";

    private static Path objectDirectory(Path root) throws IOException {
        Path path = root;
        for (String component : new String[]{"var", "lib", "ng-inode", "objects"}) {
            path = path.resolve(component);
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return null;
        }
        return path;
    }

    private static final String[] EXTRA = { OWNER, MODE, "user.ng.acl.v1", "user.ng.default.v1" };

    private static void checkLength(int key, int length) throws IOException {
        if (!(key == 0 && length == 8 || key == 1 && length == 4
                || (key == 2 || key == 3) && length >= 28 && length <= 4004 && length % 8 == 4))
            throw new IOException("Invalid NG attribute");
    }

    static void save(Path root, Path metadata) throws IOException {
        Path objects = objectDirectory(root);
        if (objects == null) return;
        Path index = metadata.resolve(INDEX);
        try (var stream = Files.newDirectoryStream(objects);
             var output = new DataOutputStream(Files.newOutputStream(index, StandardOpenOption.CREATE_NEW))) {
            for (Path object : stream) {
                LinuxSpace.snapshotCheckpoint();
                String id = object.getFileName().toString();
                if (!id.matches("[0-9a-f]{16}") || !Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("对象目录存在异常条目");
                byte[] owner = Os.getxattr(object.toString(), OWNER);
                byte[] mode = Os.getxattr(object.toString(), MODE);
                if (owner.length != 8 || mode.length != 4) throw new IOException("对象属性长度错误");
                output.writeUTF(id);
                output.write(owner);
                output.write(mode);
            }
            output.writeUTF("");
            output.writeInt(0x4e470002);
            try (var paths = Files.walk(root)) {
                for (var it = paths.iterator(); it.hasNext();) {
                    LinuxSpace.snapshotCheckpoint();
                    Path path = it.next();
                    boolean dir = Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS);
                    if (path.equals(root) || (!dir && !objects.equals(path.getParent()))) continue;
                    var keys = java.util.Arrays.asList(Os.listxattr(path.toString()));
                    for (int key = dir ? 0 : 2; key < EXTRA.length; key++) {
                        if (!keys.contains(EXTRA[key])) continue;
                        byte[] value = Os.getxattr(path.toString(), EXTRA[key]);
                        checkLength(key, value.length);
                        output.writeUTF(root.relativize(path).toString());
                        output.writeByte(key);
                        output.writeShort(value.length);
                        output.write(value);
                    }
                }
            }
            output.writeUTF("");
        } catch (ErrnoException e) {
            throw new IOException("读取对象属性失败", e);
        }
    }

    static void restore(Path root) throws IOException {
        Path index = root.resolve(INDEX);
        Path objects = objectDirectory(root);
        if (objects == null && !Files.exists(index, LinkOption.NOFOLLOW_LINKS)) return;
        if (objects == null || !Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("对象目录或属性清单缺失");
        var ids = new HashSet<String>();
        try (var input = new DataInputStream(Files.newInputStream(index))) {
            for (String id = input.readUTF(); !id.isEmpty(); id = input.readUTF()) {
                LinuxSpace.snapshotCheckpoint();
                if (!id.matches("[0-9a-f]{16}") || !ids.add(id)) throw new IOException("无效的对象编号");
                Path object = objects.resolve(id);
                if (!Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) throw new IOException("对象缺失");
                byte[] owner = new byte[8];
                byte[] mode = new byte[4];
                input.readFully(owner);
                input.readFully(mode);
                Os.setxattr(object.toString(), OWNER, owner, 0);
                Os.setxattr(object.toString(), MODE, mode, 0);
            }
            int version = input.read();
            if (version != -1) {
                if (version != 0x4e || input.read() != 0x47 || input.readUnsignedShort() != 2)
                    throw new IOException("Unknown NG attribute version");
                for (String name = input.readUTF(); !name.isEmpty(); name = input.readUTF()) {
                    LinuxSpace.snapshotCheckpoint();
                    Path path = root;
                    int key = input.readUnsignedByte();
                    int length = input.readUnsignedShort();
                    checkLength(key, length);
                    for (String part : name.split("/", -1)) {
                        if (part.isEmpty() || part.equals(".") || part.equals("..")
                                || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                            throw new IOException("Invalid attribute path");
                        path = path.resolve(part);
                    }
                    if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                            && !(key == 2 && objects.equals(path.getParent()) && ids.contains(path.getFileName().toString())))
                        throw new IOException("Invalid attribute target");
                    byte[] data = new byte[length];
                    input.readFully(data);
                    Os.setxattr(path.toString(), EXTRA[key], data, 1 /* XATTR_CREATE */);
                }
            }
            if (input.read() != -1) throw new IOException("属性清单存在额外数据");
        } catch (ErrnoException e) {
            throw new IOException("恢复对象属性失败", e);
        }
        try (var stream = Files.newDirectoryStream(objects)) {
            for (Path object : stream)
                if (!ids.contains(object.getFileName().toString())) throw new IOException("对象缺少属性");
        }
        Files.delete(index);
    }
}
