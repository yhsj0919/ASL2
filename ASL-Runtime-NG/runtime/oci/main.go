//go:build linux && arm64

// Command ng-oci is NG's opt-in Docker runtime for trusted,
// Linux/arm64 jobs on a local NG space.
package main

import (
	"crypto/sha256"
	"debug/elf"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
	"unsafe"
)

type options struct {
	cmd, id, root, bundle, pidfile, log, console string
	args                                         []string
}

func parse(args []string) (o options) {
	o.bundle, _ = os.Getwd()
	for i := 0; i < len(args); i++ {
		arg, value, eq := strings.Cut(args[i], "=")
		switch arg {
		case "--root", "--log", "--log-format", "--bundle", "-b", "--pid-file", "--console-socket", "--preserve-fds", "--criu":
			if !eq && i+1 < len(args) {
				i++
				value = args[i]
			}
			switch arg {
			case "--root":
				o.root = value
			case "--log":
				o.log = value
			case "--bundle", "-b":
				o.bundle = value
			case "--pid-file":
				o.pidfile = value
			case "--console-socket":
				o.console = value
			}
		default:
			if strings.HasPrefix(arg, "-") {
				continue
			}
			if o.cmd == "" {
				o.cmd = arg
			} else if o.id == "" {
				o.id = arg
			} else {
				o.args = append(o.args, arg)
			}
		}
	}
	return
}

type process struct {
	User struct {
		UID, GID       uint32
		Umask          *uint32
		AdditionalGids []uint32
	}
	Args, Env                 []string
	Terminal, NoNewPrivileges bool
	Cwd                       string
	Capabilities              map[string][]string
}
type config struct {
	Annotations map[string]string
	Root        struct {
		Path     string
		Readonly bool
	}
	Process process
	Mounts  []struct {
		Source, Destination, Type string
		Options                   []string
	}
	Hooks map[string]json.RawMessage
	Linux struct {
		CgroupsPath string
		Resources   map[string]json.RawMessage
		Namespaces  []struct{ Type, Path string }
	}
}
type publication struct{ Proto, Address, Target, Key string }

// Reserve host endpoints synchronously. The relay owns only these sockets,
// never the container's PTY, activation pipe or standard streams.
func (j *job) publish(self string) error {
	if len(j.Publish) == 0 && len(j.Live) == 0 {
		return nil
	}
	null, err := os.OpenFile("/dev/null", os.O_RDWR, 0)
	if err != nil {
		return err
	}
	defer null.Close()
	files := []*os.File{null, null, null}
	for i, p := range j.Publish {
		family := "4"
		if strings.HasPrefix(p.Address, "[") {
			family = "6"
		}
		var file *os.File
		if p.Proto == "tcp" {
			l, e := net.Listen("tcp"+family, p.Address)
			if e != nil {
				return e
			}
			file, err = l.(*net.TCPListener).File()
			j.Publish[i].Address = l.Addr().String()
			l.Close()
		} else {
			l, e := net.ListenPacket("udp"+family, p.Address)
			if e != nil {
				return e
			}
			file, err = l.(*net.UDPConn).File()
			j.Publish[i].Address = l.LocalAddr().String()
			l.Close()
		}
		if err != nil {
			return err
		}
		defer file.Close()
		files = append(files, file)
	}
	if j.Managed {
		c, e := net.DialTimeout("unix", "/run/asl-docker/net-control.sock", 3*time.Second)
		if e != nil {
			return e
		}
		defer c.Close()
		c.SetDeadline(time.Now().Add(5 * time.Second))
		rec := map[string]any{"ID": j.ID, "Name": j.BridgeName, "Backend": j.BridgeIP, "Ports": j.Ports, "Groups": j.Groups, "Requested": j.Requested}
		if e = json.NewEncoder(c).Encode(rec); e != nil {
			return e
		}
		var response string
		if e = json.NewDecoder(c).Decode(&response); e != nil {
			return e
		}
		if response != "" {
			return errors.New(response)
		}
		f, e := c.(*net.UnixConn).File()
		if e != nil {
			return e
		}
		defer f.Close()
		files = append(files, f)
	}
	for i, p := range j.Publish {
		if !strings.HasPrefix(p.Address, "[") {
			continue
		}
		view := fmt.Sprintf("/var/lib/asl-docker/engine/ng-live/%x/routes", sha256.Sum256([]byte("view-"+j.ID)))
		routes, e := os.ReadFile(view)
		if e != nil {
			return e
		}
		found := false
		for _, line := range strings.Split(string(routes), "\n") {
			var guest, port uint16
			if _, e := fmt.Sscanf(line, "W %d %d", &guest, &port); e == nil && strings.HasPrefix(p.Key, fmt.Sprintf("%d/", guest)) && port >= 1024 {
				j.Publish[i].Target = fmt.Sprintf("[::1]:%d", port)
				found = true
				break
			}
		}
		if !found {
			return errors.New("IPv6 publication requires an IPv6 network")
		}
	}
	data, err := json.Marshal(j)
	if err != nil {
		return err
	}
	if err = write(filepath.Join(j.Dir, "relay.json"), data); err != nil {
		return err
	}
	proc, err := os.StartProcess(self, []string{self, "__publish", j.Dir}, &os.ProcAttr{Files: files, Env: []string{"GOMAXPROCS=1"}, Sys: &syscall.SysProcAttr{Setsid: true}})
	if err != nil {
		return err
	}
	defer proc.Release()
	return write(filepath.Join(j.Dir, "relay.pid"), []byte(fmt.Sprintf("%d %s", proc.Pid, born(proc.Pid))))
}

func relayTCP(l net.Listener, target string) {
	slots := make(chan struct{}, 128)
	for {
		c, e := l.Accept()
		if e != nil {
			return
		}
		select {
		case slots <- struct{}{}:
		default:
			c.Close()
			continue
		}
		go func() {
			defer func() { c.Close(); <-slots }()
			b, e := net.DialTimeout("tcp", target, 3*time.Second)
			if e != nil {
				return
			}
			defer b.Close()
			done := make(chan struct{})
			go func() { io.Copy(b, c); b.(*net.TCPConn).CloseWrite(); close(done) }()
			io.Copy(c, b)
			c.(*net.TCPConn).CloseWrite()
			<-done
		}()
	}
}

// One connected backend per remote endpoint preserves datagram boundaries
// and reply affinity. Expire idle peers and bound socket/memory use.
func relayUDP(l net.PacketConn, target string) {
	var mu sync.Mutex
	peers := map[string]net.Conn{}
	buf := make([]byte, 65535)
	// A wildcard IPv6 socket can have multiple local unicast addresses.
	// Preserve the destination and interface for connected UDP clients.
	udp, ok := l.(*net.UDPConn)
	var oob []byte
	if ok && strings.HasPrefix(l.LocalAddr().String(), "[::]:") {
		raw, e := udp.SyscallConn()
		if e != nil {
			return
		}
		var err error
		if raw.Control(func(fd uintptr) {
			err = syscall.SetsockoptInt(int(fd), syscall.IPPROTO_IPV6, syscall.IPV6_RECVPKTINFO, 1)
		}) != nil || err != nil {
			return
		}
		oob = make([]byte, syscall.CmsgSpace(syscall.SizeofInet6Pktinfo))
	}
	for {
		var n int
		var from net.Addr
		var e error
		var packet []byte
		if oob != nil {
			var count, flags int
			n, count, flags, from, e = udp.ReadMsgUDP(buf, oob)
			if e != nil {
				return
			}
			if flags&syscall.MSG_CTRUNC != 0 {
				continue
			}
			messages, err := syscall.ParseSocketControlMessage(oob[:count])
			if err != nil || len(messages) != 1 || messages[0].Header.Level != syscall.IPPROTO_IPV6 || messages[0].Header.Type != syscall.IPV6_PKTINFO {
				continue
			}
			packet = append([]byte(nil), oob[:count]...)
		} else {
			n, from, e = l.ReadFrom(buf)
		}
		if e != nil {
			return
		}
		key := from.String() + string(packet)
		mu.Lock()
		c := peers[key]
		if c == nil && len(peers) < 128 {
			c, e = net.Dial("udp", target)
			if e == nil {
				peers[key] = c
				go func() {
					defer func() { mu.Lock(); delete(peers, key); mu.Unlock(); c.Close() }()
					reply := make([]byte, 65535)
					for {
						m, err := c.Read(reply)
						if err != nil {
							return
						}
						if packet != nil {
							udp.WriteMsgUDP(reply[:m], packet, from.(*net.UDPAddr))
						} else {
							l.WriteTo(reply[:m], from)
						}
					}
				}()
			}
		}
		if c != nil {
			c.SetReadDeadline(time.Now().Add(30 * time.Second))
			c.Write(buf[:n])
		}
		mu.Unlock()
	}
}

