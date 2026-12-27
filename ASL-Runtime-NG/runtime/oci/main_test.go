//go:build linux && arm64

package main

import (
	"os"
	"path/filepath"
	"reflect"
	"testing"
)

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
	}
	for name, dest := range map[string]string{"bin": "/usr/bin", "cmd": "../../../../bin/entry", "loop": "loop", "outside": "/proc/self/exe"} {
		if err := os.Symlink(dest, filepath.Join(root, name)); err != nil {
			t.Fatal(err)
		}
	}
	for _, cmd := range []string{"entry", "/cmd", "/bin/entry"} {
		got, err := imageCommand(root, []string{"PATH=/bin"}, []string{cmd, "a b", "$x"})
		want := []string{"/usr/bin/sh", "/usr/bin/entry", "a b", "$x"}
		if err != nil || !reflect.DeepEqual(got, want) {
			t.Fatalf("%s: %v %v", cmd, got, err)
		}
	}
	for _, cmd := range []string{"/outside", "recursive", "/loop", "/bin/missing"} {
		if _, err := imageCommand(root, nil, []string{cmd}); err == nil {
			t.Fatal(cmd)
		}
	}
}
