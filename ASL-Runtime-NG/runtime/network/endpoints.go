package main

import (
	"crypto/sha256"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"
)

type pool struct {
	Subnet, Gateway    string
	IPRange            string
	AuxiliaryAddresses map[string]string
}
type ipam struct {
	Driver string
	Config []pool
}

func num(ip netip.Addr) uint32 { a := ip.As4(); return binary.BigEndian.Uint32(a[:]) }
func address(n uint32) netip.Addr {
	return netip.AddrFrom4([4]byte{byte(n >> 24), byte(n >> 16), byte(n >> 8), byte(n)})
}
func prefix(b bridge) netip.Prefix {
	if len(b.IPAM.Config) == 0 {
		return netip.Prefix{}
	}
	p, _ := netip.ParsePrefix(b.IPAM.Config[0].Subnet)
	return p
}
func createPool(in ipam) (ipam, error) { return normalizePools(in, false) }
func usable(p netip.Prefix, a netip.Addr) bool {
	return p.Contains(a) && a != p.Addr() && (a.Is6() || p.Contains(a.Next()))
}

type attachment struct {
	IP, IP6, Static4, Static6 string
	Aliases                   []string
}
type member struct {
	Build     bool
	ID, Name  string
	Backend   uint32
	Ports     map[uint16]uint16
	Groups    map[string][]string
	Requested map[string]string
	links     map[string]attachment
	reserved  map[uint16]bool
	listen6   map[netip.AddrPort]int
	udp       *net.UDPConn
	tcp       net.Listener
}

var members = map[string]*member{}

func (m *member) attach(key, ip string, names []string) error { return m.dual(key, ip, "", names) }
func (m *member) dual(key, ip, ip6 string, names []string) error {
	if _, ok := m.links[key]; ok {
		return errors.New("endpoint already connected")
	}
	if len(m.links) >= 8 {
		return errors.New("network limit reached")
	}
	for _, s := range names {
		if !valid.MatchString(s) {
			return errors.New("invalid alias")
		}
	}
	if key == "" {
		m.links[key] = attachment{IP: address(m.Backend).String(), Aliases: names}
		return nil
	}
	b, ok := groups[key]
	if !ok {
		return errors.New("unknown network")
	}
	b.Id = key
	v4, e := allocate(b, ip, false)
	if e != nil {
		return e
	}
	var v6 string
	if b.EnableIPv6 {
		v6, e = allocate(b, ip6, true)
		if e != nil {
			return e
		}
	} else if ip6 != "" {
		return errors.New("IPv6 disabled")
	}
	m.links[key] = attachment{IP: v4, IP6: v6, Static4: ip, Static6: ip6, Aliases: names}
	return nil
}
func (m *member) view() string {
	return fmt.Sprintf("/var/lib/asl-docker/engine/ng-live/%x/routes", sha256.Sum256([]byte("view-"+m.ID)))
}
func (m *member) each(fn func(*member, attachment, string)) {
	for key := range m.links {
		for _, peer := range members {
			if link, ok := peer.links[key]; ok {
				fn(peer, link, peer.Name)
				for _, name := range link.Aliases {
					if name != peer.Name {
						fn(peer, link, name)
					}
				}
			}
		}
	}
}

