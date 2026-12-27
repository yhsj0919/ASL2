package main

import (
	"bytes"
	"crypto/ed25519"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"runtime"
	"strings"
	"syscall"
	"time"
	"unsafe"
)

func must(err error) {
	if err != nil {
		panic(err)
	}
}

// Ephemeral QA key. Sign only the fixed, non-authentication test message.
func field(data []byte) []byte {
	return append(binary.BigEndian.AppendUint32(nil, uint32(len(data))), data...)
}
func main() {
	if len(os.Args) == 3 && os.Args[1] == "agent" {
		pub, key, err := ed25519.GenerateKey(nil)
		must(err)
		alg := field([]byte("ssh-ed25519"))
		blob := append(alg, field(pub)...)
		message := []byte("ASL-BuildKit-test")
		request := append(append(field(blob), field(message)...), 0, 0, 0, 0)
		l, e := net.Listen("unix", os.Args[2])
		must(e)
		defer l.Close()
		for {
			c, e := l.Accept()
			must(e)
			go func(c net.Conn) {
				defer c.Close()
				var header [4]byte
				for {
					if _, err := io.ReadFull(c, header[:]); err != nil {
						return
					}
					n := binary.BigEndian.Uint32(header[:])
					if n == 0 || n > 4096 {
						return
					}
					packet := make([]byte, n)
					if _, err := io.ReadFull(c, packet); err != nil {
						return
					}
					answer := []byte{5}
					if packet[0] == 11 && n == 1 {
						answer = append(append([]byte{12, 0, 0, 0, 1}, field(blob)...), field(nil)...)
					} else if packet[0] == 13 && bytes.Equal(packet[1:], request) {
						answer = append([]byte{14}, field(append(alg, field(ed25519.Sign(key, message))...))...)
					}
					if _, err := c.Write(field(answer)); err != nil {
						return
					}
				}
			}(c)
		}
	}
	const root = "/var/lib/asl-docker/engine/"
	if len(os.Args) == 3 && os.Args[1] == "native" {
		src := os.Args[2]
		id, ok := strings.CutPrefix(src, "/var/lib/asl-docker/ctr/io.containerd.snapshotter.v1.native/snapshots/")
		if !ok || id == "" || strings.Trim(id, "0123456789") != "" {
			panic("snapshot path")
		}
		dst, e := os.MkdirTemp(root+"tmp", "buildkit-mount")
		must(e)
		defer os.Remove(dst)
		must(syscall.Mount(src, dst, "bind", syscall.MS_BIND|syscall.MS_REC|syscall.MS_RDONLY, ""))
		data, e := os.ReadFile(dst + "/qa-check")
		must(e)
		if string(data) != "native" {
			panic("native read")
		}
		if !errors.Is(os.WriteFile(dst+"/qa-check", nil, 0600), syscall.EROFS) {
			panic("native writable")
		}
		must(syscall.Unmount(dst, 0))
		if _, err := os.Stat(dst + "/qa-check"); !os.IsNotExist(err) {
			panic("native unmount")
		}
		fmt.Println("PASS native snapshot EROFS unmount")
		return
	}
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
	interruptActivation(src)
}

// Exercise a restarted seccomp notification during view construction.
// No exec, socket or published port is required. The private tree exits here.
func interruptActivation(root string) {
	runtime.LockOSThread()
	var plan strings.Builder
	plan.WriteString("NG2\nW\n")
	for i := 0; i < 500; i++ {
		fmt.Fprintf(&plan, "B 2130706433 %d %d\n", 2000+i, 3000+i)
	}
	path, _ := syscall.BytePtrFromString(root)
	data, _ := syscall.BytePtrFromString(plan.String())
	pid, tid := os.Getpid(), syscall.Gettid()
	ready := make(chan struct{})
	done := make(chan error, 1)
	go func() {
		runtime.LockOSThread()
		close(ready)
		for i := 0; i < 20; i++ {
			until := time.Now().Add(100 * time.Microsecond)
			for time.Now().Before(until) {
			}
			if e := syscall.Tgkill(pid, tid, syscall.SIGURG); e != nil {
				done <- e
				return
			}
		}
		done <- nil
	}()
	<-ready
	_, _, e := syscall.RawSyscall6(syscall.SYS_PRCTL, 0x4e474556, uintptr(unsafe.Pointer(path)), 1000, 1000, 1<<34, uintptr(unsafe.Pointer(data)))
	runtime.KeepAlive(path)
	runtime.KeepAlive(data)
	must(<-done)
	if e != 0 {
		panic("interrupted activation: " + e.Error())
	}
	fmt.Println("PASS activation SIGURG")
}
