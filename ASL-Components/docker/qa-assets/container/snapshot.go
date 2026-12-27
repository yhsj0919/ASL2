package main

import (
	"errors"
	"fmt"
	"os"
	"syscall"
)

func must(err error) {
	if err != nil {
		panic(err)
	}
}
func main() {
	const root = "/var/lib/asl-docker/engine/"
	src, e := os.MkdirTemp(root+"vfs/dir", "ngqa")
	must(e)
	defer os.RemoveAll(src)
	dst, e := os.MkdirTemp(root+"tmp", "buildkit-mount")
	must(e)
	defer os.Remove(dst)
	must(os.WriteFile(src+"/data", []byte("snapshot"), 0600))
	must(syscall.Mount(src, dst, "bind", syscall.MS_BIND|syscall.MS_REC|syscall.MS_RDONLY, ""))
	mounted := true
	defer func() {
		if mounted {
			must(syscall.Unmount(dst, 0))
		}
	}()
	must(syscall.Mount("", dst, "", syscall.MS_REMOUNT|syscall.MS_BIND|syscall.MS_RDONLY|syscall.MS_REC, ""))
	b, e := os.ReadFile(dst + "/data")
	must(e)
	if string(b) != "snapshot" {
		panic("read")
	}
	for _, err := range []error{os.WriteFile(dst+"/data", nil, 0600), os.Mkdir(dst+"/dir", 0700), os.Remove(dst + "/data")} {
		if !errors.Is(err, syscall.EROFS) {
			panic(fmt.Sprint(err))
		}
	}
	must(syscall.Unmount(dst, 0))
	mounted = false
	if _, e = os.Stat(dst + "/data"); !os.IsNotExist(e) {
		panic("unmount")
	}
	fmt.Println("PASS snapshot EROFS unmount")
}