// Keep the backend stable across route refreshes and live network changes.
func (m *member) backend6(addr string, guest uint16) (int, error) {
	if m.listen6 == nil {
		m.listen6 = map[netip.AddrPort]int{}
	}
	key := netip.AddrPortFrom(netip.MustParseAddr(addr), guest)
	if port := m.listen6[key]; port != 0 {
		return port, nil
	}
	for i := 0; i < 16; i++ {
		l, e := net.Listen("tcp6", "[::1]:0")
		if e != nil {
			return 0, e
		}
		port := l.Addr().(*net.TCPAddr).Port
		l.Close()
		used := false
		for _, peer := range members {
			for _, p := range peer.listen6 {
				if p == port {
					used = true
				}
			}
		}
		if !used {
			m.listen6[key] = port
			return port, nil
		}
	}
	return 0, errors.New("no IPv6 backend port")
}
func refresh() error {
	active := map[flowKey]bool{}
	for _, m := range members {
		var buf strings.Builder
		fmt.Fprintf(&buf, "D %d\n", m.udp.LocalAddr().(*net.UDPAddr).Port)
		for guest, back := range m.Ports {
			fmt.Fprintf(&buf, "B %d %d %d\n", m.Backend, guest, back)
		}
		subnets, prefixes6 := 0, 0
		for _, b := range groups {
			for _, cfg := range b.IPAM.Config {
				p, _ := netip.ParsePrefix(cfg.Subnet)
				if p.IsValid() && p.Addr().Is6() {
					prefixes6++
					if prefixes6 > 64 {
						return errors.New("too many IPv6 pools")
					}
					fmt.Fprintf(&buf, "P %s %d\n", p.Masked().Addr(), p.Bits())
				}
				if p.IsValid() && p.Addr().Is4() {
					subnets++
					if subnets > 64 {
						return errors.New("too many IPv4 pools")
					}
					fmt.Fprintf(&buf, "S %d %d\n", num(p.Addr()), ^uint32(0)<<(32-p.Bits()))
				}
			}
		}
		for id := range m.links {
			for _, peer := range members {
				a, ok := peer.links[id]
				if !ok {
					continue
				}
				names := append([]string{peer.Name}, a.Aliases...)
				ip := num(netip.MustParseAddr(a.IP))
				for _, name := range names {
					fmt.Fprintf(&buf, "R %d 2130706433 0 0 %s\n", ip, name)
					if a.IP6 != "" {
						fmt.Fprintf(&buf, "6 %s 0 0 %s\n", a.IP6, name)
					}
				}
				for guest, back := range peer.Ports {
					target := fmt.Sprintf("%s:%d", address(peer.Backend), back)
					k := flowKey{m.ID, peer.ID, id, guest, false}
					port, e := routePort(k, target, active)
					if e != nil {
						return e
					}
					fmt.Fprintf(&buf, "R %d 2130706433 %d %d %s\n", ip, guest, port, peer.Name)
					if a.IP6 != "" {
						k.six = true
						v6, e := peer.backend6(a.IP6, guest)
						if e != nil {
							return e
						}
						wildcard, e := peer.backend6("::", guest)
						if e != nil {
							return e
						}
						if m == peer {
							local, e := peer.backend6("::1", guest)
							if e != nil {
								return e
							}
							self, e := routePort(flowKey{m.ID, m.ID, "::1", guest, true}, "", active, local, wildcard)
							if e != nil {
								return e
							}
							fmt.Fprintf(&buf, "L %s %d %d %d %d %d\n", a.IP6, guest, v6, wildcard, local, self)
						}
						port, e = routePort(k, target, active, v6, wildcard)
						if e != nil {
							return e
						}
						if m == peer {
							fmt.Fprintf(&buf, "W %d %d\n", guest, port)
						}
						fmt.Fprintf(&buf, "6 %s %d %d %s\n", a.IP6, guest, port, peer.Name)
					}
				}
			}
		}
		// An IPv4-only bridge still has an IPv6 loopback interface. Keep
		// wildcard listeners private to this member without advertising AAAA.
		has6 := false
		for _, link := range m.links {
			if link.IP6 != "" {
				has6 = true
				break
			}
		}
		if !has6 {
			for guest := range m.Ports {
				any, e := m.backend6("::", guest)
				if e != nil {
					return e
				}
				local, e := m.backend6("::1", guest)
				if e != nil {
					return e
				}
				self, e := routePort(flowKey{m.ID, m.ID, "::1", guest, true}, "", active, local, any)
				if e != nil {
					return e
				}
				fmt.Fprintf(&buf, "L ::1 %d %d %d %d %d\n", guest, local, any, local, self)
			}
		}
		if buf.Len() > 8<<20 {
			return errors.New("route table full")
		}
		path := m.view()
		next := filepath.Join(filepath.Dir(path), ".next")
		if err := os.WriteFile(next, []byte(buf.String()), 0600); err != nil {
			return err
		}
		if err := os.Rename(next, path); err != nil {
			return err
		}
	}
	for r, k := range draining {
		if !linked(k) {
			r.stop()
			delete(draining, r)
		}
	}
	for k, r := range flows {
		if !active[k] {
			if linked(k) {
				r.retire(k)
			} else {
				r.stop()
			}
			delete(flows, k)
		}
	}
	return nil
}
func (m *member) inspect(ns obj) {
	links := obj{}
	for key, a := range m.links {
		b, ok := groups[key]
		if !ok {
			continue
		}
		bits, gw := metadata(b, a.IP)
		bits6, gw6 := metadata(b, a.IP6)
		links[b.Name] = obj{"GlobalIPv6Address": a.IP6, "GlobalIPv6PrefixLen": bits6, "IPv6Gateway": gw6, "NetworkID": key, "IPAddress": a.IP, "IPPrefixLen": bits, "Gateway": gw, "Aliases": a.Aliases}
	}
	ns["Networks"] = links
}
func change(w http.ResponseWriter, r *http.Request, b bridge, op string) {
	var req struct {
		Container      string
		EndpointConfig struct {
			Aliases    []string
			IPAMConfig struct{ IPv4Address, IPv6Address string }
		}
	}
	if json.NewDecoder(io.LimitReader(r.Body, 1<<20)).Decode(&req) != nil {
		reject(w, 400, "invalid endpoint request")
		return
	}
	var m *member
	for id, v := range members {
		if req.Container == v.Name || id == req.Container || len(req.Container) >= 12 && strings.HasPrefix(id, req.Container) {
			m = v
			break
		}
	}
	if m == nil {
		reject(w, 404, "no such running NG container")
		return
	}
	old, found := m.links[b.Id]
	if op == "connect" {
		if e := m.dual(b.Id, req.EndpointConfig.IPAMConfig.IPv4Address, req.EndpointConfig.IPAMConfig.IPv6Address, req.EndpointConfig.Aliases); e != nil {
			reject(w, 409, e.Error())
			return
		}
	} else {
		if !found {
			reject(w, 404, "endpoint is not connected")
			return
		}
		delete(m.links, b.Id)
	}
	if err := func() error {
		if e := refresh(); e != nil {
			return e
		}
		return m.save()
	}(); err != nil {
		if found {
			m.links[b.Id] = old
		} else {
			delete(m.links, b.Id)
		}
		refresh()
		reject(w, 500, err.Error())
		return
	}
	w.Header().Set("Content-Type", "application/json")
	io.WriteString(w, "{}")
}
func register(m *member) error {
	mu.Lock()
	defer mu.Unlock()
	if len(m.Groups) == 0 || len(m.Groups) > 8 || !idFormat.MatchString(m.ID) || !valid.MatchString(m.Name) || m.Backend>>24 != 127 || members[m.ID] != nil {
		return errors.New("invalid or duplicate endpoint")
	}
	for _, v := range members {
		if v.Backend == m.Backend {
			return errors.New("backend collision")
		}
	}
	// A previous gateway can have died before retiring temporary
	// reply grants. No other live lease may own this view at registration.
	dir := filepath.Dir(m.view())
	entries, err := os.ReadDir(dir)
	if err != nil {
		return err
	}
	for _, entry := range entries {
		name := entry.Name()
		if strings.HasPrefix(name, ".drop-") || strings.HasPrefix(name, ".reply-") || strings.HasPrefix(name, ".bind-") {
			if err := os.Remove(filepath.Join(dir, name)); err != nil {
				return err
			}
		}
	}
	m.reserved = map[uint16]bool{}
	for g := range m.Ports {
		m.reserved[g] = true
	}
	m.links = map[string]attachment{}
	if err := m.restore(); err != nil {
		return err
	}
	members[m.ID] = m
	if err := refresh(); err != nil {
		delete(members, m.ID)
		refresh()
		return err
	}
	return nil
}

