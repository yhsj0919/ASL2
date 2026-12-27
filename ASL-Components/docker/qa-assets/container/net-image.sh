set -eu
export PATH=/usr/local/bin:/usr/bin:/bin HOME=/root
unset DOCKER_HOST DOCKER_CONTEXT DOCKER_BUILDKIT BUILDX_BUILDER
export BUILDKIT_PROGRESS=plain
if [ -x /usr/local/bin/ng-bk-probe ]; then NG_MOUNT_VIEW=private NG_PEER_VIEW=tree NG_NETLINK_MODE=loopback /usr/local/bin/ng-bk-probe; fi
# Obtain an actual containerd native snapshot via its API. Never evaluate
# the mount command printed by ctr.
(
  set -eu
  ns="ng-matrix-$2"
  snap(){ ctr -a /run/asl-docker/ctr.sock -n "$ns" snapshots --snapshotter native "$@"; }
  trap 'snap rm view 2>/dev/null || :;snap rm base 2>/dev/null || :;snap rm active 2>/dev/null || :;ctr -a /run/asl-docker/ctr.sock namespaces rm "$ns" 2>/dev/null || :' EXIT
  snap prepare active
  path=$(snap mounts /target active | awk '$1=="mount" && $3=="bind"{print $4}')
  [[ "$path" =~ ^/var/lib/asl-docker/ctr/io\.containerd\.snapshotter\.v1\.native/snapshots/[0-9]+$ ]]
  printf native >"$path/qa-check"
  snap commit base active
  snap view view base
  ro=$(snap mounts /target view | awk '$1=="mount" && $3=="bind" && $7=="rbind,ro"{print $4}')
  test "$ro" = "$path"
  NG_MOUNT_VIEW=private NG_PEER_VIEW=tree NG_NETLINK_MODE=loopback /usr/local/bin/ng-bk-probe native "$ro"
)
p="build-$2"
work="/home/$1/$p"
if [ "${5:-}" = resume ]; then
    test -d "$work" && test ! -L "$work" && test "$(cat "$work/.cycle")" = "$2" || exit 1
    rm -f "$work/.cycle"
else
    mkdir "$work"
    if [ "${5:-}" = interrupt ]; then echo "$2" >"$work/.cycle"; fi
fi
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
printf '%s\n' "$3" | sed -e "s|localhost/asl-ng-jdbc:1|$tag:compose|" -e '/^  web:$/a\    build:\n      context: .\n      args:\n        ORIGIN: compose' | sed '/^  backend:$/a\    enable_ipv6: true' > compose.yaml
printf 'compose.yaml\n' >.dockerignore
cat > BuildWeb.java <<'JAVA'
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.sql.DriverManager;
import java.nio.charset.StandardCharsets;

public class BuildWeb {
    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("network")) {
            var cwd=java.nio.file.Path.of("").toAbsolutePath();
            if (!cwd.toString().equals("/sample/work") || !java.nio.file.Files.exists(cwd.resolve("BuildWeb.java"))) throw new Exception("wrong cwd "+cwd);
            var source=java.nio.file.Path.of("/context/BuildWeb.java");
            var cache=java.nio.file.Path.of("/cache/ng-test");
            if (!java.nio.file.Files.readString(source).contains("class BuildWeb")) throw new Exception("bind read");
            try {
                java.nio.file.Files.writeString(java.nio.file.Path.of("/context/must-not-write"),"x");
                throw new Exception("writable bind");
            } catch (java.nio.file.FileSystemException expected) {
                if (!expected.getReason().contains("Read-only")) throw expected;
            }
            if ("cli".equals(System.getenv("ORIGIN"))) java.nio.file.Files.writeString(cache,java.nio.file.Files.readString(source));
            else if(!java.nio.file.Files.readString(cache).equals(java.nio.file.Files.readString(source))) throw new Exception("cache miss");
            System.out.println("WORKDIR-EROFS-CACHE-"+System.getenv("ORIGIN"));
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
WORKDIR /sample/work
COPY --chmod=0644 BuildWeb.java ./BuildWeb.java
RUN --mount=type=bind,source=.,target=/context --mount=type=cache,target=/cache ["/usr/lib/jvm/java-21-openjdk-arm64/bin/java", "-m", "jdk.compiler/com.sun.tools.javac.Main", "-d", "/sample", "/context/BuildWeb.java"]
ARG ORIGIN=cli
ENV ORIGIN=$ORIGIN
RUN --mount=type=bind,source=.,target=/context --mount=type=cache,target=/cache ["/usr/lib/jvm/java-21-openjdk-arm64/bin/java", "-Djava.net.preferIPv4Stack=true", "-cp", "/sample", "BuildWeb", "network"]
USER 1000:1000
ENTRYPOINT ["/usr/lib/jvm/java-21-openjdk-arm64/bin/java","-Djava.net.preferIPv4Stack=true","-cp","/sample:/sample/jdbc.jar","BuildWeb"]
DOCKER
bash -c "$4" mounts "$p" "${5:-normal}"
docker build -t "$tag:cli" .
docker run --pull never --rm "$tag:cli" check | grep CLI-CLASS-cli
docker compose build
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
db=$(docker compose ps -q db)
ip6=$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.GlobalIPv6Address}}{{end}}' "$db")
test -n "$ip6"
export PGPASSWORD="$NG_TEST_PASSWORD"
docker run --rm --pull never --network "${p}_backend" -e PGPASSWORD -e PGSSLMODE=disable -e PGCONNECT_TIMEOUT=5 --user 999:999 --entrypoint /usr/lib/postgresql/16/bin/psql postgres:16-bookworm -h "$ip6" -U postgres -Atc "select 'PG6-OK-'||count(*) from checks where family(inet_server_addr())=6" |grep PG6-OK-2
echo "PASS java-build"
