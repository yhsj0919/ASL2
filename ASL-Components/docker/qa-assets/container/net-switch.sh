set -eu
export PATH=/usr/local/bin:/usr/bin:/bin HOME=/root DOCKER_HOST=unix:///run/docker.sock
work=$(mktemp -d /home/"$1"/ngswitch.XXXXXXXX)
p=sw-${work##*.}
p=${p,,}
cleanup() {
    docker logs --tail 5 "$p-server" 2>/dev/null || :
    cat "$work/client.log" 2>/dev/null || :
    docker rm -f "$p-client" "$p-server" >/dev/null 2>&1 || :
    docker network rm "$p-a" "$p-b" >/dev/null 2>&1 || :
    rm -f "$work"/{client.log,step,done,duplicate}
    rmdir "$work"
}
trap cleanup EXIT
docker network create --subnet 172.29.74.0/24 --gateway 172.29.74.1 --ip-range 172.29.74.16/28 --aux-address reserved=172.29.74.16 "$p-a"
docker network create --subnet 172.29.75.0/24 "$p-b"
docker run -d --pull never --name "$p-server" --network "$p-b" --network-alias ledger --ip 172.29.75.41 --expose 18080 --ipc none --user 1000:1000 --cap-drop ALL --read-only localhost/asl-ng-jdbc:1
docker run --rm --pull never --name "$p-client" --network "$p-a" -v "$work:/test" ubuntu:24.04 bash -ec '
    set -o pipefail
    echo "client $$"
    cat /etc/resolv.conf
    for n in 1 2 3 4; do
        for i in {1..90}; do
            if [[ -f /test/step && $(cat /test/step) == "$n" ]]; then break; fi
            sleep 1
        done
        test "$(cat /test/step)" = "$n"
        echo "STEP $n"
        if [[ $n == 2 || $n == 4 ]]; then
            getent -s dns ahostsv4 ledger | grep -F 172.29.75.41
            RES_OPTIONS=use-vc getent -s dns ahostsv4 ledger | grep -F 172.29.75.41
            getent hosts ledger | grep -F 172.29.75.41
            exec 3<>/dev/tcp/ledger/18080
            printf "GET /health HTTP/1.0\r\nHost: ledger\r\n\r\n" >&3
            read -t 6 line <&3
            echo "$line"
            [[ $line == *" 200 "* ]]
            exec 3>&-
        else
            if getent -s dns ahostsv4 ledger || getent hosts ledger; then exit 12; fi
            if (exec 3<>/dev/tcp/172.29.75.41/18080); then exit 13; fi
        fi
        echo "$n" >/test/done
    done
    getent -s dns ahostsv4 example.com
' >"$work/client.log" 2>&1 &
client=$!
step() {
    echo "$1" >"$work/step"
    for i in {1..60}; do
        if [ -f "$work/done" ] && [ "$(cat "$work/done")" = "$1" ]; then echo "PASS $1";return;fi
        kill -0 "$client" || return 1
        sleep 1
    done
    return 1
}
for i in {1..45}; do
    if docker logs "$p-server" 2>&1 | grep -q "READY 18080"; then break; fi
    sleep 1
done
docker logs --tail 8 "$p-server" 2>&1 | grep "READY 18080"
step 1
docker inspect -f '{{range .NetworkSettings.Networks}}{{println .IPAddress}}{{end}}' "$p-client" | grep -Fx 172.29.74.17
if docker network connect --ip 172.29.75.41 "$p-b" "$p-client" >"$work/duplicate" 2>&1; then exit 14;fi
grep 'unavailable' "$work/duplicate"
docker network connect --alias visitor --ip 172.29.75.22 "$p-b" "$p-client"
docker inspect -f '{{range .NetworkSettings.Networks}}{{println .IPAddress}}{{end}}' "$p-client" | grep -F 172.29.75.22
step 2
docker network disconnect "$p-b" "$p-client"
step 3
docker network connect --ip 172.29.75.22 "$p-b" "$p-client"
step 4
wait "$client"
docker rm -f "$p-server"
docker network rm "$p-a" "$p-b"
echo SWITCH_OK
