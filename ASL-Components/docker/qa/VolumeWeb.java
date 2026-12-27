import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

/** Independent HTTP, writable volume and outbound transport checks. */
public final class VolumeWeb {
    private static final String boot = UUID.randomUUID().toString();

    private static void reply(HttpExchange x, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        x.sendResponseHeaders(status, bytes.length);
        try (var stream = x.getResponseBody()) {
            stream.write(bytes);
        }
    }

    private static java.sql.Connection pg() throws java.sql.SQLException {
        return java.sql.DriverManager.getConnection(
            "jdbc:postgresql://db:5432/postgres?sslmode=disable&connectTimeout=4&socketTimeout=10",
            "postgres", System.getenv().getOrDefault("PGPASSWORD", ""));
    }

    private static int backend(java.sql.Connection conn) throws java.sql.SQLException {
        try (var query = conn.createStatement(); var rows = query.executeQuery("SELECT pg_backend_pid()")) {
            rows.next();
            return rows.getInt(1);
        }
    }

    private static String db(String value) throws IOException {
        if (System.getenv("PG_JDBC") != null) {
            try (var conn = pg(); var stmt = conn.createStatement()) {
                if (System.getenv("PGPASSWORD") != null) {
                    try (var second = pg(); var third = pg()) {
                        if (java.util.Set.of(backend(conn), backend(second), backend(third)).size() != 3)
                            throw new IOException("backend count");
                        System.out.println("Three concurrent PostgreSQL backends");
                    }
                }
                System.out.println("PostgreSQL " + conn.getMetaData().getDatabaseProductVersion());
                if (value != null) {
                    stmt.execute("CREATE TABLE trial (id uuid primary key)");
                    try (var insert = conn.prepareStatement("INSERT INTO trial VALUES (?)")) {
                        insert.setObject(1, UUID.fromString(value));
                        insert.executeUpdate();
                    }
                }
                try (var rows = stmt.executeQuery("SELECT id FROM trial")) {
                    if (!rows.next()) throw new IOException("no committed row");
                    return rows.getString(1);
                }
            } catch (java.sql.SQLException ex) {
                ex.printStackTrace();
                throw new IOException(ex);
            }
        }
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("db", 19442), 3000);
            socket.setSoTimeout(4000);
            String command = value == null ? "R" + "0".repeat(36) : "W" + value;
            socket.getOutputStream().write(command.getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readNBytes(36), StandardCharsets.US_ASCII);
        }
    }

    public static void main(String[] args) throws IOException {
        Path data = Path.of(args[0]);
        Path record = data.resolve("record");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", Integer.parseInt(args[1])), 8);
        server.createContext("/", x -> {
            try (x) {
                try {
                    switch (x.getRequestMethod() + " " + x.getRequestURI().getPath()) {
                        case "GET /isolation" -> {
                            try { db(null); reply(x, 409, "unexpected db access"); }
                            catch (java.net.UnknownHostException expected) {
                                try (var direct = new Socket()) {
                                    direct.connect(new InetSocketAddress(System.getenv("QA_PRIVATE_IP"), 19442), 2000);
                                    reply(x, 409, "unexpected IP access");
                                } catch (java.net.SocketException denied) {
                                    if (!denied.getMessage().contains("Permission denied")) throw denied;
                                    reply(x, 200, "name absent, IP denied");
                                }
                            }
                        }
                        case "PUT /database" -> {
                            String value = new String(x.getRequestBody().readNBytes(37), StandardCharsets.US_ASCII);
                            if (!UUID.fromString(value).toString().equals(value)) throw new IOException("invalid key");
                            String stored = db(value);
                            if (!stored.equals(value)) throw new IOException("write did not commit");
                            Files.writeString(Path.of("/audit/record"), "audit-" + value);
                            Files.writeString(record, "web-" + value);
                            try {
                                Files.move(record, Path.of("/audit/unexpected"), StandardCopyOption.ATOMIC_MOVE);
                                throw new IOException("cross-volume rename succeeded");
                            } catch (java.nio.file.AtomicMoveNotSupportedException expected) {
                                reply(x, 200, stored);
                            }
                        }
                        case "GET /database" -> reply(x, 200, db(null) + "|" + Files.readString(record)
                            + "|" + Files.readString(Path.of("/audit/record")));
                        case "GET /health" -> reply(x, 200, boot);
                        case "PUT /record" -> {
                            byte[] value = x.getRequestBody().readNBytes(257);
                            if (value.length == 0 || value.length > 256) {
                                reply(x, 400, "invalid size");
                                return;
                            }
                            Path pending = Files.createTempFile(data, "write-", ".tmp");
                            try {
                                Files.write(pending, value);
                                Files.move(pending, record, StandardCopyOption.ATOMIC_MOVE,
                                           StandardCopyOption.REPLACE_EXISTING);
                            } finally {
                                Files.deleteIfExists(pending);
                            }
                            reply(x, 200, "saved");
                        }
                        case "GET /record" -> {
                            if (Files.exists(record)) reply(x, 200, Files.readString(record));
                            else reply(x, 404, "missing");
                        }
                        case "GET /callback" -> {
                            int port = Integer.parseInt(System.getenv("QA_CALLBACK_PORT"));
                            try (Socket socket = new Socket()) {
                                socket.connect(new InetSocketAddress("127.0.0.1", port), 3000);
                                socket.setSoTimeout(3000);
                                byte[] nonce = socket.getInputStream().readNBytes(36);
                                reply(x, 200, new String(nonce, StandardCharsets.US_ASCII));
                            }
                        }
                        case "GET /outbound" -> {
                            try (Socket socket = new Socket()) {
                                socket.connect(new InetSocketAddress("example.com", 80), 4000);
                                socket.setSoTimeout(4000);
                                socket.getOutputStream().write(
                                    "HEAD / HTTP/1.0\r\nHost: example.com\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                                String line = new String(socket.getInputStream().readNBytes(12), StandardCharsets.US_ASCII);
                                reply(x, line.matches("HTTP/1[.][01] [23][0-9]{2}") ? 200 : 502, line);
                            }
                        }
                        default -> reply(x, 404, "unknown route");
                    }
                } catch (IOException ex) {
                    ex.printStackTrace();
                    if (x.getResponseCode() < 0) reply(x, 503, ex.getClass().getSimpleName());
                }
            }
        });
        if (System.getenv("QA_SECOND_PORT") != null) {
            var second = HttpServer.create(new InetSocketAddress("127.0.0.1", 18081), 4);
            second.createContext("/health", x -> { try (x) { reply(x, 200, boot); } });
            second.start();
        }
        server.start();
        System.out.println("READY " + server.getAddress().getPort());
    }
}
