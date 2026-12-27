set -eu
export PATH=/usr/local/bin:/usr/bin:/bin HOME=/root DOCKER_HOST=unix:///run/docker.sock
p="six-$2"
work="/home/$1/$p"
cleanup(){
    docker logs --tail 8 "$p" || :
    docker rm -f "$p" || :
    docker network rm "$p-a" "$p-b" || :
    rm -f "$work/probe"
    rmdir "$work" || :
}
trap cleanup EXIT
echo "stage $0 $p"
if [ "$0" = v6 ];then
    mkdir "$work"
    cp /tmp/ng6probe "$work/probe"
    chmod 755 "$work/probe"
    docker network create --ipv6 --subnet 172.30.84.0/24 --subnet fd42:84::/64 "$p-a"
    docker network create --ipv6 --subnet 172.30.85.0/24 --subnet fd42:85::/64 "$p-b"
    docker run -d --pull never --name "$p" --network "$p-a" --expose 18181 --expose 18182 -v "$work:/test" ubuntu:24.04 bash -ec 'cp /test/probe /tmp/probe; chmod +x /tmp/probe; exec /tmp/probe'
    docker network connect --ip6 fd42:85::41 --alias sixhost "$p-b" "$p"
else
    if [ "$(docker inspect -f '{{.State.Running}}' "$p")" != true ];then docker start "$p";fi
fi
for i in {1..20};do
    if docker logs "$p" 2>&1 | grep private-ok;then break;fi
    sleep .25
done
docker logs "$p" 2>&1 | grep private-ok
docker inspect -f '{{json .NetworkSettings.Networks}}' "$p" | grep -F fd42:85::41
docker run --rm --pull never --network "$p-b" ubuntu:24.04 bash -ec '
    grep sixhost /etc/hosts
    exec 3<>/dev/tcp/fd42:85::41/18181
    read -rt 5 msg <&3
    echo "$msg"
    test "$msg" = native6
    if exec 5<>/dev/tcp/fd42:85::41/18182;then
        if read -rt 3 private <&5;then exit 11;fi
    fi
    echo "private denied"
    exec 4<>/dev/tcp/2606:4700:4700::1111/80
    printf "GET / HTTP/1.0\r\nHost: one.one.one.one\r\n\r\n" >&4
    read -rt 10 status <&4
    echo "external $status"
    [[ $status == HTTP/* ]]
'
if [ "$0" = v6 ];then trap - EXIT;fi
echo "PASS $0"