// Watch only the private directory pinned by the supervisor. The gateway
// chooses the backend, so a request cannot supply a host destination.
func (m *member) discover() {
	mu.Lock()
	defer mu.Unlock()
	if members[m.ID] != m {
		return
	}
	dir := filepath.Dir(m.view())
	entries, _ := os.ReadDir(dir)
	for _, item := range entries {
		name := item.Name()
		drop := strings.HasPrefix(name, ".drop-")
		if !drop && !strings.HasPrefix(name, ".bind-") {
			continue
		}
		n, e := strconv.ParseUint(name[6:], 10, 16)
		if e != nil || n == 0 {
			continue
		}
		g := uint16(n)
		if members[m.ID] == m && drop && !m.reserved[g] {
			delete(m.Ports, g)
			for key := range m.listen6 {
				if key.Port() == g {
					delete(m.listen6, key)
				}
			}
			refresh()
		} else if members[m.ID] == m && !drop && m.Ports[g] == 0 && len(m.Ports) < 65536-1024 {
			if m.Ports == nil {
				m.Ports = map[uint16]uint16{}
			}
			h := g
			if h < 1024 {
				h += 64000
			}
			for {
				used := false
				for _, p := range m.Ports {
					if p == h {
						used = true
						break
					}
				}
				if !used {
					break
				}
				h++
				if h < 1024 {
					h = 1024
				}
			}
			m.Ports[g] = h
			if refresh() != nil {
				delete(m.Ports, g)
				refresh()
			}
		}
		os.Remove(filepath.Join(dir, name))
	}
}
func (m *member) watchBinds() func() {
	fd, e := syscall.InotifyInit1(syscall.IN_NONBLOCK | syscall.IN_CLOEXEC)
	if e == nil {
		if _, e = syscall.InotifyAddWatch(fd, filepath.Dir(m.view()), syscall.IN_CREATE); e == nil {
			f := os.NewFile(uintptr(fd), "bind-watch")
			go func() {
				buf := make([]byte, 4096)
				for {
					n, e := f.Read(buf)
					if e != nil {
						return
					}
					if strings.Contains(string(buf[:n]), ".bind-") || strings.Contains(string(buf[:n]), ".drop-") {
						m.discover()
					}
				}
			}()
			return func() { f.Close() }
		}
		syscall.Close(fd)
	}
	done := make(chan struct{})
	go func() {
		timer := time.NewTicker(50 * time.Millisecond)
		defer timer.Stop()
		for {
			select {
			case <-done:
				return
			case <-timer.C:
				m.discover()
			}
		}
	}()
	return func() { close(done) }
}
func handleLease(c net.Conn) {
	defer c.Close()
	var m member
	c.SetReadDeadline(time.Now().Add(5 * time.Second))
	if json.NewDecoder(io.LimitReader(c, 1<<20)).Decode(&m) != nil {
		return
	}
	c.SetReadDeadline(time.Time{})
	var err error
	for n := 0; n < 8; n++ {
		m.udp, err = net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
		if err != nil {
			break
		}
		m.tcp, err = net.Listen("tcp4", m.udp.LocalAddr().String())
		if err == nil {
			break
		}
		m.udp.Close()
	}
	if err != nil {
		json.NewEncoder(c).Encode(err.Error())
		return
	}
	defer m.udp.Close()
	defer m.tcp.Close()
	if err = register(&m); err != nil {
		json.NewEncoder(c).Encode(err.Error())
		return
	}
	defer func() {
		mu.Lock()
		defer mu.Unlock()
		delete(members, m.ID)
		os.Remove(m.view())
		if m.Build {
			os.Remove(filepath.Dir(m.view()))
		}
		refresh()
	}()
	defer m.watchBinds()()
	go m.serveDNS()
	if json.NewEncoder(c).Encode("") == nil {
		io.Copy(io.Discard, c)
	}
}

