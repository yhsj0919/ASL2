#!/bin/bash
# Isolated ARM64 QA only. The optional ISO must already be in this test volume.
set -eu
image=docker.io/dockurr/windows@sha256:16fd7c39a3e48bb946d29c59dc6015942e5b900a1fa5d7e5552053bfc48ee2ea
case "$1" in firmware|tiny11) ;; *) exit 64 ;; esac
timeout 130 docker run --rm --pull=never --network none -v ng-tiny11-test:/storage \
  --entrypoint /bin/bash "$image" -c '
set -eu
cd /storage
args=()
if [ "$1" = tiny11 ]; then
    echo "5c5d45799e1664d81802d1d5a85b9e50c1dcf278e1d2e7e10e3328fc8dd4615c  tiny11.iso" | sha256sum -c -
    args=(-device virtio-scsi-pci,id=scsi -drive if=none,id=media,media=cdrom,format=raw,readonly=on,file=/storage/tiny11.iso -device scsi-cd,drive=media,bootindex=1)
fi
{
    echo "{\"execute\":\"qmp_capabilities\"}"
    for i in 1 2 3 4 5 6; do
        sleep 2
        if [ "$1" = tiny11 ]; then
            echo "{\"execute\":\"send-key\",\"arguments\":{\"keys\":[{\"type\":\"qcode\",\"data\":\"spc\"}]}}"
        fi
    done
    for i in 1 2 3; do
        echo "{\"execute\":\"query-status\"}"
        echo "{\"execute\":\"screendump\",\"arguments\":{\"filename\":\"/storage/ng-$1-$i.ppm\"}}"
        if [ "$1" = firmware ]; then break; fi
        sleep 20
    done
    echo "{\"execute\":\"quit\"}"
} | qemu-system-aarch64 -machine virt,accel=tcg -cpu max -smp 2 -m 3072 \
  -bios /usr/share/qemu-efi-aarch64/QEMU_EFI.fd -nodefaults -device ramfb \
  -device qemu-xhci -device usb-kbd -display none -qmp stdio "${args[@]}"
' ng-boot "$1"
