//go:build linux

// Run only inside the independent QA package's cache directory.
//
package main

import (
	"fmt"
	"os"
	"syscall"
)

func main() {
	dir, err := os.MkdirTemp(".", "ng-overlay-")
	if err != nil {
		panic(err)
	}
	defer os.Remove(dir)
	for _, sub := range []string{"lower", "upper", "work", "merged"} {
		path := dir + "/" + sub
		if err = os.Mkdir(path, 0700); err != nil {
			panic(err)
		}
		defer os.Remove(path)
	}
	if err = syscall.Mount("overlay", dir+"/merged", "overlay", syscall.MS_NOSUID|syscall.MS_NODEV, "lowerdir="+dir+"/lower,upperdir="+dir+"/upper,workdir="+dir+"/work"); err != nil {
		fmt.Println("overlay mount:", err)
		return
	}
	if err = syscall.Unmount(dir+"/merged", 0); err != nil {
		panic(err)
	}
	fmt.Println("overlay mount and unmount OK")
}
