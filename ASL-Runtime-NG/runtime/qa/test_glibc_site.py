"""离线运行 python runtime/qa/test_glibc_site.py。只需 Python 3 和宿主 clang，Windows 还需 lld。

只编译生产代码中的纯匹配器。ARM64 镜像只作输入数据，不调用客体程序或修改任何映射。
其余九个 rootfs 默认读取相邻 ASL2/.stage 的镜像缓存。可用 NG_GLIBC_IMAGES 指向
独立的归档目录。显式指定目录时缺失镜像按失败处理，未指定时逐项显示跳过原因。
"""
import ctypes
import hashlib
import os
from pathlib import Path
import struct
import subprocess
import sys
import tarfile
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
ROBUST, RSEQ, CLONE3 = 1, 2, 4
# 同 LoaderMigrationTest 的三个原始层。记录 ELF 文件偏移而非运行地址。
# Debian、Fedora 的 clone3 也要匹配，不能以旧版迁移表是否改写过它为准。
CASES = (
    ("ubuntu", "d9711e48cf8a570448c902531a4a78152b15f65dbcdf76b79b0234c293a89628",
     "6a1058bb2b4ff41de40dec5bf243ed0728ed81268cb04be4cf23523fc1f60ba5",
     {0x8bf70: ROBUST, 0x8c28c: RSEQ, 0xc6e64: ROBUST, 0xf6b30: CLONE3}),
    ("debian", "9ecb652be573c707bd41b8b97f2597c2edd52a5ca421b966f5c8fc8a118ba6ed",
     "fc40e38df5df54fccfaa4fc3040dba6e299721a3d3e7b1024da8ae0ccd584170",
     {0x85fec: ROBUST, 0x862a4: RSEQ, 0xbfc88: ROBUST, 0xee3b0: CLONE3}),
    ("fedora", "ee310b582aea29892d7c2f01d91e88780f4433a73cc9f29face4eed83ffedf87",
     "390407ef8a68849aad86cc5a4feee999c13dcb417db94e090ae8dcaccc1feead",
     {0x8eba4: ROBUST, 0x8eec4: RSEQ, 0xca5a4: ROBUST, 0xf9d70: CLONE3}),
)

# 只在验收时锁定原始字节，生产匹配器不依赖这些哈希和位置。不同编译器会
# 重新调度线程注册时的指令。升级镜像时必须独立核对 syscall 和前序指令，
# 不可从匹配器生成期望结果。部分旧库没有内联 clone3，不能强求四处命中。
IMAGES = (
    ("ubuntu24", "ubuntu24.tgz",
     "6eed7e5389a9d692988c624d153b1b963a3d4a8759985b0d6db215c7514f7c4e",
     {0x85554: ROBUST, 0x857e0: RSEQ, 0xbd350: ROBUST, 0xeba64: CLONE3}),
    ("debian12", "debian12.tgz",
     "1494cb5807f310eca95510e10c5fc6d7e16a63545e8180f270180dd0cf967633",
     {0x81848: RSEQ, 0x818b0: ROBUST, 0xbbb28: ROBUST}),
    ("rockylinux", "rockylinux.rootfs",
     "b1cf072329465aa8f7591c9654f76b2a0573f10de54332e7e0d7b0fbc255eea1",
     {0x80df8: RSEQ, 0x80e38: ROBUST, 0xbb548: ROBUST}),
    ("almalinux", "almalinux.rootfs",
     "33411eb2074fdd0b2f237dd5d165fe591f99ff91bd1117ee613c4c5290f68a8c",
     {0x80df8: RSEQ, 0x80e38: ROBUST, 0xbb548: ROBUST}),
    ("suse", "suse.rootfs",
     "15be73cbde57d7f18f60f2f4becefa9cb50697261ce05a0f4577bd70ba86a171",
     {0x8ca80: ROBUST, 0x8cd8c: RSEQ, 0xc5b64: ROBUST, 0xf6c30: CLONE3}),
    ("kali", "kali.rootfs",
     "37d7442a833440614ecbd4264c16521ad238455649bbb2310668222dead9a7bc",
     {0x896f0: ROBUST, 0x89a0c: RSEQ, 0xc32c4: ROBUST, 0xf1ef0: CLONE3}),
    ("gentoo", "gt.tar.xz",
     "a126a9c3a27d281288a6c82b701f08cec9b04f1ad21552945156e7888f08b972",
     {0x85e6c: ROBUST, 0x8617c: RSEQ, 0xbc3c0: ROBUST, 0xea030: CLONE3}),
    ("void", "void.rootfs",
     "a9f9b874cfd6bac0bc3cb73ad334663f9c180a0e6333af1f89f431fd30b41d23",
     {0x854ec: ROBUST, 0x8573c: RSEQ, 0xbb828: ROBUST, 0xe8a24: CLONE3}),
    ("arch", "arch.rootfs",
     "6ab264fb4e8df9942b0fb75b48fcd5c30b2f081d8dfaa6c25d7be1d3fce5b2ab",
     {0x886dc: ROBUST, 0x889fc: RSEQ, 0xc08e0: ROBUST, 0xee730: CLONE3}),
)