func publishJob(dir string) error {
	var j job
	if e := load(filepath.Join(dir, "relay.json"), &j); e != nil {
		return e
	}
	if j.Managed {
		lease := os.NewFile(uintptr(len(j.Publish)+3), "network-lease")
		defer lease.Close()
	}
	for i, p := range j.Publish {
		f := os.NewFile(uintptr(i+3), "published")
		if p.Proto == "tcp" {
			l, e := net.FileListener(f)
			f.Close()
			if e != nil {
				return e
			}
			go relayTCP(l, p.Target)
		} else {
			l, e := net.FilePacketConn(f)
			f.Close()
			if e != nil {
				return e
			}
			go relayUDP(l, p.Target)
		}
	}
	if len(j.Live) > 0 {
		for j.alive() {
			if _, e := os.Stat(filepath.Join(dir, "started")); e == nil {
				break
			}
			time.Sleep(10 * time.Millisecond)
		}
		if !j.alive() {
			return nil
		}
		for path, names := range j.Live {
			if j.Managed {
				break
			}
			var records strings.Builder
			for _, name := range names {
				if len(j.Ports) == 0 {
					fmt.Fprintf(&records, "%d 0 0 %s\n", j.BridgeIP, name)
				}
				for g, h := range j.Ports {
					fmt.Fprintf(&records, "%d %d %d %s\n", j.BridgeIP, g, h, name)
				}
			}
			if err := atomicRecord(path, []byte(records.String())); err != nil {
				return err
			}
			defer os.Remove(path)
		}
		data, _ := json.Marshal(j.Publish)
		if err := atomicRecord(portFile(j.ID), data); err != nil {
			return err
		}
		defer os.Remove(portFile(j.ID))
	}
	for j.alive() {
		time.Sleep(15 * time.Millisecond)
	}
	return nil
}

func portFile(id string) string { return filepath.Join("/run/asl-docker", "ports-"+id) }
func atomicRecord(path string, data []byte) error {
	f, e := os.CreateTemp(filepath.Dir(path), ".ng-")
	if e != nil {
		return e
	}
	defer os.Remove(f.Name())
	_, e = f.Write(data)
	ce := f.Close()
	if e != nil {
		return e
	}
	if ce != nil {
		return ce
	}
	return os.Rename(f.Name(), path)
}

type job struct {
	Managed                      bool
	Groups                       map[string][]string
	Requested                    map[string]string
	Live                         map[string][]string
	Publish                      []publication
	BridgeName                   string
	BridgeIP                     uint32
	Ports                        map[uint16]uint16
	Network                      uint64
	Plan                         string
	Writable                     bool
	Port                         uint16
	Dir, Bundle, ID, Root, Entry string
	Process                      process
	PID                          int
	Born                         string
}

func (o options) path() string { return filepath.Join(o.root, "ng-tasks", o.id) }
func load(path string, value any) error {
	f, err := os.Open(path)
	if err != nil {
		return err
	}
	defer f.Close()
	d := json.NewDecoder(io.LimitReader(f, 1<<20))
	if err = d.Decode(value); err != nil {
		return err
	}
	if d.Decode(new(any)) != io.EOF {
		return errors.New("trailing JSON")
	}
	return nil
}
func write(path string, b []byte) error {
	f, err := os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	_, err = f.Write(b)
	if e := f.Close(); err == nil {
		err = e
	}
	return err
}

// Resolve image symlinks relative to the image, including absolute targets.
// The container root is private and read-only before starting the first task.
func imagePath(root, path string) (string, error) {
	if !filepath.IsAbs(path) {
		return "", syscall.EINVAL
	}
	rest := strings.Split(path, "/")
	base := "/"
	links := 0
	for len(rest) > 0 {
		part := rest[0]
		rest = rest[1:]
		if part == "" || part == "." {
			continue
		}
		if part == ".." {
			base = filepath.Dir(base)
			continue
		}
		next := filepath.Join(base, part)
		file := filepath.Join(root, next)
		st, err := os.Lstat(file)
		if err != nil {
			return "", err
		}
		if st.Mode()&os.ModeSymlink != 0 {
			links++
			if links > 40 {
				return "", syscall.ELOOP
			}
			target, err := os.Readlink(file)
			if err != nil {
				return "", err
			}
			if filepath.IsAbs(target) {
				base = "/"
			}
			rest = append(strings.Split(target, "/"), rest...)
			continue
		}
		if len(rest) > 0 && !st.IsDir() {
			return "", syscall.ENOTDIR
		}
		base = next
	}
	return base, nil
}

func imageCommand(root, cwd string, env, args []string) ([]string, error) {
	path := "/usr/local/bin:/usr/bin:/bin"
	for _, v := range env {
		if strings.HasPrefix(v, "PATH=") {
			path = v[5:]
		}
	}
	for depth := 0; depth < 5; depth++ {
		name := args[0]
		var choices []string
		// Preserve .. until imagePath expands intermediate guest links.
		if strings.Contains(name, "/") {
			if !filepath.IsAbs(name) {
				name = cwd + "/" + name
			}
			choices = []string{name}
		} else {
			for _, dir := range strings.Split(path, ":") {
				if !filepath.IsAbs(dir) {
					dir = cwd + "/" + dir
				}
				choices = append(choices, dir+"/"+name)
			}
		}
		var file string
		for _, candidate := range choices {
			resolved, err := imagePath(root, candidate)
			if err != nil {
				continue
			}
			st, err := os.Lstat(filepath.Join(root, resolved))
			if err == nil && st.Mode().IsRegular() && st.Mode().Perm()&1 != 0 && st.Mode()&(os.ModeSetuid|os.ModeSetgid) == 0 {
				file = resolved
				break
			}
		}
		if file == "" {
			return nil, fmt.Errorf("executable %q not found in image", name)
		}
		f, err := os.Open(filepath.Join(root, file))
		if err != nil {
			return nil, err
		}
		var buf [256]byte
		n, err := f.Read(buf[:])
		f.Close()
		if err != nil {
			return nil, err
		}
		args[0] = file
		if !strings.HasPrefix(string(buf[:n]), "#!") {
			return args, nil
		}
		line, _, ok := strings.Cut(string(buf[2:n]), "\n")
		if !ok {
			return nil, syscall.ENOEXEC
		}
		fields := strings.Fields(line)
		if len(fields) == 0 || !filepath.IsAbs(fields[0]) {
			return nil, syscall.ENOEXEC
		}
		if fields[0] == "/usr/bin/env" && len(fields) == 2 && !strings.HasPrefix(fields[1], "-") {
			fields = fields[1:]
		}
		if len(fields) > 2 {
			fields = []string{fields[0], strings.TrimSpace(strings.TrimPrefix(strings.TrimSpace(line), fields[0]))}
		}
		args = append(fields, args...)
	}
	return nil, syscall.ELOOP
}

// Only a local BuildKit executor bundle may enter the synchronous run path.
const nativeSnapshots = "/var/lib/asl-docker/ctr/io.containerd.snapshotter.v1.native/snapshots/"

func nativeLayer(path string) bool {
	id, ok := strings.CutPrefix(path, nativeSnapshots)
	if !ok || id == "" || strings.Trim(id, "0123456789") != "" {
		return false
	}
	_, err := strconv.ParseUint(id, 10, 64)
	return err == nil
}
func engineFor(root string) string {
	if nativeLayer(root) {
		return "/var/lib/asl-docker/engine"
	}
	path, _, _ := strings.Cut(root, "/vfs/dir/")
	return path
}

var buildDir = "/var/lib/asl-docker/engine/buildkit/executor/"

func (o options) buildStep() bool {
	return len(o.id) > 0 && strings.Trim(o.id, "abcdefghijklmnopqrstuvwxyz0123456789") == "" && o.cmd == "run" && o.bundle == buildDir+o.id
}

// A crash can leave an empty executor root and a config containing build
// environment values. Only reclaim a journalled, unchanged NG executor.
var stepJournal = "/run/asl-docker/build-steps"

func syncBuildPath(p string) error {
	f, err := os.Open(p)
	if err != nil {
		return err
	}
	defer f.Close()
	return f.Sync()
}
func trackStep(id string) (func(), error) {
	if err := os.MkdirAll(stepJournal, 0700); err != nil {
		return nil, err
	}
	raw, err := os.ReadFile(buildDir + id + "/config.json")
	if err != nil {
		return nil, err
	}
	path := stepJournal + "/" + id
	// Do not publish a short record after a power loss.
	tmp, err := os.CreateTemp(stepJournal, ".pending-"+id+"-")
	if err != nil {
		return nil, err
	}
	defer os.Remove(tmp.Name())
	_, err = fmt.Fprintf(tmp, "%x", sha256.Sum256(raw))
	if err == nil {
		err = tmp.Sync()
	}
	if e := tmp.Close(); err == nil {
		err = e
	}
	if err != nil {
		return nil, err
	}
	if _, err = os.Lstat(path); !os.IsNotExist(err) {
		return nil, errors.New("build journal conflict")
	}
	if err = os.Rename(tmp.Name(), path); err != nil {
		return nil, err
	}
	cleanup := func() {
		if os.Remove(path) == nil {
			syncBuildPath(stepJournal)
		}
	}
	for _, p := range []string{buildDir + id + "/config.json", buildDir + id, buildDir, stepJournal, filepath.Dir(stepJournal)} {
		if err = syncBuildPath(p); err != nil {
			cleanup()
			return nil, fmt.Errorf("sync build journal %s: %w", p, err)
		}
	}
	return cleanup, nil
}

// A build's lease belongs to the supervisor, never to the executable layer.
func (o options) superviseStep() error {
	j, err := o.inspect()
	if err != nil {
		return err
	}
	done, err := trackStep(o.id)
	if err != nil {
		return err
	}
	defer done()
	if !j.Managed {
		return o.runStep()
	}
	key := fmt.Sprintf("%x", sha256.Sum256([]byte("view-"+j.ID)))
	dir := filepath.Join("/var/lib/asl-docker/engine/ng-live", key)
	if err = os.MkdirAll(dir, 0700); err != nil {
		return err
	}
	c, err := net.DialTimeout("unix", "/run/asl-docker/net-control.sock", 3*time.Second)
	if err != nil {
		return err
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(5 * time.Second))
	rec := map[string]any{"ID": j.ID, "Name": j.BridgeName, "Backend": j.BridgeIP, "Ports": j.Ports, "Build": true, "Groups": map[string][]string{"": nil}}
	if err = json.NewEncoder(c).Encode(rec); err != nil {
		return err
	}
	var response string
	if err = json.NewDecoder(c).Decode(&response); err != nil {
		return err
	}
	if response != "" {
		return errors.New(response)
	}
	runtime.LockOSThread()
	const exe = "/usr/local/bin/ng-oci"
	child, err := os.StartProcess(exe, []string{exe, "__step", o.id, o.bundle}, &os.ProcAttr{Files: []*os.File{os.Stdin, os.Stdout, os.Stderr}, Sys: &syscall.SysProcAttr{Pdeathsig: syscall.SIGKILL}})
	if err != nil {
		return err
	}
	status, err := child.Wait()
	if err != nil {
		return err
	}
	if !status.Success() {
		return &stepExit{status}
	}
	return nil
}

