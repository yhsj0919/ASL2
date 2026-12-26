//go:build linux && arm64

// Query the direct kernel path. No simulated network, messages or mutations.
package main

import (
	"fmt"
	"runtime"
	"syscall"
)

func main() {
	runtime.LockOSThread()
	_, _, err := syscall.RawSyscall(syscall.SYS_UNSHARE, syscall.CLONE_FS, 0, 0)
	fmt.Printf("kernel-unshare-fs errno=%d\n", err)
	for _, proto := range []int{0, 6, 12} {
		stage := "socket"
		fd, e := syscall.Socket(syscall.AF_NETLINK, syscall.SOCK_RAW|syscall.SOCK_CLOEXEC, proto)
		if e == nil {
			stage = "bind"
			e = syscall.Bind(fd, &syscall.SockaddrNetlink{Family: syscall.AF_NETLINK})
			syscall.Close(fd)
		}
		if e == nil {
			fmt.Printf("netlink %d socket and bind available\n", proto)
		} else {
			fmt.Printf("netlink %d %s errno=%d\n", proto, stage, e)
		}
	}
}
