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

    public static void main(String[] args) throws IOException {
        Path data = Path.of(args[0]);
        Path record = data.resolve("record");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", Integer.parseInt(args[1])), 8);
        server.createContext("/", x -> {
            try (x) {
                try {
                    switch (x.getRequestMethod() + " " + x.getRequestURI().getPath()) {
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
        server.start();
        System.out.println("READY " + server.getAddress().getPort());
    }
}
