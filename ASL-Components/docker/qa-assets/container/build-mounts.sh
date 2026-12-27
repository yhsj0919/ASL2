set -eu
export NG_MARKER="test-$1"
tag=localhost/$1
trap 'docker image rm "$tag:mounts" "$tag:writer1" "$tag:writer2" >/dev/null 2>&1 || :;if [ -n "${agent:-}" ];then kill "$agent" 2>/dev/null || :;wait "$agent" || :;fi;rm -f TestPasswd TestGroup Mountfile Retryfile "$sock.log" MountCheck.java "$sock"' EXIT
sock=/tmp/$1.sock
if [ "$2" = resume ];then rm -f "$sock";fi
/usr/local/bin/ng-bk-probe agent "$sock" &
agent=$!
for i in {1..50};do [ -S "$sock" ] && break;sleep .05;done
cat > MountCheck.java <<'JAVA'
import java.nio.file.*;
import java.net.*;
import java.nio.channels.*;
class MountCheck {
 static byte[] field(java.io.DataInputStream d)throws Exception{
   int n=d.readInt();if(n<0||n>4096)throw new Exception("field");
   byte[] v=new byte[n];d.readFully(v);return v;
 }
 static java.io.DataInputStream data(byte[] v){return new java.io.DataInputStream(new java.io.ByteArrayInputStream(v));}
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
   if(args.length>0 && args[0].equals("nested")){
     var top=Path.of("/tree/MountCheck.java");
     var child=Path.of("/tree/cache");
     var item=child.resolve("own");
     var inner=child.resolve("source");
     var sub=child.resolve("ram/own");
     var source=Files.readString(top);
     if(!source.equals(Files.readString(inner)))throw new Exception("nested bind");
     for(var f:new Path[]{top,inner})try{Files.writeString(f,"bad");throw new Exception("writable child");}
     catch(FileSystemException e){if(!e.getReason().contains("Read-only"))throw e;}
     Files.writeString(item,"cache");Files.writeString(sub,"tmpfs");
     var attrs=Files.getFileAttributeView(sub,java.nio.file.attribute.UserDefinedFileAttributeView.class);
     byte[] value={0,1,0,2};
     attrs.write("probe",java.nio.ByteBuffer.wrap(value));
     var restored=java.nio.ByteBuffer.allocate(value.length);
     if(!attrs.list().contains("probe") || attrs.read("probe",restored)!=value.length ||
        !java.util.Arrays.equals(value,restored.array()))throw new Exception("tmpfs attrs");
     attrs.delete("probe");
     if(attrs.list().contains("probe"))throw new Exception("tmpfs remove");
     System.out.println("TMPFS-ATTR-OK");
     if(!Files.readString(sub.resolveSibling("../own")).equals("cache")||!Files.readString(sub).equals("tmpfs"))throw new Exception("nested data");
     try{Files.move(sub,item,StandardCopyOption.ATOMIC_MOVE);throw new Exception("nested move");}
     catch(AtomicMoveNotSupportedException expected){}
     if(!Files.readString(item).equals("cache"))throw new Exception("clobbered");
     Files.writeString(Path.of("/tree/cache/ng-nested-proof"),"NESTED-OK",StandardOpenOption.CREATE_NEW);
     System.out.println("NESTED-OK");return;
   }
   if(args.length>0 && args[0].equals("quota")){
     var proof=Path.of("/tree/cache/ng-nested-proof");
     if(!Files.readString(proof).equals("NESTED-OK"))throw new Exception("nested checkpoint");
     Files.delete(proof);
     System.out.println("NESTED-CHECKPOINT");
     var block=new byte[65536];
     Files.write(ram,block);
     try(var ch=FileChannel.open(ram,StandardOpenOption.WRITE)){ch.write(java.nio.ByteBuffer.wrap(new byte[]{1}),0);}
     var spill=ram.resolveSibling("spill");
     try{Files.write(spill,new byte[]{1});throw new Exception("quota ignored");}
     catch(java.io.IOException expected){if(!expected.getMessage().contains("No space"))throw expected;}
     Files.delete(ram);Files.write(spill,block);
     System.out.println("TMPFS-QUOTA-OK");
     Files.delete(spill);
     try(var mapFile=FileChannel.open(ram,StandardOpenOption.CREATE,StandardOpenOption.READ,StandardOpenOption.WRITE)){
       var mapped=mapFile.map(FileChannel.MapMode.READ_WRITE,0,65536);
       mapped.put(0,(byte)11);mapped.put(7,(byte)12);
       try(var out=FileChannel.open(spill,StandardOpenOption.WRITE,StandardOpenOption.CREATE_NEW)){
       if(out.write(java.nio.ByteBuffer.allocate(61440))!=61440)throw new Exception("short spill");
       try{out.write(java.nio.ByteBuffer.wrap(new byte[]{1}));throw new Exception("dirty page not charged");}
       catch(java.io.IOException expected){if(!expected.getMessage().contains("No space"))throw expected;}
       }
       Files.delete(spill);
       System.out.println("FIRST-DIRTY-OK");
       for(int pos=4096;pos<65536;pos+=4096)mapped.put(pos,(byte)1);
       mapped.put(65535,(byte)22);mapped.force();
       if(Files.readAllBytes(ram)[65535]!=22)throw new Exception("map readback");
       try{Files.write(spill,new byte[]{1});throw new Exception("mmap reservation missing");}
       catch(java.io.IOException expected){if(!expected.getMessage().contains("No space"))throw expected;}
       mapFile.truncate(0);
     }
     Files.delete(ram);Files.deleteIfExists(spill);
     System.out.println("MMAP-BUDGET-OK");
     var pool=java.util.concurrent.Executors.newFixedThreadPool(4);
     try{
       for(int turn=0;turn<6;turn++){
         var gate=new java.util.concurrent.CyclicBarrier(4);
         var writes=new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
         for(int i=0;i<4;i++){
           var path=ram.resolveSibling("writer"+i);
           writes.add(pool.submit(()->{
             try(var ch=FileChannel.open(path,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)){
               gate.await(10,java.util.concurrent.TimeUnit.SECONDS);
               if(ch.write(java.nio.ByteBuffer.wrap(block))!=block.length)throw new Exception("short");
               return 1;
             }catch(java.io.IOException e){if(!e.getMessage().contains("No space"))throw e;return 0;}
           }));
         }
         int won=0; for(var f:writes)won+=f.get();
         if(won!=1)throw new Exception("reservations "+won);
         for(int i=0;i<4;i++)Files.delete(ram.resolveSibling("writer"+i));
       }
     }finally{pool.shutdownNow();}
     System.out.println("PARALLEL-BUDGET-OK");return;
   }
   if(args.length>0 && args[0].equals("inode")){
     Files.createDirectory(ram);
     Files.createSymbolicLink(ram.resolve("link"),Path.of("target"));
     for(int i=0;i<253;i++)Files.createFile(ram.resolve("n"+i));
     try{Files.createFile(ram.resolve("full"));throw new Exception("inode budget ignored");}
     catch(java.io.IOException expected){if(!expected.getMessage().contains("No space"))throw expected;}
     Files.delete(ram.resolve("link"));Files.createFile(ram.resolve("back"));
     System.out.println("INODE-BUDGET-OK");return;
   }
   if(args.length>0 && args[0].equals("groups")){
     if(!Files.readString(secret).startsWith("test-build-"))throw new Exception("supplementary group");
     try{Files.readString(secret.resolveSibling("other"));throw new Exception("foreign gid");}catch(AccessDeniedException expected){}
     System.out.println("EXTRA-GROUP-OK");return;
   }
   if(args.length>0 && args[0].equals("user")){
     if(!Files.readString(secret).startsWith("test-build-") || (int)Files.getAttribute(secret,"unix:uid")!=1011)throw new Exception("uid");
     if(!Files.readString(secret.resolveSibling("group")).startsWith("test-build-"))throw new Exception("gid");
     try{Files.readString(secret.resolveSibling("other"));throw new Exception("foreign read");}catch(AccessDeniedException expected){}
     Files.writeString(ram,"mine");
     Files.setPosixFilePermissions(ram,java.nio.file.attribute.PosixFilePermissions.fromString("r--------"));
     try{Files.writeString(ram,"bad");throw new Exception("mode ignored");}catch(AccessDeniedException expected){}
     if((int)Files.getAttribute(ram,"unix:uid")!=1011)throw new Exception("owner");
     System.out.println("MULTIUSER-OK");return;
   }
   if(args.length>0 && args[0].equals("hold")){
     Files.writeString(ram,"volatile");
     Files.writeString(Path.of("/resume/host"),"checkpoint");
     if(!Files.readString(secret).startsWith("test-build-"))throw new Exception("secret");
     System.out.println("HOST-ARMED"); System.out.flush();Thread.sleep(90000);throw new Exception("no interruption");
   }
   if(args.length>0 && args[0].equals("resume")){
     if(Files.exists(ram)||Files.exists(secret))throw new Exception("stale");
     var checkpoint=Path.of("/resume/host");
     System.out.println(Files.exists(checkpoint)&&Files.readString(checkpoint).equals("checkpoint")?"HOST-CACHE-HIT":"HOST-CACHE-COLD");
     Files.writeString(checkpoint,"recovered");
     System.out.println("HOST-RESUMED");return;
   }
   if(args.length>0 && args[0].equals("abort")){
     Files.writeString(ram,"abort");
     Files.writeString(Path.of("/resume/check"),"held");
     if(!Files.readString(secret).startsWith("test-build-"))throw new Exception("missing");
     System.out.println("INTERRUPT-ARMED");Runtime.getRuntime().halt(42);
   }
   if(args.length>0 && args[0].equals("retry")){
     if(Files.exists(ram)||Files.exists(secret)||!Files.readString(Path.of("/resume/check")).equals("held"))throw new Exception("retry");
     System.out.println("RECOVERED-OK");return;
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
   for(var pinned:new Path[]{one,secret}){
      var attrs=Files.getFileAttributeView(pinned,java.nio.file.attribute.UserDefinedFileAttributeView.class);
      if(!attrs.list().isEmpty())throw new Exception("private attributes exposed");
      try{attrs.write("probe",java.nio.ByteBuffer.wrap(new byte[]{1}));throw new Exception("modified readonly attributes");}
      catch(FileSystemException denied){if(!denied.getReason().contains("Read-only"))throw denied;}
   }
   System.out.println("PINNED-ATTR-OK");
   Files.createDirectory(Path.of("/ram/sub"));
   Files.writeString(Path.of("/ram/sub/data"),"ram-test");
   Files.move(Path.of("/ram/sub/data"),ram,StandardCopyOption.ATOMIC_MOVE);
   Files.delete(Path.of("/ram/sub"));
   try(var entries=Files.list(Path.of("/ram"))){if(!entries.toList().equals(java.util.List.of(ram)))throw new Exception("directory");}
   try(var listing=Files.newDirectoryStream(Path.of("/ram"))){
     if(!(listing instanceof SecureDirectoryStream<Path> dir))throw new Exception("directory fd");
     try(var ch=dir.newByteChannel(Path.of("item"),java.util.Set.of(StandardOpenOption.READ))){
       if(ch.size()!=8)throw new Exception("relative fd");
     }
   }
   Files.createDirectory(Path.of("/ram/a"));
   Files.createDirectory(Path.of("/ram/a/b"));
   Files.createSymbolicLink(Path.of("/ram/branch"),Path.of("a/b"));
   Files.createSymbolicLink(Path.of("/ram/a/up"),Path.of("../../one"));
   if(!Files.readString(Path.of("/ram/branch/../up")).equals(Files.readString(one)))throw new Exception("link parent");
   var alias=Path.of("/ram/alias");
   Files.createSymbolicLink(alias,Path.of("item"));
   Files.createSymbolicLink(Path.of("/ram/hop"),Path.of("/ram/alias"));
   if(!Files.readString(Path.of("/ram/hop")).equals("ram-test")||!Files.readSymbolicLink(alias).toString().equals("item"))throw new Exception("links");
   Files.createSymbolicLink(Path.of("/ram/loop"),Path.of("loop"));
   try{Files.readString(Path.of("/ram/loop"));throw new Exception("loop");}catch(FileSystemException e){if(!e.getReason().contains("Too many"))throw e;}
   var many=Files.createDirectory(Path.of("/ram/many"));
   var expected=new java.util.HashSet<Path>();
   for(int i=0;i<80;i++)expected.add(Files.createFile(many.resolve("x".repeat(200)+i)));
   try(var first=Files.newDirectoryStream(many);var second=Files.newDirectoryStream(many)){
     var a=first.iterator();var b=second.iterator();
     var x=new java.util.HashSet<Path>();var y=new java.util.HashSet<Path>();
     while(a.hasNext()||b.hasNext()){
       if(a.hasNext()&&!x.add(a.next()))throw new Exception("first duplicate");
       if(b.hasNext()&&!y.add(b.next()))throw new Exception("second duplicate");
     }
     if(!x.equals(expected)||!y.equals(expected))throw new Exception("cursor");
   }
   System.out.println("DIR-CURSORS-OK");
   System.out.println("DIR-LINKS-OK");
   if(!Files.readString(Path.of("/ram/../one")).equals(Files.readString(one)))throw new Exception("mount parent");
   if(!Files.readString(Path.of("../../one")).equals(Files.readString(one)))throw new Exception("relative");
   System.out.println("CROSS-PATH-OK");
   if(!Files.readString(ram).equals("ram-test"))throw new Exception("tmpfs");
   System.out.println("MEMORY-OK");
   try(var c=SocketChannel.open(StandardProtocolFamily.UNIX)){
     c.connect(UnixDomainSocketAddress.of(agent));
     var out=java.nio.ByteBuffer.wrap(new byte[]{0,0,0,1,11});
     while(out.hasRemaining())c.write(out);
     var in=new java.io.DataInputStream(Channels.newInputStream(c));
     var reply=data(field(in));
     if(reply.read()!=12||reply.readInt()!=1)throw new Exception("identities");
     byte[] key=field(reply), msg="ASL-BuildKit-test".getBytes();
     var k=data(key);
     if(!new String(field(k)).equals("ssh-ed25519"))throw new Exception("key type");
     var raw=field(k);
     var req=new java.io.DataOutputStream(Channels.newOutputStream(c));
     req.writeInt(13+key.length+msg.length);req.writeByte(13);
     req.writeInt(key.length);req.write(key);req.writeInt(msg.length);req.write(msg);req.writeInt(0);
     var signed=data(field(in));
     if(signed.read()!=14)throw new Exception("sign");
     var sig=data(field(signed));
     if(!new String(field(sig)).equals("ssh-ed25519"))throw new Exception("signature type");
     var der=java.util.Arrays.copyOf(java.util.HexFormat.of().parseHex("302a300506032b6570032100"),44);
     System.arraycopy(raw,0,der,12,32);
     var verifier=java.security.Signature.getInstance("Ed25519");
     verifier.initVerify(java.security.KeyFactory.getInstance("Ed25519").generatePublic(new java.security.spec.X509EncodedKeySpec(der)));
     verifier.update(msg);
     if(!verifier.verify(field(sig)))throw new Exception("verification failed");
     System.out.println("SSH-SIGNED-OK");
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
DOCKER
echo "ENV QA_RECOVERY=$1" >>Mountfile
cp Mountfile Retryfile
echo 'RUN --mount=type=tmpfs,target=/ram --mount=type=secret,id=marker,required=true --mount=type=cache,id=RECOVERY,target=/resume,sharing=locked ["/usr/lib/jvm/java-21-openjdk-arm64/bin/java","MountCheck.java","abort"]' >> Retryfile
sed -i "s/RECOVERY/$1-recover/g" Retryfile
if [ "$2" = interrupt ];then
    sed -i 's/"abort"/"hold"/' Retryfile
    docker build --secret id=marker,env=NG_MARKER -f Retryfile .
    exit 1
fi
if [ "$2" = resume ];then
    sed 's/"abort"/"resume"/;s/--mount=type=secret,id=marker,required=true //' Retryfile > Hostfile
    docker build -t "$tag:mounts" -f Hostfile .
    rm -f Hostfile
fi
if docker build --secret id=marker,env=NG_MARKER -f Retryfile . >"$sock.log" 2>&1;then exit 1;fi
if ! grep -q INTERRUPT-ARMED "$sock.log" || ! grep -q 'exit code: 42' "$sock.log";then tail -20 "$sock.log";exit 1;fi
echo INTERRUPT-42
cat >>Mountfile <<'DOCKER'
RUN --mount=type=tmpfs,target=/ram --mount=type=cache,id=RECOVERY,target=/resume,sharing=locked ["/usr/lib/jvm/java-21-openjdk-arm64/bin/java","MountCheck.java","retry"]
RUN --mount=type=bind,source=MountCheck.java,target=/one --mount=type=tmpfs,target=/ram --mount=type=secret,id=marker,required=true --mount=type=ssh,required=true ["/usr/lib/jvm/java-21-openjdk-arm64/bin/java","MountCheck.java"]
RUN ["/usr/lib/jvm/java-21-openjdk-arm64/bin/java","MountCheck.java","clean"]
RUN --mount=type=bind,target=/tree --mount=type=cache,id=RECOVERY-inner,target=/tree/cache --mount=type=bind,source=MountCheck.java,target=/tree/cache/source --mount=type=tmpfs,target=/tree/cache/ram ["/usr/lib/jvm/java-21-openjdk-arm64/bin/java","MountCheck.java","nested"]
RUN --mount=type=cache,id=RECOVERY-inner,target=/tree/cache --mount=type=tmpfs,target=/ram,size=65536 ["/usr/lib/jvm/java-21-openjdk-arm64/bin/java","MountCheck.java","quota"]
RUN --mount=type=tmpfs,target=/ram ["/usr/lib/jvm/java-21-openjdk-arm64/bin/java","MountCheck.java","inode"]
USER 1011:1012
RUN --mount=type=tmpfs,target=/ram --mount=type=secret,id=marker,uid=1011 --mount=type=secret,id=marker,target=/run/secrets/group,gid=1012,mode=0040 --mount=type=secret,id=marker,target=/run/secrets/other,uid=1013 ["/usr/lib/jvm/java-21-openjdk-arm64/bin/java","MountCheck.java","user"]
USER 0:0
COPY --chmod=0644 TestPasswd /etc/passwd
COPY --chmod=0644 TestGroup /etc/group
USER qauser
RUN --mount=type=secret,id=marker,gid=2020,mode=0040 --mount=type=secret,id=marker,target=/run/secrets/other,gid=2021,mode=0040 ["/usr/lib/jvm/java-21-openjdk-arm64/bin/java","MountCheck.java","groups"]
DOCKER
echo 'qauser:x:1011:1012::/tmp:/bin/sh' >TestPasswd
printf 'primary:x:1012:\nsupplement:x:2020:qauser\nforeign:x:2021:\n' >TestGroup
sed -i "s/RECOVERY/$1-recover/g" Mountfile
policy=/run/asl-docker/tmpfs-nr-inodes
(set -C; echo 256 > "$policy")
trap 'rm -f "$policy"' ERR
docker build -t "$tag:mounts" --secret id=marker,env=NG_MARKER --ssh default="$sock" -f Mountfile .
rm -f "$policy"
trap - ERR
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
