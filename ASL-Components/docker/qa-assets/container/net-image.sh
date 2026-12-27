set -eu
export PATH=/usr/local/bin:/usr/bin:/bin HOME=/root
unset DOCKER_HOST DOCKER_CONTEXT DOCKER_BUILDKIT BUILDX_BUILDER
export BUILDKIT_PROGRESS=plain
if [ -x /usr/local/bin/ng-bk-probe ]; then NG_MOUNT_VIEW=private NG_PEER_VIEW=tree NG_NETLINK_MODE=loopback /usr/local/bin/ng-bk-probe; fi
p="build-$2"
work="/home/$1/$p"
mkdir "$work"
cd "$work"
export COMPOSE_PROJECT_NAME="$p" NG_TEST_PASSWORD="ng-$2-$RANDOM-$RANDOM"
tag=localhost/$p
cleanup(){
    docker compose logs --tail 6 web db 2>&1 || :
    docker compose down -v --timeout 2 || :
    docker image rm "$tag:cli" "$tag:compose" || :
    rm -f Dockerfile BuildWeb.java compose.yaml .dockerignore
    cd /
    rmdir "$work" || :
}
trap cleanup EXIT
printf '%s\n' "$3" | sed -e "s|localhost/asl-ng-jdbc:1|$tag:compose|" -e '/^  web:$/a\    build:\n      context: .\n      network: host\n      args:\n        ORIGIN: compose' > compose.yaml
printf 'compose.yaml\n' >.dockerignore
cat > BuildWeb.java <<'JAVA'
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.sql.DriverManager;
import java.nio.charset.StandardCharsets;

public class BuildWeb {
    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("network")) {
            try (var socket = new java.net.Socket()) {
                socket.connect(new InetSocketAddress("example.com",443),10000);
                System.out.println("BUILD-DNS-TCP-OK");
            }
            return;
        }
        if (args.length > 0) {
            System.out.println("CLI-CLASS-" + System.getenv("ORIGIN"));
            return;
        }
        var server = HttpServer.create(new InetSocketAddress(18080), 8);
        server.createContext("/sql", exchange -> {
            try (var c = DriverManager.getConnection("jdbc:postgresql://db:5432/postgres?sslmode=disable&connectTimeout=3", "postgres", System.getenv("PGPASSWORD"));
                 var st = c.createStatement()) {
                st.execute("CREATE TABLE IF NOT EXISTS checks (id SERIAL PRIMARY KEY)");
                try (var row = st.executeQuery("INSERT INTO checks DEFAULT VALUES RETURNING id")) {
                    row.next();
                    byte[] bytes = (System.getenv("ORIGIN")+"-postgres-"+row.getInt(1)+"\n").getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            } catch (Exception e) {
                System.err.println(e.getMessage());
                exchange.sendResponseHeaders(503,-1);
            } finally {
                exchange.close();
            }
        });
        server.start();
        System.out.println("BUILDWEB-READY");
    }
}
JAVA
printf '// build %s\n' "$2" >> BuildWeb.java
cat > Dockerfile <<'DOCKER'
FROM localhost/asl-ng-jdbc:1
USER 0:0
COPY --chmod=0644 BuildWeb.java /sample/BuildWeb.java
RUN ["/usr/lib/jvm/java-21-openjdk-arm64/bin/java", "-m", "jdk.compiler/com.sun.tools.javac.Main", "-d", "/sample", "/sample/BuildWeb.java"]
ARG ORIGIN=cli
RUN ["/usr/lib/jvm/java-21-openjdk-arm64/bin/java", "-Djava.net.preferIPv4Stack=true", "-cp", "/sample", "BuildWeb", "network"]
ENV ORIGIN=$ORIGIN
USER 1000:1000
ENTRYPOINT ["/usr/lib/jvm/java-21-openjdk-arm64/bin/java","-Djava.net.preferIPv4Stack=true","-cp","/sample:/sample/jdbc.jar","BuildWeb"]
DOCKER
docker build --network=host -t "$tag:cli" .
docker run --pull never --rm "$tag:cli" check | grep CLI-CLASS-cli
docker compose build --no-cache
cli=$(docker image inspect -f '{{.Id}}' "$tag:cli")
built=$(docker image inspect -f '{{.Id}}' "$tag:compose")
test "$cli" != "$built"
echo "BUILT $cli $built"
docker compose up -d --no-build --pull never
test "$(docker inspect -f '{{.Image}}' "$(docker compose ps -q web)")" = "$built"
request(){
    exec 3<>/dev/tcp/127.0.0.1/18763 || return 1
    printf 'GET /sql HTTP/1.0\r\nHost: localhost\r\nConnection: close\r\n\r\n' >&3 || return 1
    cat <&3
    exec 3>&-
}
for i in {1..60};do
    if request 2>/dev/null | grep '^compose-postgres-1$';then break;fi
    sleep 1
done
request |grep '^compose-postgres-2$'
echo "PASS java-build"
