package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"sync"
	"syscall"
	"time"
)

func normalizePools(in ipam, v6 bool) (ipam, error) {
	if in.Driver != "" && in.Driver != "default" || len(in.Config) > 8 {
		return ipam{}, errors.New("unsupported IPAM driver or pool count")
	}
	var out ipam
	out.Driver = "default"
	has4, has6 := false, false
	for _, c := range in.Config {
		p, _ := netip.ParsePrefix(c.Subnet)
		if p.Addr().Is6() {
			has6 = true
		} else {
			has4 = true
		}
	}
	if !has4 {
		in.Config = append(in.Config, pool{})
	}
	if v6 && !has6 {
		for n := 1; n <= 65535; n++ {
			p := netip.MustParsePrefix(fmt.Sprintf("fd42:6173:6c:%x::/64", n))
			if !overlaps(p) {
				in.Config = append(in.Config, pool{Subnet: p.String()})
				break
			}
		}
	}
	if len(in.Config) > 8 {
		return ipam{}, errors.New("too many address pools")
	}
	for _, c := range in.Config {
		if c.Subnet == "" {
			for n := 0; n < 14*256; n++ {
				p := netip.MustParsePrefix(fmt.Sprintf("172.%d.%d.0/24", 18+n/256, n%256))
				if !overlaps(p) {
					c.Subnet = p.String()
					break
				}
			}
		}
		p, e := netip.ParsePrefix(c.Subnet)
		if e != nil || p != p.Masked() || p.Addr().Is4In6() || p.Addr().IsLoopback() || p.Addr().IsMulticast() || p.Addr().IsUnspecified() || p.Bits() < 8 || p.Bits() > p.Addr().BitLen()-2 || p.Addr().Is6() && !v6 {
			return ipam{}, errors.New("invalid bridge subnet")
		}
		if overlaps(p) {
			return ipam{}, errors.New("overlapping address pool")
		}
		for _, prev := range out.Config {
			if p.Overlaps(netip.MustParsePrefix(prev.Subnet)) {
				return ipam{}, errors.New("overlap within network")
			}
		}
		if c.Gateway == "" {
			c.Gateway = p.Addr().Next().String()
		}
		gw, err := netip.ParseAddr(c.Gateway)
		if err != nil || !usable(p, gw) {
			return ipam{}, errors.New("invalid gateway")
		}
		if c.IPRange != "" {
			r, e := netip.ParsePrefix(c.IPRange)
			if e != nil || r != r.Masked() || r.Bits() < p.Bits() || !p.Contains(r.Addr()) {
				return ipam{}, errors.New("invalid allocation range")
			}
		}
		seen := map[netip.Addr]bool{gw: true}
		for _, raw := range c.AuxiliaryAddresses {
			a, e := netip.ParseAddr(raw)
			if e != nil || !usable(p, a) || seen[a] {
				return ipam{}, errors.New("invalid auxiliary address")
			}
			seen[a] = true
		}
		out.Config = append(out.Config, c)
	}
	return out, nil
}
func overlaps(p netip.Prefix) bool {
	for _, b := range groups {
		for _, cfg := range b.IPAM.Config {
			q, _ := netip.ParsePrefix(cfg.Subnet)
			if p.Overlaps(q) {
				return true
			}
		}
	}
	return false
}
func allocate(b bridge, requested string, six bool) (string, error) {
	used := map[netip.Addr]bool{}
	for _, m := range members {
		if link, ok := m.links[b.Id]; ok {
			raw := link.IP
			if six {
				raw = link.IP6
			}
			if ip, e := netip.ParseAddr(raw); e == nil {
				used[ip] = true
			}
		}
	}
	for _, cfg := range b.IPAM.Config {
		p, err := netip.ParsePrefix(cfg.Subnet)
		if err != nil || p.Addr().Is6() != six {
			continue
		}
		used[netip.MustParseAddr(cfg.Gateway)] = true
		for _, ip := range cfg.AuxiliaryAddresses {
			used[netip.MustParseAddr(ip)] = true
		}
		if requested != "" {
			a, e := netip.ParseAddr(requested)
			if e == nil && usable(p, a) && !used[a] {
				return a.String(), nil
			}
			continue
		}
		r := p
		if cfg.IPRange != "" {
			r = netip.MustParsePrefix(cfg.IPRange)
		}
		for a := r.Addr(); r.Contains(a); a = a.Next() {
			if usable(p, a) && !used[a] {
				return a.String(), nil
			}
		}
	}
	return "", errors.New("address unavailable, reserved or outside network")
}
func metadata(b bridge, ip string) (int, string) {
	a, e := netip.ParseAddr(ip)
	if e == nil {
		for _, c := range b.IPAM.Config {
			p, _ := netip.ParsePrefix(c.Subnet)
			if p.Contains(a) {
				return p.Bits(), c.Gateway
			}
		}
	}
	return 0, ""
}

