set -eu
export PATH=/usr/local/bin:/usr/bin:/bin HOME=/root DOCKER_HOST=unix:///run/docker.sock
p="ports-$2"
work="/home/$1/$p"
cleanup(){
    docker logs --tail 24 "$p" || :
    docker rm -f "$p" || :
    docker network rm "$p-net" || :
    rm -f "$work/probe" "$work"/go[1-6]
    rmdir "$work" || :
}
trap cleanup EXIT
mkdir "$work"
cp /tmp/ngports "$work/probe"
chmod 755 "$work/probe"
docker network create --ipv6 --subnet 172.30.87.0/24 --subnet fd42:87::/64 "$p-net"
id=$(docker run -d --pull never --name "$p" --network "$p-net" --ip6 fd42:87::41 -v "$work:/test" ubuntu:24.04 bash -ec 'cp /test/probe /tmp/probe; chmod +x /tmp/probe; exec /tmp/probe')
key=$(printf 'view-%s' "$id"|sha256sum)
view=/var/lib/asl-docker/engine/ng-live/${key%% *}/routes
phase(){
    for i in {1..120};do
        if docker logs "$p" 2>&1|grep -q "PHASE $1";then break;fi
        test "$(docker inspect -f '{{.State.Running}}' "$p")" = true
        sleep .12
    done
    docker logs "$p" 2>&1|grep "PHASE $1"
    n=$(grep -c '^B ' "$view" || :)
    echo "CHECK $1 ports=$n bytes=$(wc -c <"$view")"
    test "$n" = "$2"
    if test "$n" = 96;then test "$(wc -c <"$view")" -gt 16384;fi
    touch "$work/go$1"
}
phase 1 96
phase 2 0
phase 3 0
phase 6 1
phase 4 0
phase 5 96
docker kill -s KILL "$p"
for i in {1..50};do test -f "$view" || break;sleep .05;done
test ! -e "$view"
echo "PASS ports"