// Accept one uncompressed question. Local A records have zero TTL so
// detached endpoints disappear on the next lookup.
func (m *member) answer(q []byte) []byte {
	if len(q) < 17 || q[2]&0xf8 != 0 || binary.BigEndian.Uint16(q[4:]) != 1 {
		return nil
	}
	pos := 12
	var labels []string
	for {
		if pos >= len(q) || pos > 266 {
			return nil
		}
		n := int(q[pos])
		pos++
		if n == 0 {
			break
		}
		if n > 63 || pos+n > len(q) {
			return nil
		}
		labels = append(labels, string(q[pos:pos+n]))
		pos += n
	}
	if pos+4 > len(q) || binary.BigEndian.Uint16(q[pos+2:]) != 1 {
		return nil
	}
	name := strings.Join(labels, ".")
	qt := binary.BigEndian.Uint16(q[pos:])
	reply := append([]byte{}, q[:pos+4]...)
	reply[2] = 0x80 | q[2]&1
	reply[3] = 0x80
	for i := 6; i < 12; i++ {
		reply[i] = 0
	}
	mu.Lock()
	ips := map[string]bool{}
	m.each(func(_ *member, a attachment, alias string) {
		if strings.EqualFold(name, alias) {
			ips[a.IP] = true
			if a.IP6 != "" {
				ips[a.IP6] = true
			}
		}
	})
	mu.Unlock()
	if len(ips) > 0 {
		if qt == 1 || qt == 28 || qt == 255 {
			for ip := range ips {
				a := netip.MustParseAddr(ip)
				kind := byte(1)
				if a.Is6() {
					kind = 28
				}
				if qt != 255 && uint16(kind) != qt {
					continue
				}
				if len(reply)+12+len(a.AsSlice()) > 512 {
					reply[2] |= 2
					break
				}
				reply = append(reply, 0xc0, 12, 0, kind, 0, 1, 0, 0, 0, 0, 0, byte(len(a.AsSlice())))
				reply = append(reply, a.AsSlice()...)
				reply[7]++
			}
		}
		return reply
	}
	if len(labels) < 2 {
		reply[3] |= 3
		return reply
	}
	// The guest namespace supplies upstream servers via resolv.conf.
	data, _ := os.ReadFile("/etc/resolv.conf")
	for _, line := range strings.Split(string(data), "\n") {
		f := strings.Fields(line)
		if len(f) < 2 || f[0] != "nameserver" {
			continue
		}
		ip := net.ParseIP(f[1]).To4()
		if ip == nil || ip.IsLoopback() {
			continue
		}
		c, e := net.DialTimeout("udp4", ip.String()+":53", time.Second)
		if e != nil {
			continue
		}
		c.SetDeadline(time.Now().Add(2 * time.Second))
		_, e = c.Write(q)
		buf := make([]byte, 4096)
		n := 0
		if e == nil {
			n, e = c.Read(buf)
		}
		c.Close()
		if e == nil && n >= 12 && buf[0] == q[0] && buf[1] == q[1] && buf[2]&128 != 0 {
			return buf[:n]
		}
	}
	reply[3] |= 2
	return reply
}
func (m *member) serveDNS() {
	slots := make(chan struct{}, 32)
	go func() {
		for {
			conn, e := m.tcp.Accept()
			if e != nil {
				return
			}
			select {
			case slots <- struct{}{}:
			default:
				conn.Close()
				continue
			}
			go func() {
				defer func() { conn.Close(); <-slots }()
				conn.SetDeadline(time.Now().Add(4 * time.Second))
				var size uint16
				if binary.Read(conn, binary.BigEndian, &size) != nil || size > 4096 {
					return
				}
				q := make([]byte, size)
				if _, err := io.ReadFull(conn, q); err != nil {
					return
				}
				if a := m.answer(q); len(a) > 0 {
					binary.Write(conn, binary.BigEndian, uint16(len(a)))
					conn.Write(a)
				}
			}()
		}
	}()
	for {
		buf := make([]byte, 4096)
		n, from, e := m.udp.ReadFromUDP(buf)
		if e != nil {
			return
		}
		select {
		case slots <- struct{}{}:
		default:
			continue
		}
		go func() {
			defer func() { <-slots }()
			if n == 3 && from.IP.IsLoopback() && string(buf[:n]) == "NGP" {
				m.discover()
				return
			}
			if a := m.answer(buf[:n]); len(a) > 0 {
				m.udp.WriteToUDP(a, from)
			}
		}()
	}
}