type stepExit struct{ *os.ProcessState }

func (s *stepExit) Error() string { return "build step: " + s.String() }
func (o options) runStep() error {
	j, err := o.inspect()
	if err != nil {
		return err
	}
	if err = os.Chdir(filepath.Join(j.Root, j.Process.Cwd)); err != nil {
		return err
	}
	pager := false
	if len(j.Process.Args) > 2 && (j.Process.Args[1] == "--inhibit-cache" || j.Process.Args[1] == "--preload") {
		for _, line := range strings.Split(j.Plan, "\n") {
			fields := strings.Fields(line)
			if len(fields) == 3 && fields[0] == "T" && strings.HasPrefix(fields[2], "tmpfs:") && !strings.HasPrefix(fields[2], "tmpfs:0:") {
				if st, e := os.Lstat("/usr/local/lib/libng-pages.so"); e == nil && st.Mode().IsRegular() {
					pager = true
					if j.Process.Args[1] == "--preload" {
						j.Process.Args[2] = "/run/ng-build-pages.so:" + j.Process.Args[2]
					} else {
						j.Process.Args = append([]string{j.Process.Args[0], "--preload", "/run/ng-build-pages.so"}, j.Process.Args[1:]...)
					}
				}
				break
			}
		}
	}
	if err = j.bindGuest(); err != nil {
		return err
	}
	if err = profile(0, j.Writable, j.Network, false, j.Managed, pager); err != nil {
		return err
	}
	return syscall.Exec(j.Entry, j.Process.Args, j.Process.Env)
}