def libc_from_layer(layer, distro):
    if distro in {"fedora", "suse", "gentoo", "almalinux", "rockylinux"}:
        directory = "usr/lib64"
    elif distro in {"void", "arch"}:
        directory = "usr/lib"
    else:
        directory = "usr/lib/aarch64-linux-gnu"
    with tarfile.open(fileobj=layer, mode="r|*") as tar:
        for entry in tar:
            if entry.isfile() and entry.name.removeprefix("./") == f"{directory}/libc.so.6":
                return tar.extractfile(entry).read()
    raise FileNotFoundError(f"{distro} 镜像中未找到 libc.so.6")


def original_libc(distro, digest):
    blob = "blobs/sha256/" + digest
    if distro == "ubuntu":
        with (ROOT / "archive/baseline/ubuntu-26.04-arm64" / blob).open("rb") as layer:
            return libc_from_layer(layer, distro)
    with tarfile.open(ROOT / "runtime/acceptance-images" / f"{distro}-oci.tar") as oci:
        with oci.extractfile(blob) as layer:
            return libc_from_layer(layer, distro)


def cached_libc(distro, filename):
    rootfs = os.environ.get("NG_GLIBC_IMAGES")
    path = (Path(rootfs) if rootfs else ROOT.parent / "ASL2/.stage") / filename
    if not rootfs and not path.exists():
        raise unittest.SkipTest(f"本机未缓存 {filename}")
    with path.open("rb") as layer:
        return libc_from_layer(layer, distro)


class GlibcSiteTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if sys.byteorder != "little":
            raise unittest.SkipTest("需要小端宿主")
        work = tempfile.TemporaryDirectory(prefix="ng-glibc-site-")
        cls.addClassCleanup(work.cleanup)
        text = (ROOT / "runtime/inode/glibc-start.c").read_text(encoding="utf-8")
        start = text.index("enum { NG_ROBUST")
        end = text.index("\n}", text.index("static int ng_glibc_site(", start)) + 2
        wrapper = "#include <stdint.h>\n#include <stddef.h>\n" + text[start:end] + """
#ifdef _WIN32
__declspec(dllexport)
#endif
void scan(const uint32_t *p, size_t n, unsigned traps, unsigned char *out) {
    for (size_t i = 0; i < n; i++) out[i] = ng_glibc_site(p+i, i, traps);
}
"""
        windows = os.name == "nt"
        output = Path(work.name) / ("site.dll" if windows else "site.so")
        flags = ["-fuse-ld=lld", "-nostdlib", "-Wl,/noentry"] if windows else ["-fPIC"]
        subprocess.run([os.environ.get("CC", "clang"), "-ffreestanding", "-O2", "-shared",
                        *flags, "-x", "c", "-", "-o", output], input=wrapper.encode(),
                       check=True, cwd=work.name)
        lib = ctypes.CDLL(str(output))
        if windows:
            import _ctypes
            cls.addClassCleanup(_ctypes.FreeLibrary, lib._handle)
        cls.scan = lib.scan
        cls.scan.argtypes = [ctypes.POINTER(ctypes.c_uint32), ctypes.c_size_t,
                             ctypes.c_uint, ctypes.POINTER(ctypes.c_ubyte)]
        cls.scan.restype = None

    def matches(self, data, mask=7, offset=0):
        n = len(data) // 4
        words = (ctypes.c_uint32 * n).from_buffer_copy(data)
        result = (ctypes.c_ubyte * n)()
        self.scan(words, n, mask, result)
        return {offset + i * 4: kind for i, kind in enumerate(result) if kind}

    def test_original_libc(self):
        for reader, cases in ((original_libc, CASES), (cached_libc, IMAGES)):
            for distro, source, checksum, expected in cases:
                with self.subTest(distro=distro):
                    lib = reader(distro, source)
                    self.assertEqual(hashlib.sha256(lib).hexdigest(), checksum)
                    self.assertEqual(lib[:6], b"\x7fELF\x02\x01")
                    self.assertEqual(struct.unpack_from("<H", lib, 18)[0], 183)
                    phoff, = struct.unpack_from("<Q", lib, 32)
                    size, count = struct.unpack_from("<HH", lib, 54)
                    for mask in range(8):
                        found = {}
                        for i in range(count):
                            kind, flags, offset, _, _, length = struct.unpack_from("<IIQQQQ", lib, phoff + i * size)
                            if kind == 1 and flags & 7 == 5:  # PT_LOAD, R-X
                                found.update(self.matches(lib[offset:offset + length], mask, offset))
                        self.assertEqual(found, {p: k for p, k in expected.items() if k & mask}, mask)

    def test_thread_entry(self):
        # 未下载可选镜像时，也必须覆盖每一种新增的 pthread 参数准备方式。
        # 将序列放到段首，再逐条截去开头，验证没有越界取指或不完整命中。
        for kind, prefix in (
            (ROBUST, (0xd2800c68, 0x91038000)),
            (RSEQ, (0xd28024a8,)),
            (RSEQ, (0xd28024a8, 0xf95f6404, 0x911c8080)),
            (RSEQ, (0xd28024a8, 0xf903d4df, 0x6b05003f, 0xb907b0df, 0x1a852021)),
            (RSEQ, (0xd28024a8, 0x1a842021, 0xd2800002, 0xfd0390a0, 0xf90394bf, 0xb90730bf)),
        ):
            with self.subTest(prefix=prefix):
                data = struct.pack(f"<{len(prefix) + 1}I", *prefix, 0xd4000001)
                self.assertEqual(self.matches(data, kind), {len(data) - 4: kind})
                self.assertEqual(self.matches(data, 7 ^ kind), {})
                for start in range(4, len(data), 4):
                    self.assertEqual(self.matches(data[start:]), {})

    def test_near_misses(self):
        svc = 0xd4000001
        for words in (
            (svc,),                                          # 段首无前序指令
            (0xd2800c68, 0x14000001, svc),                  # 跨分支
            (0xd28024a8, 0xd2800028, svc),                  # 覆盖 x8
            (0xd2800c68, 0xf9400001, 0x91038000, svc),      # LDR 目标寄存器不符
            (0xd28024a8, 0xb9000480, 0xaa0403e1, svc),      # MOV 目标寄存器不符
            (0xd2800c68, 0x91038001, svc),                 # ADD 修改其他参数
            (0xd28024a8, 0xd4000021),                      # 紧邻的 svc 也要核对立即数
            (0xd28024a8, 0xf95f6408, 0x911c8080, svc),     # 加载到 X8，覆盖系统调用号
            (0xd28024a8, 0xf903d4df, 0x14000001,
             0xb907b0df, 0x1a852021, svc),                 # 长序列中间有跳转
            (0xd28024a8, 0x1a842021, 0xd2800008,
             0xfd0390a0, 0xf90394bf, 0xb90730bf, svc),     # 长序列中覆盖 X8
            (0xd2803668, 0xd4000021),                       # svc #1
            (0xd2803668, 0xd503201f, svc),                  # clone3 非紧邻
        ):
            with self.subTest(words=words):
                self.assertEqual(self.matches(struct.pack(f"<{len(words)}I", *words)), {})


if __name__ == "__main__":
    unittest.main(verbosity=2)
