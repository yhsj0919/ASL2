set -eu
export PATH=/usr/local/bin:/usr/bin:/bin HOME=/root DOCKER_HOST=unix:///run/docker.sock
p="dual-$2"
work="/home/$1/$p"
client="$p-client"
server="$p-server"
cleanup() {
    docker logs --tail 24 "$client" 2>&1 || :
    docker logs --tail 6 "$server" 2>&1 || :
    docker rm -f "$client" "$server" >/dev/null 2>&1 || :
    docker network rm "$p-a" "$p-b" >/dev/null 2>&1 || :
    rm -f "$work/phase" "$work/done"
    rmdir "$work" || :
}
trap cleanup EXIT
ready() {
    for i in {1..45};do
        if [ "$(docker logs "$server" 2>&1 |grep -c 'READY 18080')" -ge "$1" ];then return;fi
        sleep 1
    done
    return 1
}
phase() {
    echo "$1" >"$work/phase"
    for i in {1..40};do
        if test -f "$work/done" && test "$(cat "$work/done")" = "$1";then echo "PASS $1";return;fi
        test "$(docker inspect -f '{{.State.Running}}' "$client")" = true
        sleep .35
    done
    return 1
}
inspect() {
    docker inspect -f '{{range .NetworkSettings.Networks}}{{println .IPAddress .GlobalIPv6Address .Gateway .IPv6Gateway .Aliases}}{{end}}' "$client" | grep -F '172.30.82.26 fd42:82::26' | grep visitor
}
case "$3" in
start)
    mkdir "$work"
    docker network create --subnet 172.30.80.0/24 "$p-a"
    docker network create --ipv6 --subnet 172.30.81.0/24 --subnet 172.30.82.0/24 --subnet fd42:81::/64 --subnet fd42:82::/64 "$p-b"
    docker run -d --pull never --name "$server" --network "$p-b" --network-alias ledger --ip 172.30.82.41 --ip6 fd42:82::41 --expose 18080 --ipc none --user 1000:1000 --cap-drop ALL --read-only localhost/asl-ng-jdbc:1
    ready 1
    docker network connect --ip 172.30.80.41 --alias stable "$p-a" "$server"
    docker run -d --pull never --name "$client" --network "$p-a" -v "$work:/test" ubuntu:24.04 bash -ec '
        set -o pipefail
        health(){
            printf "GET /health HTTP/1.1\r\nHost: ledger\r\nConnection: keep-alive\r\n\r\n" >&3
            read -rt 4 status <&3
            echo "$status"
            [[ $status == *" 200 "* ]]
            while IFS= read -rt 4 line <&3;do [[ $line == $(printf "\r") ]] && break;done
            read -rt 4 -N36 token <&3
        }
        last=$(cat /test/done 2>/dev/null || :)
        while sleep .2;do
            n=$(cat /test/phase 2>/dev/null || :)
            [[ -n $n && $n != "$last" ]] || continue
            echo "STEP $n"
            case $n in
            connected|restart|engine|again)
                getent -s dns ahostsv4 ledger | grep -F 172.30.82.41
                getent -s dns hosts ledger | grep -F fd42:82::41
                exec 3<>/dev/tcp/fd42:82::41/18080
                health
                health
                exec 4<&3
                exec 3<>/dev/tcp/172.30.80.41/18080
                health
                exec 5<&3
                exec 3<>/dev/tcp/172.30.82.41/18080
                health
                health
                ;;
            cut)
                rc=0; read -rt 3 status <&3 || rc=$?
                echo "READ_AFTER_DETACH=$rc"
                [[ $rc == 1 ]]
                rc=0; read -rt 3 status <&4 || rc=$?
                echo "READ6_AFTER_DETACH=$rc"
                [[ $rc == 1 ]]
                exec 4>&-
                exec 3<&5
                health
                echo STABLE_FLOW_OK
                exec 3>&- 5>&-
                ;;
            absent)
                if getent -s dns hosts ledger;then exit 12;fi
                if (exec 3<>/dev/tcp/fd42:82::41/18080);then exit 13;fi
                ;;
            esac
            last=$n
            echo "$n" >/test/done
        done'
    docker network connect --ip 172.30.82.26 --ip6 fd42:82::26 --alias visitor "$p-b" "$client"
    inspect
    phase connected
    docker restart -t 1 "$client"
    inspect
    phase restart
    docker stop -t 1 "$client" "$server"
    trap - EXIT
    ;;
finish)
    docker start "$server"
    ready 2
    docker start "$client"
    inspect
    phase engine
    docker network disconnect "$p-b" "$client"
    phase cut
    docker restart -t 1 "$client"
    phase absent
    docker network connect --ip 172.30.82.26 --ip6 fd42:82::26 --alias visitor "$p-b" "$client"
    phase again
    ;;
esac