func (o options) inspect() (*job, error) {
	var s config
	if err := load(filepath.Join(o.bundle, "config.json"), &s); err != nil {
		return nil, err
	}
	p := s.Process
	if o.buildStep() {
		if s.Root.Path != o.bundle+"/rootfs" && s.Root.Path != "rootfs" {
			return nil, fmt.Errorf("unexpected build root %s", s.Root.Path)
		}
		// Resolve the supervisor-pinned writable snapshot through the caller FD table.
		const oPath = 0x200000
		pin, err := syscall.Open(o.bundle+"/rootfs", oPath|syscall.O_DIRECTORY|syscall.O_CLOEXEC, 0)
		if err != nil {
			return nil, err
		}
		defer syscall.Close(pin)
		root, err := os.Readlink(fmt.Sprintf("/proc/self/fd/%d", pin))
		if err != nil {
			return nil, err
		}
		const prefix = "/var/lib/asl-docker/engine/vfs/dir/"
		if !nativeLayer(root) && (!strings.HasPrefix(root, prefix) || filepath.Dir(root) != strings.TrimSuffix(prefix, "/")) {
			return nil, fmt.Errorf("unexpected snapshot pin %s", root)
		}
		s.Root.Path = root
		// profile() enforces PR_SET_NO_NEW_PRIVS before executing the layer.
		p.NoNewPrivileges = true
		s.Annotations = nil
	}
	if p.Terminal != (o.console != "") {
		return nil, errors.New("terminal and console socket must be specified together")
	}
	if len(p.Args) == 0 || !filepath.IsAbs(p.Cwd) || !p.NoNewPrivileges || len(s.Hooks) > 0 {
		return nil, errors.New("expected no-new-privileges job with absolute cwd without hooks")
	}
	// Docker defaults describe guest credentials only. Never install host capabilities.
	mountAdmin, setFcap := false, false
	for kind, caps := range p.Capabilities {
		for _, cap := range caps {
			switch cap {
			case "CAP_SETFCAP":
				if strings.EqualFold(kind, "effective") {
					setFcap = true
				}
			case "CAP_SYS_ADMIN":
				if o.buildStep() {
					return nil, errors.New("mount administration not available in build steps")
				}
				if strings.EqualFold(kind, "effective") {
					mountAdmin = true
				}
			case "CAP_CHOWN", "CAP_DAC_OVERRIDE", "CAP_FSETID", "CAP_FOWNER", "CAP_MKNOD", "CAP_NET_RAW", "CAP_SETGID", "CAP_SETUID", "CAP_SETPCAP", "CAP_NET_BIND_SERVICE", "CAP_SYS_CHROOT", "CAP_KILL", "CAP_AUDIT_WRITE":
			default:
				return nil, fmt.Errorf("unsupported guest capability %s", cap)
			}
		}
	}
	root := s.Root.Path
	if strings.Contains(root, "/rootfs/native/") && filepath.Clean(root) == root && filepath.IsAbs(root) {
		pin, err := syscall.Open(root, 0x200000|syscall.O_DIRECTORY|syscall.O_CLOEXEC|syscall.O_NOFOLLOW, 0)
		if err != nil {
			return nil, err
		}
		defer syscall.Close(pin)
		target, err := os.Readlink(fmt.Sprintf("/proc/self/fd/%d", pin))
		if err == nil && target == root {
			var data [256]byte
			var n int
			n, err = syscall.Getxattr(root, "user.ng.native.snapshot", data[:])
			if err == nil {
				target = string(data[:n])
			}
		}
		if err != nil || !nativeLayer(target) {
			return nil, fmt.Errorf("unexpected native root %q: %v", target, err)
		}
		root = target
		s.Root.Path = root
	}
	if !filepath.IsAbs(root) || filepath.Clean(root) != root || (!nativeLayer(root) && !strings.Contains(root, "/vfs/dir/")) {
		return nil, errors.New("a local VFS or native snapshot root is required")
	}
	hostNetwork := true
	for _, ns := range s.Linux.Namespaces {
		if ns.Type == "network" {
			if o.buildStep() && ns.Path != "" {
				return nil, errors.New("joining an existing build network is unsupported")
			}
			hostNetwork = false
		}
		if ns.Path != "" && ns.Type != "network" {
			return nil, errors.New("joining an existing namespace is unsupported")
		}
	}
	cwd, e := imagePath(root, p.Cwd)
	if e != nil {
		return nil, fmt.Errorf("workdir: %w", e)
	}
	p.Cwd = cwd
	resolvedArgs, resolveErr := imageCommand(root, p.Cwd, p.Env, p.Args)
	if resolveErr != nil {
		return nil, resolveErr
	}
	p.Args = resolvedArgs
	if !filepath.IsAbs(p.Args[0]) || filepath.Clean(p.Args[0]) != p.Args[0] {
		return nil, errors.New("absolute executable path required")
	}
	name := root
	for _, part := range strings.Split(strings.TrimPrefix(p.Args[0], "/"), "/") {
		name = filepath.Join(name, part)
		info, err := os.Lstat(name)
		if err != nil {
			return nil, err
		}
		if info.Mode()&os.ModeSymlink != 0 || info.Mode()&(os.ModeSetuid|os.ModeSetgid) != 0 {
			return nil, errors.New("links and setid programs unsupported")
		}
		if !info.IsDir() && (!info.Mode().IsRegular() || info.Mode().Perm()&1 == 0) {
			return nil, errors.New("not an executable regular file")
		}
	}
	f, err := elf.Open(name)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	if f.Machine != elf.EM_AARCH64 || f.Class != elf.ELFCLASS64 {
		return nil, errors.New("expected arm64")
	}
	// Resolve PT_INTERP strictly in the image. NG activates its pinned
	// view before this loader opens the executable or any dependencies.
	dynamic := false
	for _, part := range f.Progs {
		if part.Type != elf.PT_INTERP {
			continue
		}
		const glibc = "/lib/ld-linux-aarch64.so.1"
		raw, err := io.ReadAll(io.LimitReader(part.Open(), 256))
		if err != nil || string(raw) != glibc+"\x00" {
			return nil, errors.New("unsupported ARM64 image interpreter")
		}
		link, err := imagePath(root, glibc)
		if err != nil {
			return nil, err
		}
		loader := filepath.Join(root, link)
		if d, err := os.Lstat(filepath.Dir(loader)); err != nil || !d.IsDir() {
			return nil, errors.New("missing image interpreter directory or unsupported link")
		}
		st, err := os.Lstat(loader)
		if err != nil || !st.Mode().IsRegular() || st.Mode()&(os.ModeSetuid|os.ModeSetgid) != 0 || st.Mode().Perm()&1 == 0 {
			return nil, errors.New("missing or invalid image interpreter")
		}
		ld, err := elf.Open(loader)
		if err != nil {
			return nil, err
		}
		defer ld.Close()
		if ld.Machine != elf.EM_AARCH64 || ld.Class != elf.ELFCLASS64 || ld.Type != elf.ET_DYN {
			return nil, errors.New("incompatible image interpreter")
		}
		for _, hdr := range ld.Progs {
			if hdr.Type == elf.PT_INTERP {
				return nil, errors.New("nested image interpreter")
			}
		}
		p.Args = append([]string{link, "--inhibit-cache", "--argv0", p.Args[0]}, p.Args...)
		name = loader
		dynamic = true
		break
	}
	port := 0
	if field, ok := s.Annotations["dev.asl.ng.inetd"]; ok {
		port, err = strconv.Atoi(field)
		if err != nil || port < 1024 || port > 65535 {
			return nil, errors.New("invalid loopback port")
		}
	}
	var network uint64
	if o.buildStep() && hostNetwork {
		network = 1 << 32
	}
	var pubs []publication
	var bridgeName string
	var memberships map[string][]string
	var requested map[string]string
	var managed bool
	live := map[string][]string{}
	var bridgeIP uint32
	ports := map[uint16]uint16{}
	jobID := o.id
	if o.buildStep() && hostNetwork {
		hash := sha256.Sum256([]byte("build-" + o.id))
		jobID = fmt.Sprintf("%x", hash)
		bridgeName = "build-" + jobID[:16]
		bridgeIP = 0x7f000000 | uint32(hash[0])<<16 | uint32(hash[1])<<8 | uint32(hash[2])
		if bridgeIP <= 0x7f00000b {
			return nil, errors.New("reserved build backend")
		}
		managed = true
		key := fmt.Sprintf("%x", sha256.Sum256([]byte("view-"+jobID)))
		live[key] = nil
		s.Annotations = map[string]string{"dev.asl.ng.routes": "N " + key + ";E"}
	}
	if !hostNetwork && !o.buildStep() && filepath.Base(o.id) == o.id {
		var host struct {
			NetworkMode     string
			PublishAllPorts bool
			PortBindings    map[string][]struct{ HostIP, HostPort string }
		}
		engine := engineFor(root)
		if load(filepath.Join(engine, "containers", o.id, "hostconfig.json"), &host) == nil {
			if host.NetworkMode == "default" || host.NetworkMode == "bridge" {
				network |= 1 << 32
				if len(o.id) < 6 {
					return nil, errors.New("short container id")
				}
				var config struct {
					Name   string
					Config struct {
						Labels       map[string]string
						ExposedPorts map[string]json.RawMessage
					}
				}
				if err := load(filepath.Join(engine, "containers", o.id, "config.v2.json"), &config); err != nil {
					return nil, err
				}
				bridgeName = strings.TrimPrefix(config.Name, "/")
				id, e := strconv.ParseUint(o.id[:6], 16, 24)
				if e != nil {
					return nil, e
				}
				bridgeIP = 0x7f000000 | uint32(id)
				if bridgeIP <= 0x7f000001 {
					return nil, errors.New("reserved bridge address")
				}
				groups := map[string][]string{}
				if encoded := config.Config.Labels["dev.asl.ng.endpoints"]; encoded != "" {
					if json.Unmarshal([]byte(encoded), &groups) != nil || len(groups) == 0 || len(groups) > 8 {
						return nil, errors.New("invalid NG endpoints")
					}
				} else {
					groups[config.Config.Labels["dev.asl.ng.bridge"]] = nil
				}
				var routes []string
				if info, e := os.Stat("/run/asl-docker/net-control.sock"); e == nil && info.Mode()&os.ModeSocket != 0 {
					managed = true
					memberships = groups
					if data := config.Config.Labels["dev.asl.ng.ipv4"]; data != "" {
						if err := json.Unmarshal([]byte(data), &requested); err != nil {
							return nil, err
						}
					}
					groups = map[string][]string{"view-" + o.id: nil}
				}
				for group, aliases := range groups {
					keyHash := fmt.Sprintf("%x", sha256.Sum256([]byte(group)))
					directory := filepath.Join(engine, "ng-live", keyHash)
					if err := os.MkdirAll(directory, 0700); err != nil {
						return nil, err
					}
					seen := map[string]bool{}
					path := filepath.Join(directory, o.id)
					for _, alias := range append([]string{bridgeName}, aliases...) {
						if seen[alias] {
							continue
						}
						if len(alias) < 1 || len(alias) > 63 || strings.Trim(alias, "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_.-") != "" {
							return nil, errors.New("invalid network alias")
						}
						seen[alias] = true
						live[path] = append(live[path], alias)
					}
					routes = append(routes, "N "+keyHash)
				}
				for key := range host.PortBindings {
					if config.Config.ExposedPorts == nil {
						config.Config.ExposedPorts = map[string]json.RawMessage{}
					}
					config.Config.ExposedPorts[key] = nil
				}
				if managed {
					routes = append(routes, "E")
				}
				for key := range config.Config.ExposedPorts {
					number, proto, _ := strings.Cut(key, "/")
					guest, e := strconv.ParseUint(number, 10, 16)
					if e != nil || guest == 0 || (proto != "tcp" && proto != "udp") {
						return nil, errors.New("invalid IPv4 endpoint")
					}
					// EXPOSE is metadata. Reserve an endpoint before exec only for -p/-P.
					if managed && len(host.PortBindings[key]) == 0 && !host.PublishAllPorts {
						continue
					}
					g := uint16(guest)
					if _, ok := ports[g]; !ok {
						h := g
						if h < 1024 {
							h += 64000
						}
						for _, used := range ports {
							if h == used {
								return nil, errors.New("bridge port collision")
							}
						}
						ports[g] = h
						routes = append(routes, fmt.Sprintf("B %d %d %d", bridgeIP, g, h))
					}
					bindings := host.PortBindings[key]
					if len(bindings) == 0 && host.PublishAllPorts {
						bindings = append(bindings, struct{ HostIP, HostPort string }{})
					}
					for _, binding := range bindings {
						ip := binding.HostIP
						if ip == "" {
							ip = "0.0.0.0"
						}
						if binding.HostPort == "" {
							binding.HostPort = "0"
						}
						local, e := strconv.ParseUint(binding.HostPort, 10, 16)
						if net.ParseIP(ip) == nil || (strings.Contains(ip, ":") && net.ParseIP(ip).To4() != nil) || e != nil || (local != 0 && local < 1024) {
							return nil, errors.New("NG requires a valid IP and unprivileged host port")
						}
						pubs = append(pubs, publication{proto, net.JoinHostPort(ip, binding.HostPort), fmt.Sprintf("127.%d.%d.%d:%d", byte(id>>16), byte(id>>8), byte(id), ports[g]), key})
					}
				}
				if len(routes) > 0 {
					if s.Annotations == nil {
						s.Annotations = make(map[string]string)
					}
					if _, ok := s.Annotations["dev.asl.ng.routes"]; ok {
						return nil, errors.New("conflicting published routes")
					}
					s.Annotations["dev.asl.ng.routes"] = strings.Join(routes, ";")
				}
			}
		}
	}
	if hostNetwork && p.Terminal {
		network |= 1 << 32
	}
	if mapping, ok := s.Annotations["dev.asl.ng.publish"]; ok {
		host, guest, found := strings.Cut(mapping, ":")
		h, e1 := strconv.ParseUint(host, 10, 16)
		g, e2 := strconv.ParseUint(guest, 10, 16)
		if !found || e1 != nil || e2 != nil || h < 1024 || g < 1024 || port != 0 {
			return nil, errors.New("expected host:guest loopback ports in range 1024-65535")
		}
		network = h<<16 | g
		if dynamic {
			p.Args = append([]string{p.Args[0], "--preload", "/run/ng-accept.so"}, p.Args[1:]...)
		}
	}
	if mode, ok := s.Annotations["dev.asl.ng.outbound"]; ok {
		if mode != "ipv4" || port != 0 {
			return nil, errors.New("unsupported network mode")
		}
		network |= 1 << 32
	}
	var plan strings.Builder
	if setFcap {
		plan.WriteString("C\n")
	}
	if mountAdmin {
		plan.WriteString("M\n")
	}
	if o.buildStep() {
		if len(p.User.AdditionalGids) > 32 {
			return nil, errors.New("too many supplementary groups")
		}
		for _, id := range p.User.AdditionalGids {
			fmt.Fprintf(&plan, "G %d\n", id)
		}
	}
	if !s.Root.Readonly {
		plan.WriteString("W\n")
	}
	var volumes int
	if routes, ok := s.Annotations["dev.asl.ng.routes"]; ok {
		if port != 0 || uint32(network) != 0 {
			return nil, errors.New("conflicting network profiles")
		}
		for _, line := range strings.Split(routes, ";") {
			if strings.ContainsAny(line, "\r\n\x00") {
				return nil, errors.New("invalid route")
			}
			switch {
			case strings.HasPrefix(line, "B "), managed && line == "E":
				network |= 1 << 34
			case strings.HasPrefix(line, "N ") && len(live) > 0, strings.HasPrefix(line, "P "):
				network |= 1 << 33
			default:
				return nil, errors.New("invalid bridge route")
			}
			plan.WriteString(line + "\n")
		}
		if dynamic && network&(1<<34) != 0 {
			p.Args = append([]string{p.Args[0], "--preload", "/run/ng-accept.so"}, p.Args[1:]...)
		}
	}
	engine := engineFor(root)
	for _, m := range s.Mounts {
		if m.Type == "tmpfs" || (o.buildStep() && m.Type == "bind") {
			kind := ""
			if m.Type == "tmpfs" && m.Destination != "/dev" && !strings.HasPrefix(m.Destination, "/dev/") {
				kind = "T"
				var bytes, nodes uint64
				readOnly := false
				// Dockerfile only forwards size. Allow an optional space-local
				// default for nr_inodes, overridden by explicit OCI options.
				if data, err := os.ReadFile("/run/asl-docker/tmpfs-nr-inodes"); err == nil {
					nodes, err = strconv.ParseUint(strings.TrimSpace(string(data)), 10, 63)
					if err != nil {
						return nil, fmt.Errorf("invalid tmpfs inode policy: %w", err)
					}
				} else if !os.IsNotExist(err) {
					return nil, err
				}
				for _, opt := range m.Options {
					if opt == "ro" || opt == "rw" {
						readOnly = opt == "ro"
					}
					key, val, ok := strings.Cut(opt, "=")
					if !ok || (key != "size" && key != "nr_inodes") {
						continue
					}
					shift := 0
					if key == "size" && len(val) > 1 {
						switch strings.ToLower(val[len(val)-1:]) {
						case "k":
							shift = 10
						case "m":
							shift = 20
						case "g":
							shift = 30
						case "t":
							shift = 40
						}
						if shift > 0 {
							val = val[:len(val)-1]
						}
					}
					n, err := strconv.ParseUint(val, 10, 63-shift)
					n <<= shift
					if err != nil {
						return nil, fmt.Errorf("invalid tmpfs option %q", opt)
					}
					if key == "size" {
						bytes = n
					} else {
						nodes = n
					}
				}
				m.Source = fmt.Sprintf("tmpfs:%d:%d", bytes, nodes)
				if readOnly {
					m.Source += ":ro"
				}
			} else if strings.HasPrefix(m.Source, engine+"/tmp/buildkit-mount") {
				kind = "F"
			} else if strings.HasPrefix(m.Source, engine+"/tmp/buildkit-secrets") {
				kind = "S"
			} else if strings.HasPrefix(m.Source, engine+"/tmp/.buildkit-ssh-sock") {
				kind = "A"
			}
			if kind != "" {
				if !filepath.IsAbs(m.Destination) || m.Destination == "/" || filepath.Clean(m.Destination) != m.Destination || strings.ContainsAny(m.Source+m.Destination, " \t\n\r") {
					return nil, errors.New("invalid step mount")
				}
				plan.WriteString(kind + " " + m.Destination + " " + m.Source + "\n")
				volumes++
				continue
			}
		}
		if m.Type != "bind" && m.Type != "none" {
			continue
		}
		if m.Destination == "/etc/hosts" || m.Destination == "/etc/hostname" || m.Destination == "/etc/resolv.conf" {
			continue
		}
		if o.buildStep() && m.Type == "bind" && (nativeLayer(m.Source) || filepath.Dir(m.Source) == filepath.Join(engine, "vfs/dir")) {
			if !filepath.IsAbs(m.Destination) || m.Destination == "/" || filepath.Clean(m.Destination) != m.Destination || strings.ContainsAny(m.Source+m.Destination, " \t\n\r") {
				return nil, errors.New("invalid build mount")
			}
			mode := "K"
			for _, opt := range m.Options {
				switch opt {
				case "ro", "rro":
					mode = "R"
				case "bind", "rbind", "rw":
				default:
					return nil, fmt.Errorf("unsupported build mount option %s", opt)
				}
			}
			plan.WriteString(mode + " " + m.Destination + " " + m.Source + "\n")
			volumes++
			continue
		}
		home := strings.HasPrefix(m.Source, "/home/") && strings.Count(m.Source, "/") >= 3 && !strings.Contains(m.Source, "/.")
		named := filepath.Dir(filepath.Dir(m.Source)) == filepath.Join(engine, "volumes") && filepath.Base(m.Source) == "_data"
		if m.Type != "bind" || filepath.Clean(m.Source) != m.Source ||
			(!home && !named) || !filepath.IsAbs(m.Destination) ||
			filepath.Clean(m.Destination) != m.Destination || m.Destination == "/" ||
			strings.ContainsAny(m.Source+m.Destination, " \t\r\n\x00") || len(m.Destination) >= 128 || volumes >= 16 {
			return nil, fmt.Errorf("unsupported volume %s %s at %s %v", m.Type, m.Source, m.Destination, m.Options)
		}
		kind := "V"
		for _, flag := range m.Options {
			if flag == "ro" || flag == "rro" {
				kind = "O"
			}
		}
		volumes++
		plan.WriteString(kind + " " + m.Destination + " " + m.Source + "\n")
	}
	var manifest string
	if plan.Len() > 0 {
		manifest = "NG2\n" + plan.String()
	}
	if len(manifest) >= 16384 {
		return nil, errors.New("NG job manifest too large")
	}
	return &job{Managed: managed, Groups: memberships, Requested: requested, Live: live, Publish: pubs, BridgeIP: bridgeIP, BridgeName: bridgeName, Ports: ports, Network: network, Plan: manifest, Writable: !s.Root.Readonly || volumes != 0, Port: uint16(port), Dir: o.path(), Bundle: o.bundle, ID: jobID, Root: root, Entry: name, Process: p}, nil
}

