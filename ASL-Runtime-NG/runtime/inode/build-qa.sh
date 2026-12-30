set -eu
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
cd "$work"
tar -xf /qa/ng-native.tar --strip-components=2
tar -xf /qa/ng-addon.tar
sed -i 's/\r$//' *.py *.c *.sh *.patch hook/*.c gosys/*.c
for patch in nativeguest-unix-socket-root-alias.patch nativeguest-early-readlink.patch nativeguest-spawn-shell.patch; do
    patch -p1 < "$patch"
done
python3 integrate.py
sed -i 's/-Werror /-Werror -Wno-error=unterminated-string-initialization /' build-gosys.sh
bash build-gosys.sh gosys/gosys_blob.h
# A guest interposer can hold a lock while forwarding a request to NG.
# Resolve NG's own nested helper calls locally to avoid re-entering that lock.
abi=-Wl,-z,max-page-size=16384,--version-script=glibc-arm64.map,-Bsymbolic-functions
gcc -Wno-format-truncation -std=gnu11 -shared -fPIC -O2 -fno-delete-null-pointer-checks "$abi" -o /qa/ng-hook.so ddnatv-hook.c -ldl
gcc -Wno-format-truncation -std=gnu11 -shared -fPIC -O2 -fno-delete-null-pointer-checks "$abi" -DNG_SCOPED_ABI -o /qa/ng-scoped.so ddnatv-hook.c -ldl
gcc -Wall -Wextra -Werror -O2 -pthread -o /qa/guest-namespace-test guest-namespace-test.c
