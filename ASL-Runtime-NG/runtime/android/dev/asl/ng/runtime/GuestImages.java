package dev.asl.ng.runtime;

import android.content.Context;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.function.IntConsumer;
import java.util.zip.GZIPInputStream;
import org.apache.commons.compress.archivers.tar.*;
import org.json.JSONObject;

/** Pinned ARM64 OCI layers and distribution root filesystems. Only verified compressed layers enter the cache. */
public final class GuestImages {
    public interface Progress extends IntConsumer {
        void bytes(long current, long total, boolean cached);
        void entries(int count);
    }

    private record Layer(String hash, long bytes) {}
    private static List<Layer> layers(String distro) {
        return switch (distro) {
            case "ubuntu" -> List.of(
                new Layer("d9711e48cf8a570448c902531a4a78152b15f65dbcdf76b79b0234c293a89628",41147176),
                new Layer("cb456b7bdd306013b3e86fd981a2e63258b4fb14dc9cd4f06ffb2a87b362c2dc",388));
            case "rockylinux" -> List.of(new Layer("f48c8872862aa9859ad290129f4e91cda64b9a6293424e7a82668f90380c5748",67508270));
            case "almalinux" -> List.of(new Layer("851a544c70d2d1b2c64d507490de92ecf81fa859e1605a47c366719c7ceeaa59",70521475));
            // ROOTFS-01: 固定上游 ARM64 根归档与摘要，避免滚动更新混入未验证的 ABI。
            case "chimera" -> List.of(new Layer("a15cbcae55626748dfdcb9184b5e03d14f65a042435320dde70b7d7c890ba098",194989229));
            case "gentoo" -> List.of(new Layer("582996179eac622543c831dc5013098e92884391cae0ba57c144b35d83c29300",248503064));
            case "openwrt" -> List.of(new Layer("f8f6bba184d691365e15bf6241a3f88afe7af47fc443c6e9ee5de15e1c9d6d43",4315307));
            case "alpine" -> List.of(new Layer("a41bd753a09b7ed72d1914aefb9f61000832301f2027d58baee9489242c1d0cb",4209212));
            case "arch" -> List.of(new Layer("42a4eeaa038994ffd31fa173256ef2f0ef511358eeb41b9ea1f8626391b9b319",829367415));
            case "void" -> List.of(new Layer("01a30f17ae06d4d5b322cd579ca971bc479e02cc284ec1e5a4255bea6bac3ce6",45789416));
            case "kali" -> List.of(new Layer("fe494a51cd7e7355154b4dfdcfbed000a9804aac47b088aeef273cfc0670b10c",53379479));
            case "suse" -> List.of(new Layer("b8ddb30f78f089f6626d15ce78878d6892293deaf253bc9b88919b7094a6469e",39237907));
            case "ubuntu24" -> List.of(new Layer("db78941d81a270f80f15ffc644e865daabc6aad876ce406accb07346f1eebd5d",28967716));
            case "debian12" -> List.of(new Layer("e8aec582d9747d2837a39db4c7b4a443b1e28562159b1ad600f6237f25b83900",28154115));
            case "debian" -> List.of(new Layer("9ecb652be573c707bd41b8b97f2597c2edd52a5ca421b966f5c8fc8a118ba6ed",30284291));
            case "fedora" -> List.of(new Layer("ee310b582aea29892d7c2f01d91e88780f4433a73cc9f29face4eed83ffedf87",65486316));
            default -> throw new IllegalArgumentException("未知镜像");
        };
    }

    public static long downloadBytes(String distro) {
        return layers(distro).stream().mapToLong(Layer::bytes).sum();
    }