func born(pid int) string {
	raw, e := os.ReadFile("/proc/" + strconv.Itoa(pid) + "/stat")
	if e != nil {
		return ""
	}
	i := strings.LastIndex(string(raw), ") ")
	if i < 0 {
		return ""
	}
	fields := strings.Fields(string(raw[i+2:]))
	if len(fields) < 20 || fields[0] == "Z" {
		return ""
	}
	return fields[19]
}
func (j *job) alive() bool { return j.PID > 1 && j.Born != "" && born(j.PID) == j.Born }
func (j *job) cleanup() {
	if data, e := os.ReadFile(filepath.Join(j.Dir, "relay.pid")); e == nil {
		var pid int
		var start string
		if _, e = fmt.Sscan(string(data), &pid, &start); e == nil {
			for n := 0; n < 100 && born(pid) == start; n++ {
				time.Sleep(10 * time.Millisecond)
			}
		}
		os.Remove(filepath.Join(j.Dir, "relay.pid"))
	}
	if len(j.Live) > 0 {
		for path := range j.Live {
			os.Remove(path)
		}
		os.Remove(portFile(j.ID))
	}
	for _, p := range []string{"relay.json", "job.json", "start", "started", "failed"} {
		os.Remove(filepath.Join(j.Dir, p))
	}
	os.Remove(j.Dir)
}

// Pass the master to containerd. TIOCGPTPEER opens the matching slave
// without looking up an Android devpts path in the guest.
func sendConsole(path string) (*os.File, error) {
	m, err := os.OpenFile("/dev/ptmx", os.O_RDWR|syscall.O_NOCTTY, 0)
	if err != nil {
		return nil, err
	}
	defer m.Close()
	var unlock int32
	if _, _, e := syscall.Syscall(syscall.SYS_IOCTL, m.Fd(), syscall.TIOCSPTLCK, uintptr(unsafe.Pointer(&unlock))); e != 0 {
		return nil, e
	}
	fd, _, e := syscall.Syscall(syscall.SYS_IOCTL, m.Fd(), 0x5441, syscall.O_RDWR|syscall.O_NOCTTY|syscall.O_CLOEXEC)
	if e != 0 {
		return nil, e
	}
	slave := os.NewFile(fd, "pty-slave")
	conn, err := net.DialTimeout("unix", path, 5*time.Second)
	if err != nil {
		slave.Close()
		return nil, err
	}
	defer conn.Close()
	conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
	data, rights := []byte(m.Name()), syscall.UnixRights(int(m.Fd()))
	n, oob, err := conn.(*net.UnixConn).WriteMsgUnix(data, rights, nil)
	if err == nil && (n != len(data) || oob != len(rights)) {
		err = io.ErrShortWrite
	}
	if err != nil {
		slave.Close()
		return nil, err
	}
	return slave, nil
}

func (o options) create() error {
	j, e := o.inspect()
	if e != nil {
		return e
	}
	if !filepath.IsAbs(o.pidfile) || filepath.Dir(o.pidfile) != o.bundle {
		return errors.New("invalid pid path")
	}
	if e = os.MkdirAll(filepath.Dir(j.Dir), 0700); e != nil {
		return e
	}
	if e = os.Mkdir(j.Dir, 0700); e != nil {
		return e
	}
	done := false
	var child *os.Process
	defer func() {
		if !done {
			if child != nil {
				child.Kill()
				child.Wait()
			}
			j.cleanup()
		}
	}()
	r, w, e := os.Pipe()
	if e != nil {
		return e
	}
	defer r.Close()
	defer w.Close()
	self, e := os.Executable()
	if e != nil {
		return e
	}
	// A pinned activation directory identifies this job across the separate
	// dockerd and containerd supervisors until the start gate opens.
	activation, e := os.Open(j.Dir)
	if e != nil {
		return e
	}
	defer activation.Close()
	files := []*os.File{os.Stdin, os.Stdout, os.Stderr, r, activation}
	if j.Process.Terminal {
		slave, err := sendConsole(o.console)
		if err != nil {
			return fmt.Errorf("console: %w", err)
		}
		defer slave.Close()
		files[0], files[1], files[2] = slave, slave, slave
	}
	child, e = os.StartProcess(self, []string{self, "__init", j.Dir}, &os.ProcAttr{
		Files: files, Env: []string{"GOMAXPROCS=1"}, Sys: &syscall.SysProcAttr{Setsid: true, Setctty: j.Process.Terminal}})
	if e != nil {
		return e
	}
	r.Close()
	j.PID = child.Pid
	j.Born = born(j.PID)
	if j.Born == "" {
		return errors.New("cannot identify child")
	}
	data, e := json.Marshal(j)
	if e != nil {
		return e
	}
	if e = write(filepath.Join(j.Dir, "job.json"), data); e != nil {
		return e
	}
	if e = j.publish(self); e != nil {
		return e
	}
	if e = write(o.pidfile, []byte(strconv.Itoa(j.PID))); e != nil {
		return e
	}
	if _, e = w.Write([]byte{1}); e != nil {
		return e
	}
	done = true
	return child.Release()
}

