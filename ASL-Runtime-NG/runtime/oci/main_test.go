//go:build linux && arm64

package main

import (
	"io"
	"net"
	"os"
	"path/filepath"
	"reflect"
	"syscall"
	"testing"
	"time"
)

func TestConsole(t *testing.T) {
	path := "@ng-" + filepath.Base(filepath.Dir(t.TempDir()))
	l, err := net.ListenUnix("unix", &net.UnixAddr{Name: path, Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	slave, err := sendConsole(path)
	if err != nil {
		t.Fatal(err)
	}
	defer slave.Close()
	l.SetDeadline(time.Now().Add(time.Second))
	c, err := l.AcceptUnix()
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	oob := make([]byte, syscall.CmsgSpace(4))
	_, n, _, _, err := c.ReadMsgUnix(make([]byte, 128), oob)
	if err != nil {
		t.Fatal(err)
	}
	msg, err := syscall.ParseSocketControlMessage(oob[:n])
	if err != nil || len(msg) != 1 {
		t.Fatal(err, len(msg))
	}
	fds, err := syscall.ParseUnixRights(&msg[0])
	if err != nil || len(fds) != 1 {
		t.Fatal(err, len(fds))
	}
	m := os.NewFile(uintptr(fds[0]), "master")
	defer m.Close()
	if _, err = m.WriteString("ng\n"); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 3)
	if _, err = io.ReadFull(slave, buf); err != nil || string(buf) != "ng\n" {
		t.Fatal(err, string(buf))
	}
	if _, err = slave.WriteString("ok\n"); err != nil {
		t.Fatal(err)
	}
	buf = make([]byte, 8)
	if _, err = io.ReadFull(m, buf); err != nil || string(buf) != "ng\r\nok\r\n" {
		t.Fatal(err, string(buf))
	}
}

func TestImageCommand(t *testing.T) {
	root := t.TempDir()
	bin := filepath.Join(root, "usr/bin")
	if err := os.MkdirAll(bin, 0755); err != nil {
		t.Fatal(err)
	}
	for name, data := range map[string]string{"sh": "ELF", "entry": "#!/usr/bin/env sh\n", "recursive": "#!/bin/recursive\n"} {
		if err := os.WriteFile(filepath.Join(bin, name), []byte(data), 0755); err != nil {
			t.Fatal(err)
		}
		// QA sessions may inherit umask 0077. The fixture requires a
		// world-executable file, regardless of the harness umask.
		if err := os.Chmod(filepath.Join(bin, name), 0755); err != nil {
			t.Fatal(err)
		}
		if st, err := os.Lstat(filepath.Join(bin, name)); err != nil || st.Mode().Perm() != 0755 {
			t.Fatalf("unexpected fixture %s: %v %v", name, st, err)
		}
	}
	for name, dest := range map[string]string{"bin": "/usr/bin", "cmd": "../../../../bin/entry", "loop": "loop", "outside": "/proc/self/exe"} {
		if err := os.Symlink(dest, filepath.Join(root, name)); err != nil {
			t.Fatal(err)
		}
	}
	for _, tc := range []struct{ cwd, path, name string }{
		{"/usr", "bin", "sh"}, {"/usr/bin", ":/missing", "sh"}, {"/usr", "", "./bin/sh"},
	} {
		got, err := imageCommand(root, tc.cwd, []string{"PATH=" + tc.path}, []string{tc.name})
		if err != nil || got[0] != "/usr/bin/sh" {
			t.Fatalf("%v: %v %v", tc, got, err)
		}
	}
	for _, cmd := range []string{"entry", "/cmd", "/bin/entry"} {
		got, err := imageCommand(root, "/", []string{"PATH=/bin"}, []string{cmd, "a b", "$x"})
		want := []string{"/usr/bin/sh", "/usr/bin/entry", "a b", "$x"}
		if err != nil || !reflect.DeepEqual(got, want) {
			t.Fatalf("%s: %v %v", cmd, got, err)
		}
	}
	for _, cmd := range []string{"/outside", "recursive", "/loop", "/bin/missing"} {
		if _, err := imageCommand(root, "/", nil, []string{cmd}); err == nil {
			t.Fatal(cmd)
		}
	}
}

func TestDatagramAffinity(t *testing.T) {
	listen := func() net.PacketConn {
		c, err := net.ListenPacket("udp4", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { c.Close() })
		c.SetDeadline(time.Now().Add(3 * time.Second))
		return c
	}
	backend, front := listen(), listen()
	go relayUDP(front, backend.LocalAddr().String())
	clients := []net.PacketConn{listen(), listen()}
	buf := make([]byte, 128)
	peers := map[byte]net.Addr{}
	for i, c := range clients {
		if _, err := c.WriteTo([]byte{byte(i)}, front.LocalAddr()); err != nil {
			t.Fatal(err)
		}
		n, a, err := backend.ReadFrom(buf)
		if err != nil || n != 1 || buf[0] != byte(i) {
			t.Fatalf("request %d: %d %v", i, n, err)
		}
		peers[byte(i)] = a
	}
	if peers[0].String() == peers[1].String() {
		t.Fatal("shared upstream peer")
	}
	for _, id := range []byte{1, 0} {
		if _, err := backend.WriteTo([]byte{id, 0, id}, peers[id]); err != nil {
			t.Fatal(err)
		}
	}
	for i, c := range clients {
		n, src, err := c.ReadFrom(buf)
		if err != nil || n != 3 || buf[0] != byte(i) || buf[2] != byte(i) || src.String() != front.LocalAddr().String() {
			t.Fatalf("reply %d: %d %v", i, n, err)
		}
	}
}
