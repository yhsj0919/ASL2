"""Extract access units without re-encoding the single-track NG acceptance file."""
from hashlib import sha256
from pathlib import Path
from struct import pack, unpack_from
import sys

src = Path(sys.argv[1]).read_bytes()
if sha256(src).hexdigest() != '3c4bc0cb048a1d18e9127d527294cf61f841d44e907843a95d34bb7bc1d18226':
    raise ValueError('unexpected sample')
start_code = b'\0\0\0\1'
config = src.index(b'avcC') + 4
assert (src[config+4] & 3) == 3
pos = config+6
start = b''
for group in range(2):
    count = src[pos-1] & (31 if group == 0 else 255)
    for _ in range(count):
        n, = unpack_from('>H', src, pos)
        start += start_code + src[pos+2:pos+2+n]
        pos += n+2
    pos += 1
table = src.index(b'stsz') + 8
size, count = unpack_from('>II', src, table)
assert not size and count == 450 and b'ctts' not in src
sizes = unpack_from('>450I', src, table+8)
pos = src.index(b'mdat') + 4
assert pos + sum(sizes) == len(src)
with Path(sys.argv[2]).open('wb') as dest:
    for idx, size in enumerate(sizes):
        frame = bytearray(start if idx == 0 else b'')
        end = pos+size
        while pos < end:
            nal, = unpack_from('>I', src, pos)
            frame += start_code + src[pos+4:pos+4+nal]
            pos += 4+nal
        assert pos == end
        dest.write(pack('<I', len(frame)))
        dest.write(frame)
print(f'{count} H.264 Annex B access units, max input={max(sizes)}')
