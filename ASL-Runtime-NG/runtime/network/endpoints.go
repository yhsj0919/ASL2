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
	"strings"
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
func createPool(in ipam) (ipam, error) {
	bad := errors.New("expected one non-overlapping IPv4 subnet /8 through /30 and usable gateway")
	if len(in.Config) > 1 || in.Driver != "" && in.Driver != "default" {
		return ipam{}, bad
	}
	var cfg pool
	if len(in.Config) > 0 {
		cfg = in.Config[0]
	}
	for n := 0; n < 14*256; n++ {
		raw := cfg.Subnet
		if raw == "" {
			raw = fmt.Sprintf("172.%d.%d.0/24", 18+n/256, n)
		}
		p, e := netip.ParsePrefix(raw)
		if e != nil || !p.Addr().Is4() || p != p.Masked() || p.Bits() < 8 || p.Bits() > 30 || p.Addr().IsLoopback() || p.Addr().IsMulticast() || p.Addr().IsUnspecified() {
			return ipam{}, bad
		}
		overlap := false
		for _, b := range groups {
			if prefix(b).Overlaps(p) {
				overlap = true
				break
			}
		}
		if overlap {
			if cfg.Subnet != "" {
				return ipam{}, bad
			}
			continue
		}
		if cfg.Gateway == "" {
			cfg.Gateway = p.Addr().Next().String()
		}
		gw, e := netip.ParseAddr(cfg.Gateway)
		if e != nil || !usable(p, gw) {
			return ipam{}, bad
		}
		if cfg.IPRange != "" {
			r, err := netip.ParsePrefix(cfg.IPRange)
			if err != nil || r != r.Masked() || !p.Contains(r.Addr()) || r.Bits() < p.Bits() {
				return ipam{}, errors.New("invalid IPv4 allocation range")
			}
		}
		reserved := map[string]bool{cfg.Gateway: true}
		for _, raw := range cfg.AuxiliaryAddresses {
			a, e := netip.ParseAddr(raw)
			if e != nil || !usable(p, a) || reserved[raw] {
				return ipam{}, errors.New("invalid or duplicate auxiliary address")
			}
			reserved[raw] = true
		}
		cfg.Subnet = p.String()
		return ipam{"default", []pool{cfg}}, nil
	}
	return ipam{}, bad
}
func usable(p netip.Prefix, a netip.Addr) bool {
	return p.Contains(a) && a != p.Addr() && p.Contains(a.Next())
}

type attachment struct {
	IP      string
	Aliases []string
}
type member struct {
	ID, Name  string
	Backend   uint32
	Ports     map[uint16]uint16
	Groups    map[string][]string
	Requested map[string]string
	links     map[string]attachment
	udp       *net.UDPConn
	tcp       net.Listener
}

var members = map[string]*member{}

func (m *member) attach(key, ip string, names []string) error {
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
		m.links[key] = attachment{address(m.Backend).String(), names}
		return nil
	}
	b, ok := groups[key]
	if !ok {
		return errors.New("unknown network")
	}
	p := prefix(b)
	if !p.IsValid() {
		return errors.New("network missing IPv4 pool")
	}
	cfg := b.IPAM.Config[0]
	used := map[string]bool{cfg.Gateway: true}
	for _, a := range cfg.AuxiliaryAddresses {
		used[a] = true
	}
	for _, peer := range members {
		if link, ok := peer.links[key]; ok {
			used[link.IP] = true
		}
	}
	if ip == "" {
		r := p
		if cfg.IPRange != "" {
			r, _ = netip.ParsePrefix(cfg.IPRange)
		}
		for a := r.Addr(); r.Contains(a); a = a.Next() {
			if usable(p, a) && !used[a.String()] {
				ip = a.String()
				break
			}
		}
	}
	a, err := netip.ParseAddr(ip)
	if err != nil || !usable(p, a) || used[ip] {
		return errors.New("IPv4 address unavailable, reserved or outside network")
	}
	m.links[key] = attachment{ip, names}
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
func refresh() error {
	for _, m := range members {
		var buf strings.Builder
		fmt.Fprintf(&buf, "D %d\n", m.udp.LocalAddr().(*net.UDPAddr).Port)
		for _, b := range groups {
			if p := prefix(b); p.IsValid() {
				fmt.Fprintf(&buf, "S %d %d\n", num(p.Addr()), ^uint32(0)<<(32-p.Bits()))
			}
		}
		m.each(func(peer *member, a attachment, name string) {
			ip := num(netip.MustParseAddr(a.IP))
			if len(peer.Ports) == 0 {
				fmt.Fprintf(&buf, "R %d %d 0 0 %s\n", ip, peer.Backend, name)
			}
			for g, h := range peer.Ports {
				fmt.Fprintf(&buf, "R %d %d %d %d %s\n", ip, peer.Backend, g, h, name)
			}
		})
		if buf.Len() >= 16384 {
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
	return nil
}
func (m *member) inspect(ns obj) {
	links := obj{}
	for key, a := range m.links {
		b, ok := groups[key]
		if !ok {
			continue
		}
		links[b.Name] = obj{"NetworkID": key, "IPAddress": a.IP, "IPPrefixLen": prefix(b).Bits(), "Gateway": b.IPAM.Config[0].Gateway, "Aliases": a.Aliases}
	}
	ns["Networks"] = links
}
func change(w http.ResponseWriter, r *http.Request, b bridge, op string) {
	var req struct {
		Container      string
		EndpointConfig struct {
			Aliases    []string
			IPAMConfig struct{ IPv4Address string }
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
		if e := m.attach(b.Id, req.EndpointConfig.IPAMConfig.IPv4Address, req.EndpointConfig.Aliases); e != nil {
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
	if err := refresh(); err != nil {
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
	m.links = map[string]attachment{}
	for key, names := range m.Groups {
		if err := m.attach(key, m.Requested[key], names); err != nil {
			return err
		}
	}
	members[m.ID] = m
	if err := refresh(); err != nil {
		delete(members, m.ID)
		refresh()
		return err
	}
	return nil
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
	defer func() { mu.Lock(); defer mu.Unlock(); delete(members, m.ID); os.Remove(m.view()); refresh() }()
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
		}
	})
	mu.Unlock()
	if len(ips) > 0 {
		if qt == 1 || qt == 255 {
			for ip := range ips {
				if len(reply)+16 > 512 {
					reply[2] |= 2
					break
				}
				reply = append(reply, 0xc0, 12, 0, 1, 0, 1, 0, 0, 0, 0, 0, 4)
				reply = append(reply, net.ParseIP(ip).To4()...)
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
			if a := m.answer(buf[:n]); len(a) > 0 {
				m.udp.WriteToUDP(a, from)
			}
		}()
	}
}