// Docker owns the container directory and removes its overrides on rm.
func (m *member) overrides() string {
	return filepath.Join("/var/lib/asl-docker/engine/containers", m.ID, "ng-links.json")
}
func (m *member) save() error {
	path := m.overrides()
	data, e := json.Marshal(m.links)
	if e != nil {
		return e
	}
	if e = os.WriteFile(path+".tmp", data, 0600); e != nil {
		return e
	}
	return os.Rename(path+".tmp", path)
}
func (m *member) restore() error {
	raw, e := os.ReadFile(m.overrides())
	if os.IsNotExist(e) {
		for id, names := range m.Groups {
			if e := m.dual(id, m.Requested[id], m.Requested[id+"/6"], names); e != nil {
				return e
			}
		}
		return nil
	}
	if e != nil {
		return e
	}
	var links map[string]attachment
	if e = json.Unmarshal(raw, &links); e != nil {
		return e
	}
	for id, l := range links {
		if id != "" {
			if _, ok := groups[id]; !ok {
				continue
			}
		}
		if err := m.dual(id, l.Static4, l.Static6, l.Aliases); err != nil {
			return err
		}
	}
	return nil
}

type flowKey struct {
	src, dst, network string
	port              uint16
	six               bool
}
type relay struct {
	tcp         net.Listener
	udp         *net.UDPConn
	lock        sync.Mutex
	closed      bool
	conns       map[net.Conn]bool
	target      string
	native6     []string
	replyPrefix string
}

var flows = map[flowKey]*relay{}
var draining = map[*relay]flowKey{}

func linked(k flowKey) bool {
	src, dst := members[k.src], members[k.dst]
	if src == nil || dst == nil {
		return false
	}
	if k.network == "::1" {
		return true
	}
	_, a := src.links[k.network]
	_, b := dst.links[k.network]
	return a && b
}

// Listener close stops new traffic. Accepted TCP streams live until EOF
// or until an endpoint leaves this network.
func (r *relay) retire(k flowKey) {
	r.lock.Lock()
	defer r.lock.Unlock()
	r.closed = true
	r.tcp.Close()
	r.udp.Close()
	for c := range r.conns {
		if _, ok := c.(*net.TCPConn); ok {
			draining[r] = k
		} else {
			c.Close()
		}
	}
}

func (r *relay) track(c net.Conn) bool {
	r.lock.Lock()
	defer r.lock.Unlock()
	if r.closed || len(r.conns) >= 256 {
		c.Close()
		return false
	}
	r.conns[c] = true
	return true
}
func (r *relay) drop(c net.Conn) {
	r.lock.Lock()
	delete(r.conns, c)
	done := r.closed && len(r.conns) == 0
	r.lock.Unlock()
	c.Close()
	if done {
		mu.Lock()
		delete(draining, r)
		mu.Unlock()
	}
}
func (r *relay) stop() {
	r.lock.Lock()
	defer r.lock.Unlock()
	r.closed = true
	r.tcp.Close()
	r.udp.Close()
	for c := range r.conns {
		if t, ok := c.(*net.TCPConn); ok {
			t.SetLinger(0)
		}
		c.Close()
	}
}
func (r *relay) stream(c net.Conn) {
	defer r.drop(c)
	var b net.Conn
	var e error
	for _, addr := range r.native6 {
		b, e = net.DialTimeout("tcp6", addr, 2*time.Second)
		if e == nil {
			break
		}
		if !errors.Is(e, syscall.ECONNREFUSED) {
			return
		}
	}
	if b == nil {
		if r.target == "" {
			return
		}
		b, e = net.DialTimeout("tcp4", r.target, 2*time.Second)
	}
	if e != nil || !r.track(b) {
		return
	}
	defer r.drop(b)
	done := make(chan struct{})
	go func() { io.Copy(b, c); b.(*net.TCPConn).CloseWrite(); close(done) }()
	io.Copy(c, b)
	c.(*net.TCPConn).CloseWrite()
	<-done
}