// profile installs an inherited kernel filter. Namespace and ptrace calls
// remain denied. Only jobs with the NG guest mount broker can bind directories.
// The caller has only the shim's stdin, stdout and stderr after exec.
func profile(port uint16, volume bool, network uint64, terminal, managed, pager bool) error {
	ipv6 := uint32(syscall.AF_INET)
	if managed {
		ipv6 = syscall.AF_INET6
	}
	runtime.LockOSThread()
	const (
		load   = 0x20
		equal  = 0x15
		ret    = 0x06
		arch   = 0xc00000b7
		permit = 0x7fff0000
		deny   = 0x00050001
	)
	filters := []syscall.SockFilter{{Code: load, K: 4}, {Code: equal, K: arch, Jt: 1},
		{Code: ret, K: deny}, {Code: load, K: 0}}
	// Only the NG mount broker can opt this job into guest bind operations.
	if v, _, e := syscall.RawSyscall(syscall.SYS_PRCTL, 0x4e475841, 2, 0); e == 0 && v == 2 {
		for _, nr := range []uint32{syscall.SYS_MOUNT, syscall.SYS_UMOUNT2} {
			filters = append(filters, syscall.SockFilter{Code: equal, K: nr, Jf: 1}, syscall.SockFilter{Code: ret, K: permit})
		}
	}
	// Older supervisors cannot filter all attribute operations.
	attrAction := uint32(0x00050000 | syscall.EOPNOTSUPP)
	if version, _, err := syscall.RawSyscall(syscall.SYS_PRCTL, 0x4e475841, 0, 0); err == 0 && version == 1 {
		attrAction = permit
	}
	for _, nr := range []uint32{
		syscall.SYS_GETXATTR, syscall.SYS_LGETXATTR, syscall.SYS_FGETXATTR,
		syscall.SYS_LISTXATTR, syscall.SYS_LLISTXATTR, syscall.SYS_FLISTXATTR,
		syscall.SYS_SETXATTR, syscall.SYS_LSETXATTR, syscall.SYS_FSETXATTR,
		syscall.SYS_REMOVEXATTR, syscall.SYS_LREMOVEXATTR, syscall.SYS_FREMOVEXATTR,
	} {
		filters = append(filters, syscall.SockFilter{Code: equal, K: nr, Jf: 1},
			syscall.SockFilter{Code: ret, K: attrAction})
	}
	if managed {
		for _, nr := range []uint32{syscall.SYS_CLOSE, syscall.SYS_DUP3} {
			filters = append(filters, syscall.SockFilter{Code: equal, K: nr, Jf: 1}, syscall.SockFilter{Code: ret, K: 0x7ff00000}) // SECCOMP_RET_TRACE
		}
	}
	if terminal {
		filters = append(filters, syscall.SockFilter{Code: equal, K: syscall.SYS_SETPGID, Jf: 1}, syscall.SockFilter{Code: ret, K: permit})
	}
	if pager {
		// User-mode faults only, plus the NG request for a single page.
		for _, rule := range [][3]uint32{{282, 16, syscall.O_CLOEXEC | 1}, {syscall.SYS_FALLOCATE, 24, 0x4e470001}, {syscall.SYS_IOCTL, 24, 0xc018aa3f}, {syscall.SYS_IOCTL, 24, 0xc020aa00}, {syscall.SYS_IOCTL, 24, 0xc018aa06}, {syscall.SYS_IOCTL, 24, 0xc020aa08}} {
			filters = append(filters, syscall.SockFilter{Code: equal, K: rule[0], Jf: 4}, syscall.SockFilter{Code: load, K: rule[1]}, syscall.SockFilter{Code: equal, K: rule[2], Jf: 1}, syscall.SockFilter{Code: ret, K: permit}, syscall.SockFilter{Code: load, K: 0})
		}
	}
	for _, request := range []uint32{syscall.TCGETS, syscall.TCSETS, 0x5403, 0x5404, syscall.TIOCGWINSZ, syscall.TIOCGPGRP, syscall.TIOCSPGRP, syscall.TIOCGPTN, syscall.TIOCSPTLCK, syscall.TIOCSWINSZ, syscall.TIOCSCTTY, 0x5441 /* TIOCGPTPEER */} {
		filters = append(filters, syscall.SockFilter{Code: equal, K: syscall.SYS_IOCTL, Jf: 4},
			syscall.SockFilter{Code: load, K: 24}, syscall.SockFilter{Code: equal, K: request, Jf: 1},
			syscall.SockFilter{Code: ret, K: permit}, syscall.SockFilter{Code: load, K: 0})
	}
	for _, nr := range []uint32{
		syscall.SYS_READ, syscall.SYS_WRITE, syscall.SYS_READV, syscall.SYS_WRITEV,
		syscall.SYS_PREAD64, syscall.SYS_LSEEK, syscall.SYS_CLOSE,
		syscall.SYS_OPENAT, syscall.SYS_FSTAT, syscall.SYS_FSTATAT, syscall.SYS_READLINKAT,
		syscall.SYS_FCNTL, syscall.SYS_GETCWD, syscall.SYS_FACCESSAT, 439, // faccessat2
		syscall.SYS_MMAP, syscall.SYS_MUNMAP, syscall.SYS_MPROTECT, syscall.SYS_MADVISE,
		syscall.SYS_MREMAP, syscall.SYS_BRK, syscall.SYS_FUTEX, syscall.SYS_SET_TID_ADDRESS,
		syscall.SYS_SET_ROBUST_LIST, syscall.SYS_RT_SIGACTION, syscall.SYS_RT_SIGPROCMASK,
		syscall.SYS_RT_SIGRETURN, syscall.SYS_SIGALTSTACK, syscall.SYS_CLOCK_GETTIME,
		syscall.SYS_GETTIMEOFDAY, syscall.SYS_CLOCK_NANOSLEEP, syscall.SYS_NANOSLEEP,
		syscall.SYS_SCHED_GETAFFINITY, syscall.SYS_SCHED_YIELD, syscall.SYS_GETRLIMIT,
		syscall.SYS_GETPID, syscall.SYS_GETTID, syscall.SYS_GETPPID,
		syscall.SYS_GETUID, syscall.SYS_GETGID, syscall.SYS_GETEUID, syscall.SYS_GETEGID,
		syscall.SYS_SETRESUID,
		syscall.SYS_GETRESUID, syscall.SYS_GETRESGID, syscall.SYS_GETGROUPS,
		syscall.SYS_EXIT, syscall.SYS_EXIT_GROUP, syscall.SYS_EXECVE,
		syscall.SYS_UNAME, syscall.SYS_GETRANDOM, syscall.SYS_PRLIMIT64,
		syscall.SYS_GETCPU, syscall.SYS_SCHED_GETPARAM, syscall.SYS_SCHED_GETSCHEDULER,
		syscall.SYS_GETPRIORITY, syscall.SYS_GETITIMER,
		syscall.SYS_PIPE2, syscall.SYS_EVENTFD2, syscall.SYS_EPOLL_CREATE1, syscall.SYS_EPOLL_CTL,
		syscall.SYS_EPOLL_PWAIT, syscall.SYS_PPOLL, syscall.SYS_PSELECT6, syscall.SYS_FADVISE64,
		syscall.SYS_SYSINFO, syscall.SYS_GETDENTS64, syscall.SYS_CLOCK_GETRES, syscall.SYS_TIMES,
		syscall.SYS_GETRUSAGE, syscall.SYS_FSTATFS, syscall.SYS_STATFS,
		291, 293, // statx, rseq
	} {
		filters = append(filters, syscall.SockFilter{Code: equal, K: nr, Jf: 1}, syscall.SockFilter{Code: ret, K: permit})
	}
	if network != 0 {
		calls := []uint32{syscall.SYS_GETSOCKNAME, syscall.SYS_GETPEERNAME, syscall.SYS_GETSOCKOPT, syscall.SYS_SETSOCKOPT,
			syscall.SYS_SHUTDOWN, syscall.SYS_RECVFROM, syscall.SYS_RECVMSG, syscall.SYS_DUP, syscall.SYS_DUP3}
		if managed || uint32(network) != 0 || network&(1<<34) != 0 {
			calls = append(calls, syscall.SYS_BIND, syscall.SYS_LISTEN, syscall.SYS_ACCEPT4)
		}
		if network&(1<<33) != 0 {
			calls = append(calls, syscall.SYS_CONNECT)
		}
		if network&(1<<32) != 0 {
			calls = append(calls, syscall.SYS_CONNECT, syscall.SYS_SENDTO, syscall.SYS_SENDMSG, syscall.SYS_SENDMMSG)
		}
		for _, nr := range calls {
			filters = append(filters, syscall.SockFilter{Code: equal, K: nr, Jf: 1}, syscall.SockFilter{Code: ret, K: permit})
		}
		filters = append(filters,
			// Limit socket IO controls to bytes available and nonblocking mode.
			syscall.SockFilter{Code: equal, K: syscall.SYS_IOCTL, Jf: 5},
			syscall.SockFilter{Code: load, K: 24},
			syscall.SockFilter{Code: equal, K: syscall.TIOCINQ, Jt: 2},
			syscall.SockFilter{Code: equal, K: 0x5421 /* FIONBIO */, Jt: 1},
			syscall.SockFilter{Code: ret, K: deny},
			syscall.SockFilter{Code: ret, K: permit},
			// NIO uses a private Unix socket pair for asynchronous close.
			syscall.SockFilter{Code: equal, K: syscall.SYS_SOCKETPAIR, Jf: 4},
			syscall.SockFilter{Code: load, K: 16},
			syscall.SockFilter{Code: equal, K: syscall.AF_UNIX, Jt: 1},
			syscall.SockFilter{Code: ret, K: deny},
			syscall.SockFilter{Code: ret, K: permit},
			syscall.SockFilter{Code: equal, K: syscall.SYS_SOCKET, Jf: 6},
			syscall.SockFilter{Code: load, K: 16},
			syscall.SockFilter{Code: equal, K: syscall.AF_UNIX, Jt: 3},
			syscall.SockFilter{Code: equal, K: ipv6, Jt: 2},
			syscall.SockFilter{Code: equal, K: syscall.AF_INET, Jt: 1},
			syscall.SockFilter{Code: ret, K: deny},
			syscall.SockFilter{Code: ret, K: permit})
	}
	if volume {
		for _, nr := range []uint32{syscall.SYS_FCHOWNAT, syscall.SYS_FCHMOD, syscall.SYS_FCHOWN, syscall.SYS_LINKAT, syscall.SYS_SYMLINKAT} {
			filters = append(filters, syscall.SockFilter{Code: equal, K: nr, Jf: 1}, syscall.SockFilter{Code: ret, K: permit})
		}
		for _, nr := range []uint32{syscall.SYS_FCHMODAT, syscall.SYS_UTIMENSAT, syscall.SYS_PWRITE64, syscall.SYS_FTRUNCATE, syscall.SYS_UNLINKAT, syscall.SYS_MKDIRAT, syscall.SYS_RENAMEAT, 276, syscall.SYS_FSYNC, syscall.SYS_FDATASYNC, syscall.SYS_SYNC_FILE_RANGE, syscall.SYS_MSYNC} {
			filters = append(filters, syscall.SockFilter{Code: equal, K: nr, Jf: 1}, syscall.SockFilter{Code: ret, K: permit})
		}
	}
	if port != 0 {
		for _, nr := range []uint32{syscall.SYS_GETSOCKNAME, syscall.SYS_GETPEERNAME, syscall.SYS_GETSOCKOPT, syscall.SYS_SETSOCKOPT,
			syscall.SYS_SENDFILE, syscall.SYS_SHUTDOWN,
			syscall.SYS_SETITIMER, syscall.SYS_CHDIR, syscall.SYS_DUP, syscall.SYS_DUP3, syscall.SYS_WAIT4,
			syscall.SYS_SETSID, syscall.SYS_GETPGID, syscall.SYS_GETSID,
		} {
			filters = append(filters, syscall.SockFilter{Code: equal, K: nr, Jf: 1}, syscall.SockFilter{Code: ret, K: permit})
		}
	}
	// The Java VM and SIMD libraries query the current thread's vector
	// length. Do not permit arbitrary prctl operations. Other system calls
	// skip the entire block without disturbing the accumulator.
	const prSVEGetVL = 51 // Linux arm64 PR_SVE_GET_VL
	filters = append(filters,
		syscall.SockFilter{Code: equal, K: syscall.SYS_PRCTL, Jf: 10},
		syscall.SockFilter{Code: load, K: 20},
		syscall.SockFilter{Code: equal, K: 0, Jf: 6},
		syscall.SockFilter{Code: load, K: 16},
		syscall.SockFilter{Code: equal, K: syscall.PR_SET_PDEATHSIG, Jt: 5},
		syscall.SockFilter{Code: equal, K: 0x4e475348, Jt: 4}, // NG_JOB_SHM
		syscall.SockFilter{Code: equal, K: prSVEGetVL, Jt: 3},
		// Container init (e.g. tini) adopts orphan descendants via the kernel.
		syscall.SockFilter{Code: equal, K: 36, Jt: 2}, // PR_SET_CHILD_SUBREAPER
		syscall.SockFilter{Code: equal, K: 37, Jt: 1}, // PR_GET_CHILD_SUBREAPER
		syscall.SockFilter{Code: ret, K: deny},
		syscall.SockFilter{Code: ret, K: permit},
	)
	if port == 0 && (terminal || volume) {
		// Operations for supervised server jobs only. A missing tracer makes
		// SECCOMP_RET_TRACE fail closed. No CLONE_PARENT or CLONE_UNTRACED.
		for _, nr := range []uint32{syscall.SYS_FCHDIR, syscall.SYS_SIGNALFD4, syscall.SYS_WAIT4, syscall.SYS_WAITID, syscall.SYS_GETPGID, syscall.SYS_GETSID, syscall.SYS_SETSID, syscall.SYS_UMASK, syscall.SYS_SETITIMER, syscall.SYS_RT_SIGSUSPEND, syscall.SYS_RT_SIGTIMEDWAIT, syscall.SYS_RT_SIGPENDING, syscall.SYS_CHDIR, syscall.SYS_DUP, syscall.SYS_DUP3, syscall.SYS_PREADV, syscall.SYS_PWRITEV, syscall.SYS_FLOCK} {
			filters = append(filters, syscall.SockFilter{Code: equal, K: nr, Jf: 1}, syscall.SockFilter{Code: ret, K: permit})
		}
		// Allow an init child to lead its own group, never to regroup another task.
		filters = append(filters,
			syscall.SockFilter{Code: equal, K: syscall.SYS_SETPGID, Jf: 6},
			syscall.SockFilter{Code: load, K: 16},
			syscall.SockFilter{Code: equal, K: 0, Jf: 2},
			syscall.SockFilter{Code: load, K: 24},
			syscall.SockFilter{Code: equal, K: 0, Jt: 1},
			syscall.SockFilter{Code: ret, K: deny},
			syscall.SockFilter{Code: ret, K: permit})
		// Connected write only. No destination pointer can escape the route check.
		filters = append(filters,
			syscall.SockFilter{Code: equal, K: syscall.SYS_SENDTO, Jf: 5},
			syscall.SockFilter{Code: load, K: 48}, syscall.SockFilter{Code: equal, K: 0, Jf: 3},
			syscall.SockFilter{Code: load, K: 52}, syscall.SockFilter{Code: equal, K: 0, Jf: 1},
			syscall.SockFilter{Code: ret, K: permit}, syscall.SockFilter{Code: load, K: 0})
		const fork = uint32(syscall.SIGCHLD)
		filters = append(filters,
			syscall.SockFilter{Code: equal, K: syscall.SYS_KILL, Jf: 1},
			syscall.SockFilter{Code: ret, K: 0x7ff00000},
			syscall.SockFilter{Code: equal, K: syscall.SYS_CLONE, Jf: 7},
			syscall.SockFilter{Code: load, K: 20},
			syscall.SockFilter{Code: equal, K: 0, Jf: 5},
			syscall.SockFilter{Code: load, K: 16},
			syscall.SockFilter{Code: equal, K: fork | syscall.CLONE_VM | syscall.CLONE_VFORK, Jt: 2},
			syscall.SockFilter{Code: equal, K: fork, Jt: 1},
			syscall.SockFilter{Code: equal, K: fork | syscall.CLONE_CHILD_SETTID | syscall.CLONE_CHILD_CLEARTID, Jf: 1},
			syscall.SockFilter{Code: ret, K: permit},
			syscall.SockFilter{Code: load, K: 0})
	}
	if port == 0 {
		// Allow a thread that shares the process address space, descriptors,
		// filesystem state, signal table and semaphore state. Check both words
		// of args[0]. Reject all other clone combinations.
		const threads = syscall.CLONE_VM | syscall.CLONE_FS | syscall.CLONE_FILES |
			syscall.CLONE_SIGHAND | syscall.CLONE_SYSVSEM | syscall.CLONE_THREAD
		filters = append(filters,
			// Let libc fall back to the inspectable, flags-by-value ABI.
			syscall.SockFilter{Code: equal, K: 435, Jf: 1}, // clone3
			syscall.SockFilter{Code: ret, K: 0x00050000 | uint32(syscall.ENOSYS)},
			syscall.SockFilter{Code: equal, K: syscall.SYS_CLONE, Jf: 6},
			syscall.SockFilter{Code: load, K: 20},
			syscall.SockFilter{Code: equal, K: 0, Jf: 4},
			syscall.SockFilter{Code: load, K: 16},
			syscall.SockFilter{Code: equal, K: threads, Jt: 1},
			syscall.SockFilter{Code: equal, K: threads | syscall.CLONE_SETTLS | syscall.CLONE_PARENT_SETTID | syscall.CLONE_CHILD_CLEARTID, Jf: 1},
			syscall.SockFilter{Code: ret, K: permit},
		)
	}
	filters = append(filters, syscall.SockFilter{Code: ret, K: deny})
	prog := syscall.SockFprog{Len: uint16(len(filters)), Filter: &filters[0]}
	if _, _, e := syscall.RawSyscall6(syscall.SYS_PRCTL, 38, 1, 0, 0, 0, 0); e != 0 {
		return e
	}
	_, _, e := syscall.RawSyscall(syscall.SYS_SECCOMP, 1, 0, uintptr(unsafe.Pointer(&prog)))
	runtime.KeepAlive(filters)
	if e != 0 {
		return e
	}
	return nil
}