    private static MessageDigest sha() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    private static void check() throws InterruptedException {
        if(Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }

    private static HttpURLConnection open(String url) throws IOException {
        var connection=(HttpURLConnection)new URL(url).openConnection();
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(20000);
        connection.setRequestProperty("Accept-Encoding","identity");
        connection.setInstanceFollowRedirects(false);
        return connection;
    }

    private static String token(String distro) throws IOException {
        var auth=open("https://auth.docker.io/token?service=registry.docker.io&scope=repository:"+distro+":pull");
        try(var input=auth.getInputStream()) {
            return new JSONObject(new String(input.readNBytes(32768),java.nio.charset.StandardCharsets.UTF_8)).getString("token");
        } catch(org.json.JSONException e) { throw new IOException("镜像仓库认证失败"); }
        finally { auth.disconnect(); }
    }

    private static void fetch(String distro, Layer layer, Path target, boolean hub, IntConsumer progress)
            throws IOException, InterruptedException {
        String repo = switch (distro) {
            case "suse" -> "opensuse/tumbleweed";
            case "kali" -> "kalilinux/kali-rolling";
            case "arch", "void", "chimera", "gentoo", "openwrt" -> null;
            default -> "library/" + distro;
        };
        String url = switch (distro) {
            case "chimera" -> "https://repo.chimera-linux.org/live/20261103/chimera-linux-aarch64-ROOTFS-20261103-full.tar.gz";
            case "gentoo" -> "https://distfiles.gentoo.org/releases/arm64/autobuilds/20261227T234611Z/stage3-arm64-openrc-20261227T234611Z.tar.xz";
            case "openwrt" -> "https://downloads.openwrt.org/releases/24.10.5/targets/armsr/armv8/openwrt-24.10.5-armsr-armv8-rootfs.tar.gz";
            case "arch" -> (hub ? "https://mirrors.tuna.tsinghua.edu.cn/archlinuxarm" : "https://de3.mirror.archlinuxarm.org")
                    + "/os/ArchLinuxARM-aarch64-latest.tar.gz";
            case "void" -> (hub ? "https://repo-us.voidlinux.org" : "https://repo-default.voidlinux.org")
                    + "/live/current/void-aarch64-ROOTFS-20250202.tar.xz";
            default -> "https://"+(hub?"registry-1.docker.io":"mirror.gcr.io")+"/v2/"+repo+"/blobs/sha256:"+layer.hash;
        };
        String bearer=hub && repo!=null ? token(repo) : null;
        for(int i=0;i<6;i++) {
            check();
            var conn=open(url);
            try {
                if(i==0 && bearer!=null) conn.setRequestProperty("Authorization","Bearer "+bearer);
                int code=conn.getResponseCode();
                if(code>=300 && code<400 && conn.getHeaderField("Location")!=null) {
                    URL next=new URL(conn.getURL(),conn.getHeaderField("Location"));
                    if(!"https".equals(next.getProtocol())) throw new IOException("镜像重定向不安全");
                    url=next.toString();
                    continue;
                }
                if(code!=200) throw new IOException("HTTP "+code);
                var digest=sha();
                try(var in=conn.getInputStream();var out=Files.newOutputStream(target)) {
                    byte[] buf=new byte[131072];
                    long count=0;
                    for(int n;(n=in.read(buf))!=-1;) {
                        check();
                        count+=n;
                        if(count>layer.bytes) throw new IOException("镜像长度异常");
                        digest.update(buf,0,n);
                        out.write(buf,0,n);
                        progress.accept((int)count);
                    }
                    if(count!=layer.bytes || !HexFormat.of().formatHex(digest.digest()).equals(layer.hash))
                        throw new IOException("镜像校验失败");
                }
                return;
            } finally { conn.disconnect(); }
        }
        throw new IOException("重定向次数过多");
    }

    public static synchronized List<Path> prepare(Context context,String distro,IntConsumer progress)
            throws IOException, InterruptedException {
        var layers=layers(distro);
        long total=layers.stream().mapToLong(Layer::bytes).sum();
        Path dir=Files.createDirectories(context.getCacheDir().toPath().resolve("ng-images"));
        var paths=new ArrayList<Path>();
        long done=0;
        for(var layer:layers) {
            check();
            Path path=dir.resolve(layer.hash);
            paths.add(path);
            boolean valid=false;
            if(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) && Files.size(path)==layer.bytes) {
                var digest=sha();
                try(var in=Files.newInputStream(path)) {
                    byte[] buf=new byte[131072];
                    long count=0;
                    for(int n;(n=in.read(buf))!=-1;){
                        check();digest.update(buf,0,n);count+=n;
                        if(progress instanceof Progress ui) ui.bytes(done+count,total,true);
                    }
                }
                valid=HexFormat.of().formatHex(digest.digest()).equals(layer.hash);
            }
            if(!valid) {
                Path tmp=Files.createTempFile(dir,"layer-", ".part");
                try {
                    long base=done;
                    for(boolean hub:new boolean[]{false,true}) {
                        int[] last={-1};
                        try {
                            fetch(distro.replaceFirst("[0-9]+$", ""),layer,tmp,hub,n->{
                                if(progress instanceof Progress ui) ui.bytes(base+n,total,false);
                                int percent=(int)((base+n)*100/total);
                                if(percent!=last[0] && percent<100) {last[0]=percent;progress.accept(percent);}
                            });
                            break;
                        } catch(IOException e) {
                            check();
                            if(hub) throw new IOException("无法下载或校验 "+distro+" 镜像，请检查网络和存储后重试",e);
                        }
                    }
                    check();
                    Files.move(tmp,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                } finally { Files.deleteIfExists(tmp); }
            }
            done+=layer.bytes;
        }
        progress.accept(100);
        return paths;
    }

    // Equivalent to the previous stage-rootfs.py transform, performed only on import.
    static void ubuntuTar(List<Path> layers, OutputStream dest, IntConsumer progress) throws IOException, InterruptedException {
        try(var out=new TarArchiveOutputStream(new BufferedOutputStream(dest,131072))) {
            out.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            int count=0;
            for(Path layer:layers) {
                try(var tar=new TarArchiveInputStream(new GZIPInputStream(Files.newInputStream(layer),65536))) {
                    for(var e=tar.getNextEntry();e!=null;e=tar.getNextEntry()) {
                        check();
                        var path=Path.of(e.getName());
                        if(path.isAbsolute() || !path.normalize().equals(path) || path.getFileName().toString().startsWith(".wh."))
                            throw new IOException("不支持的镜像路径 "+path);
                        TarArchiveEntry entry=e;
                        byte[] script=null;
                        if(e.isLink() && e.getLinkName().equals("usr/bin/coreutils")) {
                            String cmd=path.getFileName().toString().replace("'","'\\''");
                            script=("#!/bin/bash\nexec /usr/bin/coreutils '"+cmd+"' \"$@\"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                            entry=new TarArchiveEntry(e.getName());
                            entry.setSize(script.length);
                        } else if(e.isLink() || (e.isSymbolicLink() && e.getLinkName().startsWith("/"))) {
                            Path target=Path.of("/").relativize(Path.of("/").resolve(e.getLinkName()).normalize());
                            Path parent=path.getParent()==null?Path.of(""):path.getParent();
                            entry=new TarArchiveEntry(e.getName(),TarConstants.LF_SYMLINK);
                            String link=parent.relativize(target).toString();
                            entry.setLinkName(link.isEmpty()?".":link);
                        } else if(!e.isFile() && !e.isDirectory() && !e.isSymbolicLink()) {
                            throw new IOException("不支持的镜像条目 "+path);
                        }
                        entry.setMode(e.getMode() & 01777);
                        entry.setModTime(e.getModTime());
                        out.putArchiveEntry(entry);
                        if(script!=null) out.write(script);
                        else if(e.isFile() && !e.isLink() && !e.isSymbolicLink()) tar.transferTo(out);
                        out.closeArchiveEntry();
                        if(progress instanceof Progress ui) ui.entries(++count);
                    }
                }
            }
        }
    }
}
