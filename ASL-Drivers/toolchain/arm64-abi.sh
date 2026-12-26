#!/usr/bin/env bash
# Keep the system libm at runtime. On a newer build host only the target
# libm's exported symbol versions are used for linking.
asl_target_libm() {
    local dir=${ASL_ARM64_ABI_DIR:-} search="$1"
    [[ -n $dir ]] || return 0
    local lib
    lib=$(realpath -e -- "$dir/libm.so.6") || return 1
    printf '%s  %s\n' a8afb2d1f4a0c5e14c0fc82f794ec839eafe29738907aa92895410f57630bbe2 "$lib" | sha256sum --check
    mkdir -p -- "$search"
    ln -s -- "$lib" "$search/libm.so"
    export LDFLAGS="-L$search${LDFLAGS:+ $LDFLAGS}"
}

asl_check_glibc() {
    local library output
    for library in "$@"; do
        output=$(LC_ALL=C readelf --version-info --wide "$library") || return 1
        if ! awk '
            /Version needs section/ { needs=1 }
            needs && /Name: GLIBC_[0-9]/ {
                for(i=1;i<=NF;i++) if ($i ~ /^GLIBC_[0-9]/) {
                    split(substr($i,7),v,"[.]")
                    if (v[1]+0 > 2 || (v[1]+0 == 2 && v[2]+0 > 41)) {
                        print "Requires " $i > "/dev/stderr"
                        failed=1
                    }
                }
            }
            END { exit (!needs || failed) }
        ' <<< "$output"; then
            echo "$library needs an ARM64 build targeting glibc <= 2.41. Check ASL_ARM64_ABI_DIR." >&2
            return 1
        fi
    done
}