// Match NG_GUEST_EXEC_VIEW in NG. The process stays blocked unless
// the supervisor pins this exact root and accepts the requested drop.
func (j *job) bindGuest() error {
	runtime.LockOSThread()
	ptr, err := syscall.BytePtrFromString(j.Root)
	if err != nil {
		return err
	}
	var volume *byte
	if j.Plan != "" {
		volume, err = syscall.BytePtrFromString(j.Plan)
		if err != nil {
			return err
		}
	}
	_, _, e := syscall.RawSyscall6(syscall.SYS_PRCTL, 0x4e474556, uintptr(unsafe.Pointer(ptr)),
		uintptr(j.Process.User.UID), uintptr(j.Process.User.GID), uintptr(j.Network), uintptr(unsafe.Pointer(volume)))
	runtime.KeepAlive(volume)
	runtime.KeepAlive(ptr)
	if e != 0 {
		return fmt.Errorf("guest execution view: %w", e)
	}
	return nil
}

// inetd owns the only listening socket. The image sees an ordinary
// connected stream on stdin/stdout and cannot open any other socket.
func (j *job) inetd() error {
	l, e := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: int(j.Port)})
	if e != nil {
		return e
	}
	defer l.Close()
	self, e := os.Executable()
	if e != nil {
		return e
	}
	if e = write(filepath.Join(j.Dir, "started"), []byte("1")); e != nil {
		return e
	}
	stop := make(chan os.Signal, 1)
	signal.Notify(stop, syscall.SIGTERM, syscall.SIGINT)
	defer signal.Stop(stop)
	go func() { <-stop; l.Close() }()
	slots := make(chan struct{}, 8)
	var wg sync.WaitGroup
	defer wg.Wait()
	for {
		c, err := l.AcceptTCP()
		if errors.Is(err, net.ErrClosed) {
			return nil
		}
		if err != nil {
			return err
		}
		select {
		case slots <- struct{}{}:
		default:
			c.Close()
			continue
		}
		f, err := c.File()
		c.Close()
		if err != nil {
			<-slots
			return err
		}
		child, err := os.StartProcess(self, []string{self, "__serve", j.Dir}, &os.ProcAttr{
			Files: []*os.File{f, f, os.Stderr}, Env: []string{"GOMAXPROCS=1"}})
		f.Close()
		if err != nil {
			<-slots
			return err
		}
		wg.Add(1)
		go func(p *os.Process) {
			defer wg.Done()
			defer func() { <-slots }()
			timer := time.AfterFunc(8*time.Second, func() { p.Kill() })
			state, err := p.Wait()
			timer.Stop()
			if err != nil || !state.Success() {
				fmt.Fprintln(os.Stderr, "service worker:", state, err)
			}
		}(child)
	}
}

