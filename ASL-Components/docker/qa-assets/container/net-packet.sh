set -eu
export PATH=/usr/local/bin:/usr/bin:/bin HOME=/root DOCKER_HOST=unix:///run/docker.sock
p="packet-$2"
work="/home/$1/$p"
cleanup(){
    docker logs --tail 12 "$p" || :
    docker rm -f "$p" || :
    docker network rm "$p-net" || :
    rm -f "$work/probe" "$work/done"
    rmdir "$work" || :
}
trap cleanup EXIT
mkdir "$work"
cp /tmp/ng6packet "$work/probe"
chmod 755 "$work/probe"
docker network create --ipv6 --subnet 172.30.86.0/24 --subnet fd42:86::/64 "$p-net"
docker run -d --pull never --name "$p" --network "$p-net" --ip 172.30.86.41 --ip6 fd42:86::41 -p '[::]:38204:18204/tcp' -p '[::]:38205:18205/udp' -v "$work:/test" ubuntu:24.04 bash -ec 'cp /test/probe /tmp/probe; chmod +x /tmp/probe; exec /tmp/probe'
for i in {1..20};do
    if docker logs "$p" 2>&1|grep READY6;then break;fi
    sleep .25
done
docker logs "$p" 2>&1|grep READY6
docker inspect -f '{{json .NetworkSettings.Ports}}' "$p"
docker run --rm --pull never --network "$p-net" -v "$work:/test" ubuntu:24.04 bash -ec 'cp /test/probe /tmp/probe; chmod +x /tmp/probe; exec /tmp/probe client'
echo "LAN $p"
for i in {1..120};do
    if test -f "$work/done";then echo PASS-LAN;exit 0;fi
    sleep .5
done
exit 9