// Connected UDP relays have a distinct return port per client. Only
// that port is eligible for sendto from the destination container.
func (r *relay) dialPacket() (net.Conn, string, error) {
	for _, addr := range r.native6 {
		test, e := net.ListenPacket("udp6", addr)
		if e == nil {
			test.Close()
			continue
		}
		if !errors.Is(e, syscall.EADDRINUSE) {
			return nil, "", e
		}
		c, e := net.Dial("udp6", addr)
		if e != nil {
			return nil, "", e
		}
		path := fmt.Sprintf("%s%d", r.replyPrefix, c.LocalAddr().(*net.UDPAddr).Port)
		f, e := os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
		if e != nil {
			c.Close()
			return nil, "", e
		}
		f.Close()
		return c, path, nil
	}
	if r.target == "" {
		return nil, "", syscall.ECONNREFUSED
	}
	c, e := net.Dial("udp4", r.target)
	return c, "", e
}
func (r *relay) packets() {
	var lock sync.Mutex
	peers := map[netip.AddrPort]net.Conn{}
	data := make([]byte, 65535)
	for {
		n, addr, e := r.udp.ReadFromUDPAddrPort(data)
		if e != nil {
			return
		}
		lock.Lock()
		c := peers[addr]
		if c == nil {
			var marker string
			c, marker, e = r.dialPacket()
			if e != nil || !r.track(c) {
				if marker != "" {
					os.Remove(marker)
				}
				lock.Unlock()
				continue
			}
			peers[addr] = c
			go func() {
				if marker != "" {
					defer os.Remove(marker)
				}
				defer func() { lock.Lock(); delete(peers, addr); lock.Unlock(); r.drop(c) }()
				buf := make([]byte, 65535)
				for {
					n, e := c.Read(buf)
					if e != nil {
						return
					}
					r.udp.WriteToUDPAddrPort(buf[:n], addr)
				}
			}()
		}
		c.SetReadDeadline(time.Now().Add(30 * time.Second))
		c.Write(data[:n])
		lock.Unlock()
	}
}
func routePort(k flowKey, target string, active map[flowKey]bool, native ...int) (int, error) {
	active[k] = true
	if r := flows[k]; r != nil && (len(native) == 0 || r.native6[0] == fmt.Sprintf("[::1]:%d", native[0])) {
		return r.udp.LocalAddr().(*net.UDPAddr).Port, nil
	}
	family, host := "4", "127.0.0.1:0"
	if k.six {
		family, host = "6", "[::1]:0"
	}
	for i := 0; i < 8; i++ {
		l, e := net.Listen("tcp"+family, host)
		if e != nil {
			return 0, e
		}
		u, e := net.ListenPacket("udp"+family, l.Addr().String())
		if e != nil {
			l.Close()
			continue
		}
		r := &relay{tcp: l, udp: u.(*net.UDPConn), target: target, conns: map[net.Conn]bool{}}
		if k.six {
			dst := members[k.dst]
			r.replyPrefix = filepath.Join(filepath.Dir(dst.view()), fmt.Sprintf(".reply-%d-", dst.udp.LocalAddr().(*net.UDPAddr).Port))
		}
		for _, port := range native {
			r.native6 = append(r.native6, fmt.Sprintf("[::1]:%d", port))
		}
		if old := flows[k]; old != nil {
			old.stop()
		}
		flows[k] = r
		go func() {
			for {
				c, e := l.Accept()
				if e != nil {
					return
				}
				if r.track(c) {
					go r.stream(c)
				}
			}
		}()
		go r.packets()
		return l.Addr().(*net.TCPAddr).Port, nil
	}
	return 0, errors.New("cannot allocate peer relay")
}
