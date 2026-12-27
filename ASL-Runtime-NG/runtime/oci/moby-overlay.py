"""Generate a Go build overlay for Docker 29.9.3 VFS. Never edit vendor files."""
import json
import sys
from pathlib import Path

root, out = (Path(v).resolve() for v in sys.argv[1:])
out.mkdir(parents=True, exist_ok=True)
overlay = {}

def adapt(file, edits, extra=""):
    src = root / file
    body = src.read_text(encoding="utf8")
    for old, new in edits:
        if body.count(old) != 1:
            raise ValueError(f"unexpected Moby source in {file}: {old}")
        body = body.replace(old, new)
    dst = out / src.name
    dst.write_text(body + extra, encoding="utf8")
    overlay[str(src)] = str(dst)

archive = "vendor/github.com/moby/go-archive/"
adapt(archive+"archive.go", [
    ('"archive/tar"', '"archive/tar"\n\t"sort"\n\t"golang.org/x/sys/unix"'),
    ('capability, _ := lgetxattr(filePath', '''if hdr.Typeflag == tar.TypeReg || hdr.Typeflag == tar.TypeDir {
        if err := NGAttributes(filePath, func(key string, data []byte) error {
            if hdr.PAXRecords == nil { hdr.PAXRecords = make(map[string]string) }
            hdr.PAXRecords[paxSchilyXattr+key] = string(data)
            return nil
        }); err != nil { return err }
    }
    capability, _ := lgetxattr(filePath''')], r'''
// NGAttributes enumerates only portable guest attributes in stable order.
func NGAttributes(path string, visit func(string, []byte) error) error {
    var small [256]byte
    buf := small[:]
    n, err := unix.Llistxattr(path, buf)
    if err == unix.ERANGE {
        buf = make([]byte,65536)
        n,err = unix.Llistxattr(path,buf)
    }
    if err == unix.ENOTSUP || err == unix.ENODATA { return nil }
    if err != nil { return &os.PathError{Op:"llistxattr",Path:path,Err:err} }
    if n == 0 { return nil }
    names := strings.Split(string(buf[:n]),"\x00")
    sort.Strings(names)
    for _, key := range names {
        if !strings.HasPrefix(key,"user.") && key!="system.posix_acl_access" && key!="system.posix_acl_default" {continue}
        data,err:=lgetxattr(path,key)
        if err!=nil{return err}
        if data!=nil {
            if err=visit(key,data);err!=nil{return err}
        }
    }
    return nil
}
''')
adapt(archive+"changes_linux.go", [
    ('parent.children[info.name] = info', '''if fi.IsDir() || fi.Mode().IsRegular() {
        if err := NGAttributes(cpath, func(key string, data []byte) error {
            info.capability = append(info.capability, fmt.Sprintf("%d:%s%d:",len(key),key,len(data))...)
            info.capability = append(info.capability,data...)
            return nil
        });err!=nil{return err}
    }
    parent.children[info.name] = info''')])
adapt("daemon/graphdriver/copy/copy.go", [
    ('"container/list"', '"container/list"\n\t"github.com/moby/go-archive"'),
    ('if copyOpaqueXattrs {', '''if f.IsDir() || f.Mode().IsRegular() {
            if err := archive.NGAttributes(srcPath, func(key string, data []byte) error {
                return unix.Lsetxattr(dstPath,key,data,0)
            });err!=nil{return err}
        }
        if copyOpaqueXattrs {''')])
(out/"overlay.json").write_text(json.dumps({"Replace":overlay}),encoding="utf8")
