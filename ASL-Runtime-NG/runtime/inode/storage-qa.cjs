// Run from runtime/inode with node storage-qa.cjs apply or revert, only for acceptance builds.
const fs=require('fs');
const j='../android/dev/asl/ng/runtime/';
const files=[j+'LinuxSpace.java',j+'UbuntuBackupArchive.java','../../../ASL2/app/src/main/java/dev/asl/ng/TerminalComparisonActivity.java'];
const tmp='../../../ASL2/.stage/storage-qa/';
if(process.argv[2]==='revert'){
    files.forEach((p,i)=>{if(fs.existsSync(tmp+i)) {fs.copyFileSync(tmp+i,p); fs.unlinkSync(tmp+i)}});
    process.exit();
}
if(process.argv[2]!=='apply') throw Error("apply or revert");
fs.mkdirSync(tmp,{recursive:true});
function edit(i,changes) {
    const file=files[i];
    let s=fs.readFileSync(file,'utf8');
    for(const [a,b] of changes) {
        if(s.split(a).length!==2) throw Error(a);
        s=s.replace(a,b);
    }
    fs.copyFileSync(file,tmp+i,fs.constants.COPYFILE_EXCL);
    fs.writeFileSync(file,s);
}
edit(0,[
['    public void backup(int number)',`    public static String qaPoint="";
    public static void low(String point) throws IOException {
        if(point.equals(qaPoint)) throw new IOException(point,new android.system.ErrnoException(
            "write",android.system.OsConstants.ENOSPC));
    }
    public void backup(int number)`],
['InodeBackup.save(root.toPath(), pending);','InodeBackup.save(root.toPath(), pending); low("index");'],

['                        tar(root, "-czf", output, ".");',`                            if (qaPoint.equals("tar")) {
                                Files.write(Path.of(output),new byte[65536]);
                                low("tar");
                            }
                        tar(root, "-czf", output, ".");`],
['Files.move(pending, parent.resolve','low("publish-backup"); Files.move(pending, parent.resolve'],
['Files.copy(archive, output);',`if(qaPoint.equals("export")) {
                    try(var in=Files.newInputStream(archive)) { output.write(in.readNBytes(65536)); }
                    low("export");
                }
                Files.copy(archive, output);`],
['InodeBackup.restore(staging);','low("attributes"); if (legacyLabel == null) InodeBackup.restore(staging);'],
['Files.move(staging, space.root.toPath()', 'low("publish-space"); Files.move(staging, space.root.toPath()']
]);
edit(1,[['if (Files.copy(tar, path)',`if(entry.getSize()>65536 && LinuxSpace.qaPoint.equals("extract")) {
                        Files.write(path,tar.readNBytes(65536));
                        LinuxSpace.low("extract");
                    }
                    if (Files.copy(tar, path)`]]);
edit(2,[['        space.backup(number);',`        var root=getFilesDir().toPath();
        java.util.function.Supplier<java.util.Set<String>> spaces=()->new java.util.TreeSet<>(
            java.util.Arrays.asList(getFilesDir().list((f,n)->n.startsWith("ubuntu-root-")||n.startsWith(".restoring-"))));
        var initial=spaces.get();
        for(String point:new String[]{"index","tar","publish-backup"}) {
            LinuxSpace.qaPoint=point;
            try { space.backup(number); throw new IllegalStateException(point); }
            catch(java.io.IOException e) { if(!point.equals(e.getMessage()))throw e; }
            if(!before.equals(LinuxSpace.backups(this)) ||
                    java.nio.file.Files.exists(root.resolve("ubuntu-root-"+number+"/.ng-object-attributes-v1")) ||
                    root.resolve("ubuntu-backups").toFile().list((f,n)->n.startsWith(".pending-")).length!=0)
                throw new IllegalStateException("debris "+point);
            Log.i("NGTiming","ENOSPC PASS "+point);
        }
        LinuxSpace.qaPoint="";
        space.backup(number);`],
['            LinuxSpace.exportBackup(this, backup, uri);',`            LinuxSpace.qaPoint="export";
            try { LinuxSpace.exportBackup(this,backup,uri); throw new IllegalStateException("export"); }
            catch(java.io.IOException e) { if(!"export".equals(e.getMessage())) throw e; }
            LinuxSpace.qaPoint="";
            Log.i("NGTiming","ENOSPC PASS export pending, retry");
            LinuxSpace.exportBackup(this, backup, uri);`],
['        Log.i("NGTiming", "Restored space "',`        for(String point:new String[]{"extract","attributes","publish-space"}) {
            LinuxSpace.qaPoint=point;
            try { LinuxSpace.restoreDocument(this,uri); throw new IllegalStateException(point); }
            catch(java.io.IOException e) { if(!point.equals(e.getMessage()))throw e; }
            if(!initial.equals(spaces.get()))throw new IllegalStateException("debris "+point);
            Log.i("NGTiming","ENOSPC PASS "+point);
        }
        LinuxSpace.qaPoint="";
        Log.i("NGTiming", "Restored space "`]]);