func serve(dir string) error {
	var j job
	if e := load(filepath.Join(dir, "job.json"), &j); e != nil {
		return e
	}
	if j.Dir != dir || j.Port == 0 || j.PID != os.Getppid() || !j.alive() {
		return errors.New("invalid service job")
	}
	if e := os.Chdir(j.Root); e != nil {
		return e
	}
	if e := j.bindGuest(); e != nil {
		return e
	}
	if e := profile(j.Port, j.Writable, j.Network, j.Process.Terminal, j.Managed, false); e != nil {
		return e
	}
	return syscall.Exec(j.Entry, j.Process.Args, j.Process.Env)
}

func initJob(dir string) error {
	gate := os.NewFile(3, "activation")
	if gate == nil {
		return errors.New("missing activation pipe")
	}
	var token [1]byte
	_, e := io.ReadFull(gate, token[:])
	gate.Close()
	if e != nil || token[0] != 1 {
		return errors.New("process creation cancelled")
	}
	var j job
	if e = load(filepath.Join(dir, "job.json"), &j); e != nil {
		return e
	}
	if j.PID != os.Getpid() || j.Dir != dir {
		return errors.New("invalid process record")
	}
	deadline := time.Now().Add(30 * time.Second)
	for {
		if b, e := os.ReadFile(filepath.Join(dir, "start")); e == nil && string(b) == j.Born {
			break
		}
		if time.Now().After(deadline) {
			return errors.New("start timeout")
		}
		time.Sleep(5 * time.Millisecond)
	}
	if err := syscall.Close(4); err != nil {
		return err
	}
	mask := uint32(0022)
	if j.Process.User.Umask != nil {
		mask = *j.Process.User.Umask
		if mask > 0777 {
			return errors.New("invalid OCI umask")
		}
	}
	syscall.Umask(int(mask))
	if j.Port != 0 {
		return j.inetd()
	}
	if e = os.Chdir(filepath.Join(j.Root, j.Process.Cwd)); e != nil {
		return e
	}
	if e = j.bindGuest(); e != nil {
		return e
	}
	if e = write(filepath.Join(dir, "started"), []byte("1")); e != nil {
		return e
	}
	if e = profile(j.Port, j.Writable, j.Network, j.Process.Terminal, j.Managed, false); e != nil {
		return fmt.Errorf("install offline profile: %w", e)
	}
	e = syscall.Exec(j.Entry, j.Process.Args, j.Process.Env)
	_ = write(filepath.Join(dir, "failed"), []byte(e.Error()))
	return e
}
func (o options) run() error {
	switch o.cmd {
	case "features":
		fmt.Println("{\"ociVersionMin\":\"1.0.0\",\"ociVersionMax\":\"1.2.1\",\"annotations\":{\"dev.asl.ng.mode\":\"trusted-batch\"}}")
		return nil
	case "version":
		fmt.Println("ng-oci 0.1")
		return nil
	}
	if len(o.id) != 64 || strings.Trim(o.id, "0123456789abcdef") != "" || !filepath.IsAbs(o.root) {
		return errors.New("invalid Docker job ID or runtime directory")
	}
	if o.cmd == "create" {
		return o.create()
	}
	var j job
	if err := load(filepath.Join(o.path(), "job.json"), &j); err != nil {
		if o.cmd == "delete" && os.IsNotExist(err) {
			return nil
		}
		return err
	}
	if j.Dir != o.path() || j.ID != o.id {
		return errors.New("job record mismatch")
	}
	switch o.cmd {
	case "start":
		if !j.alive() {
			return errors.New("process exited before start")
		}
		if e := write(filepath.Join(j.Dir, "start"), []byte(j.Born)); e != nil {
			return e
		}
		// Cold starts can compete with another service compiling WASM.
		deadline := time.Now().Add(10 * time.Second)
		for time.Now().Before(deadline) {
			if _, e := os.Stat(filepath.Join(j.Dir, "started")); e == nil {
				return nil
			}
			if !j.alive() {
				return errors.New("process exited during activation")
			}
			time.Sleep(15 * time.Millisecond)
		}
		return errors.New("activation timeout")
	case "state":
		status := "stopped"
		if j.alive() {
			status = "created"
			if _, e := os.Stat(filepath.Join(j.Dir, "started")); e == nil {
				status = "running"
			}
		}
		return json.NewEncoder(os.Stdout).Encode(map[string]any{"ociVersion": "1.1.0", "id": j.ID, "status": status, "pid": j.PID, "bundle": j.Bundle})
	case "delete":
		if j.alive() {
			return errors.New("process still alive")
		}
		j.cleanup()
		return nil
	case "kill":
		signal := syscall.SIGTERM
		if len(o.args) > 0 {
			n, err := strconv.Atoi(o.args[0])
			if err != nil || n < 0 || n > 64 {
				return errors.New("numeric signal required")
			}
			signal = syscall.Signal(n)
		}
		if !j.alive() {
			return syscall.ESRCH
		}
		return syscall.Kill(j.PID, signal)
	}
	return errors.New("unsupported action: " + o.cmd)
}

// Resolve only private engine instances beneath the NG run directory.
func selectExecutor(bundle string) {
	const base = "/run/asl-docker/native."
	suffix, ok := strings.CutPrefix(bundle, base)
	if !ok {
		return
	}
	name, rest, ok := strings.Cut(suffix, "/")
	if !ok || len(name) != 8 || strings.Trim(name, "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ") != "" || !strings.HasPrefix(rest, "data/buildkit/executor/") {
		return
	}
	buildDir = base + name + "/data/buildkit/executor/"
	stepJournal = base + name + "/build-steps"
}

func main() {
	if len(os.Args) == 4 && os.Args[1] == "__step" {
		selectExecutor(os.Args[3])
		if buildDir+os.Args[2] != os.Args[3] {
			os.Exit(126)
		}
		o := options{cmd: "run", id: os.Args[2], bundle: buildDir + os.Args[2]}
		if !o.buildStep() {
			os.Exit(126)
		}
		if err := o.runStep(); err != nil {
			fmt.Fprintln(os.Stderr, "NG build job:", err)
			os.Exit(126)
		}
		return
	}
	if len(os.Args) == 3 && os.Args[1] == "__publish" {
		if publishJob(os.Args[2]) != nil {
			os.Exit(126)
		}
		return
	}
	if len(os.Args) == 3 && os.Args[1] == "__serve" {
		if err := serve(os.Args[2]); err != nil {
			fmt.Fprintln(os.Stderr, "service:", err)
			os.Exit(126)
		}
		return
	}
	if len(os.Args) == 3 && os.Args[1] == "__init" {
		if err := initJob(os.Args[2]); err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(126)
		}
		return
	}
	o := parse(os.Args[1:])
	if filepath.Base(os.Args[0]) == "runc" {
		selectExecutor(o.bundle)
		if o.buildStep() {
			if err := o.superviseStep(); err != nil {
				if state, ok := err.(*stepExit); ok {
					if code := state.ExitCode(); code > 0 {
						os.Exit(code)
					}
					if w, ok := state.Sys().(syscall.WaitStatus); ok && w.Signaled() {
						os.Exit(128 + int(w.Signal()))
					}
				}
				fmt.Fprintln(os.Stderr, "NG build:", err)
				os.Exit(1)
			}
			return
		}
		if err := syscall.Exec("/usr/local/bin/runc", os.Args, os.Environ()); err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
	}
	if e := o.run(); e != nil {
		if filepath.IsAbs(o.log) {
			if f, err := os.OpenFile(o.log, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0600); err == nil {
				json.NewEncoder(f).Encode(map[string]string{"level": "error", "time": time.Now().Format(time.RFC3339Nano), "msg": e.Error()})
				f.Close()
			}
		}
		fmt.Fprintln(os.Stderr, "ng-oci:", e)
		os.Exit(1)
	}
}
