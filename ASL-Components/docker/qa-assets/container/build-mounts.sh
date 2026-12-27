set -eu
export NG_MARKER="test-$1"
tag=localhost/$1
trap 'docker image rm "$tag:mounts" "$tag:writer1" "$tag:writer2" >/dev/null 2>&1 || :;if [ -n "${agent:-}" ];then kill "$agent" 2>/dev/null || :;wait "$agent" || :;fi;rm -f Mountfile MountCheck.java "$sock"' EXIT
sock=/tmp/$1.sock
/usr/local/bin/ng-bk-probe agent "$sock" &
agent=$!
for i in {1..50};do [ -S "$sock" ] && break;sleep .05;done
cat > MountCheck.java <<'JAVA'
import java.nio.file.*;
import java.net.*;
import java.nio.channels.*;
class MountCheck {
 public static void main(String[] args) throws Exception {
   var one=Path.of("/one");
   var secret=Path.of("/run/secrets/marker");
   var ram=Path.of("/ram/item");
   var agent=Path.of("/run/buildkit/ssh_agent.0");
   if(args.length>0 && args[0].equals("parallel")){
     var self=System.getenv("WRITER");
     var peer=self.equals("one")?"two":"one";
     var shared=Path.of("/shared");
     var own=Path.of("/private/value");
     Files.writeString(own,self,StandardOpenOption.CREATE_NEW);
     Files.createFile(shared.resolve(self));
     for(int i=0;!Files.exists(shared.resolve(peer)) && i<400;i++)Thread.sleep(25);
     if(!Files.exists(shared.resolve(peer)) || !Files.readString(own).equals(self))throw new Exception("cache visibility");
     System.out.println("SHARED-PRIVATE-"+self);
     return;
   }
   if(args.length>0 && args[0].equals("cache")){
     var dir=Path.of("/cache");
     var lock=dir.resolve("active");
     var count=dir.resolve("count");
     Files.createFile(lock);
     try {
       int n=Files.exists(count)?Integer.parseInt(Files.readString(count)):0;
       Thread.sleep(450);
       Files.writeString(count,""+(n+1));
       try {
         Files.move(count,Path.of("cross"),StandardCopyOption.ATOMIC_MOVE);
         throw new Exception("cross-mount move succeeded");
       }catch(AtomicMoveNotSupportedException expected){}
       if(!Files.exists(count)||Files.exists(Path.of("cross")))throw new Exception("rename damaged source");
       System.out.println("LOCKED-CACHE-EXDEV-"+(n+1));
     }finally{Files.delete(lock);}
     return;
   }
   if(args.length!=0){
     for(var path:new Path[]{one,secret,ram,agent}) if(Files.exists(path)) throw new Exception("leaked "+path);
     System.out.println("STEP-CLEAN"); return;
   }
   if(!Files.readString(one).equals(Files.readString(Path.of("MountCheck.java"))))throw new Exception("file");
   try{Files.writeString(one,"x");throw new Exception("rw");}catch(FileSystemException e){if(!e.getReason().contains("Read-only"))throw e;}
   System.out.println("FILE-BIND-OK");
   try {Files.writeString(secret,"blocked");throw new Exception("secret writable");}
   catch(FileSystemException e){if(!e.getReason().contains("Read-only"))throw e;}
   if(!Files.readString(secret).startsWith("test-build-"))throw new Exception("secret");
   if(!Files.getPosixFilePermissions(secret).equals(java.nio.file.attribute.PosixFilePermissions.fromString("r--------"))) throw new Exception("secret mode");
   System.out.println("SECRET-OK");
   if(!Files.isDirectory(Path.of("/ram")))throw new Exception("tmpfs root");
   Files.createDirectory(Path.of("/ram/sub"));
   Files.writeString(Path.of("/ram/sub/data"),"ram-test");
   Files.move(Path.of("/ram/sub/data"),ram,StandardCopyOption.ATOMIC_MOVE);
   Files.delete(Path.of("/ram/sub"));
   if(!Files.readString(Path.of("/ram/../one")).equals(Files.readString(one)))throw new Exception("mount parent");
   if(!Files.readString(Path.of("../../one")).equals(Files.readString(one)))throw new Exception("relative");
   System.out.println("CROSS-PATH-OK");
   if(!Files.readString(ram).equals("ram-test"))throw new Exception("tmpfs");
   System.out.println("MEMORY-OK");
   try(var c=SocketChannel.open(StandardProtocolFamily.UNIX)){
     c.connect(UnixDomainSocketAddress.of(agent));
     var out=java.nio.ByteBuffer.wrap(new byte[]{0,0,0,1,11});
     while(out.hasRemaining())c.write(out);
     var in=java.nio.ByteBuffer.allocate(9);
     while(in.hasRemaining())if(c.read(in)<0)throw new Exception("agent eof");
     if(!java.util.Arrays.equals(in.array(),new byte[]{0,0,0,5,12,0,0,0,0}))throw new Exception("agent reply");
   }
   System.out.println("SSH-LIST-OK");
 }
}
JAVA
cat >Mountfile <<'DOCKER'
FROM localhost/asl-ng-jdbc:1
USER 0:0
WORKDIR /sample/work
COPY --chmod=0644 MountCheck.java .
RUN --mount=type=bind,source=MountCheck.java,target=/one --mount=type=tmpfs,target=/ram --mount=type=secret,id=marker,required=true --mount=type=ssh,required=true ["/usr/lib/jvm/java-21-openjdk-arm64/bin/java","MountCheck.java"]
RUN ["/usr/lib/jvm/java-21-openjdk-arm64/bin/java","MountCheck.java","clean"]
DOCKER
docker build -t "$tag:mounts" --no-cache --secret id=marker,env=NG_MARKER --ssh default="$sock" -f Mountfile .
cat >Mountfile <<'DOCKER'
FROM localhost/asl-ng-jdbc:1
USER 0:0
WORKDIR /sample/work
COPY --chmod=0644 MountCheck.java .
ARG WRITER
ENV WRITER=$WRITER
RUN --mount=type=cache,id=NGCACHE-shared,target=/shared,sharing=shared --mount=type=cache,id=NGCACHE-private,target=/private,sharing=private ["/usr/lib/jvm/java-21-openjdk-arm64/bin/java","MountCheck.java","parallel"]
RUN --mount=type=cache,id=NGCACHE,target=/cache,sharing=locked ["/usr/lib/jvm/java-21-openjdk-arm64/bin/java","MountCheck.java","cache"]
DOCKER
sed -i "s/NGCACHE/$1/g" Mountfile
docker build -t "$tag:writer1" --no-cache --build-arg WRITER=one -f Mountfile . &
a=$!
docker build -t "$tag:writer2" --no-cache --build-arg WRITER=two -f Mountfile . &
b=$!
failed=0
wait "$a" || failed=1
wait "$b" || failed=1
exit "$failed"
