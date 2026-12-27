package dev.asl.ng.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Guest account selection. Android continues to run the space under the app UID. */
public final class SpaceAccounts {
    public record Account(String name, long uid, long gid, String home, List<Long> groups) {}
    private static final Object ACCOUNT_CHANGES = new Object();
    private final LinuxSpace space;

    public SpaceAccounts(LinuxSpace space) { this.space = space; }

    public List<Account> ordinary() throws IOException {
        var groups = Files.readAllLines(space.guestPath("/etc/group").toPath());
        var accounts = new ArrayList<Account>();
        for (String row : Files.readAllLines(space.guestPath("/etc/passwd").toPath())) {
            String[] fields = row.split(":", -1);
            if (fields.length != 7 || !fields[5].startsWith("/") || fields[5].equals("/")
                    || !(fields[6].equals("/bin/bash") || fields[6].equals("/usr/bin/bash")
                    || fields[6].equals("/bin/sh") || fields[6].equals("/usr/bin/sh"))) continue;
            long uid = number(fields[2]), gid = number(fields[3]);
            if (uid < 1000 || uid >= 65534 || gid < 0 || !space.guestPath(fields[5]).isDirectory()) continue;
            var membership = new java.util.LinkedHashSet<Long>();
            for (String group : groups) {
                var parts = group.split(":", -1);
                if (parts.length != 4 || !List.of(parts[3].split(",")).contains(fields[0])) continue;
                long supplemental = number(parts[2]);
                if (supplemental >= 0 && supplemental != gid) membership.add(supplemental);
            }
            accounts.add(new Account(fields[0], uid, gid, fields[5], List.copyOf(membership)));
        }
        return List.copyOf(accounts);
    }

    private static long number(String text) {
        try {
            long value = Long.parseLong(text);
            return value >= 0 && value < 0xffffffffL ? value : -1;
        } catch (NumberFormatException invalid) { return -1; }
    }

    private java.nio.file.Path selection() throws IOException {
        return space.guestPath("/etc/.ng-default-user").toPath();
    }

    public Account selected() throws IOException {
        var path = selection();
        if (!Files.isRegularFile(path)) return null;
        String name = Files.readString(path).strip();
        return ordinary().stream().filter(user -> user.name().equals(name)).findFirst()
                .orElseThrow(() -> new IOException("默认普通用户已不可用 · " + name));
    }

    public void select(String name) throws IOException {
        synchronized (ACCOUNT_CHANGES) {
            if (ordinary().stream().noneMatch(user -> user.name().equals(name)))
                throw new IOException("找不到可用的普通用户 · " + name);
            var path = selection();
            var pending = Files.createTempFile(path.getParent(), ".ng-user-", ".tmp");
            try {
                Files.writeString(pending, name + "\n");
                Files.move(pending, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(pending);
            }
        }
    }

    public void createAndSelect(String name) throws IOException, InterruptedException {
        createAndSelect(name, null);
    }

    public void createAndSelect(String name, String password) throws IOException, InterruptedException {
        if (password != null && (password.isBlank() || password.indexOf('\n') >= 0 ||
                password.indexOf('\r') >= 0 || password.indexOf(0) >= 0))
            throw new IOException("密码不能为空或包含换行");
        if (name == null || "root".equals(name) || !name.matches("[a-z_][a-z0-9_-]{0,31}"))
            throw new IOException("用户名需以小写字母或下划线开头，可含数字和短横线");
        synchronized (ACCOUNT_CHANGES) {
            space.prepare();
            try (var command = space.startCommand(List.of("/usr/sbin/useradd", "-m", "-U", "-s", "/bin/bash", name),
                    Map.of())) {
                String output = new String(command.output().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).strip();
                if (!command.await().succeeded()) throw new IOException("无法创建普通用户 · " + output);
            }
            if (password != null) {
                try (var command = space.startCommand(List.of("/usr/sbin/chpasswd", "-c", "SHA512"), Map.of())) {
                    byte[] line = (name + ":" + password + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    try (var input = command.input()) { input.write(line); }
                    finally { java.util.Arrays.fill(line, (byte)0); }
                    command.output().transferTo(java.io.OutputStream.nullOutputStream());
                    if (!command.await().succeeded()) throw new IOException("密码设置失败，未切换默认账号");
                }
            }
            select(name);
        }
    }

    public LinuxSpace.Launch launch() throws IOException {
        var launch = space.launch();
        Account account = selected();
        if (account == null) return launch;
        var env = new java.util.LinkedHashMap<String, String>();
        for (String entry : launch.environment()) {
            int split = entry.indexOf('=');
            env.put(entry.substring(0, split), entry.substring(split + 1));
        }
        env.put("NG_UID", Long.toString(account.uid()));
        env.put("NG_GID", Long.toString(account.gid()));
        env.put("NG_GROUPS", account.groups().stream().map(String::valueOf)
                .collect(java.util.stream.Collectors.joining(",")));
        env.put("HOME", account.home());
        env.put("PWD", account.home());
        env.put("USER", account.name());
        env.put("LOGNAME", account.name());
        // Bash expands prompt escapes and substitutions. Only display literal login names.
        String promptName = account.name().matches("[A-Za-z0-9_.-]{1,64}") ? account.name() : Long.toString(account.uid());
        env.put("PS1", promptName + ":\\W$ ");
        return new LinuxSpace.Launch(launch.executable(), space.guestPath(account.home()).getPath(),
                launch.arguments(), env.entrySet().stream().map(entry -> entry.getKey() + "=" + entry.getValue())
                .toArray(String[]::new));
    }
}
