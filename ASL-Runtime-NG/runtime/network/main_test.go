package main

import (
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestNetworkCreateTranslation(t *testing.T) {
	id := strings.Repeat("b", 64)
	groups[id] = bridge{Name: "qa", Id: id}
	defer delete(groups, id)
	for _, tc := range []struct {
		mode, endpoints, expected string
		reject                    bool
	}{
		{"qa", `{"qa":{}}`, "bridge", false},
		{id, "{}", "bridge", false},
		{"none", "{}", "none", false},
		{"qa", `{"qa":{},"other":{}}`, "", true},
		{"qa", `{"qa":{"IPAMConfig":{"IPv4Address":"10.0.0.2"}}}`, "", true},
	} {
		body := `{"Labels":{"dev.asl.ng.bridge":"forged","keep":"value"},"HostConfig":{"NetworkMode":"` + tc.mode + `"},"NetworkingConfig":{"EndpointsConfig":` + tc.endpoints + `}}`
		req := httptest.NewRequest("POST", "/v1.47/containers/create", strings.NewReader(body))
		rec := httptest.NewRecorder()
		if rewrite(rec, req) == tc.reject {
			t.Fatalf("unexpected result for %s", body)
		}
		if tc.reject {
			continue
		}
		var m obj
		if err := json.NewDecoder(req.Body).Decode(&m); err != nil {
			t.Fatal(err)
		}
		labels := field(m, "Labels")
		if field(m, "HostConfig")["NetworkMode"] != tc.expected || labels["keep"] != "value" {
			t.Fatal(m)
		}
		if tc.expected == "bridge" && labels["dev.asl.ng.endpoints"] != `{"`+id+`":null}` || tc.expected == "none" && labels[label] != nil {
			t.Fatal(labels)
		}
	}
}

func TestAliasesAreScoped(t *testing.T) {
	front, back := strings.Repeat("a", 64), strings.Repeat("c", 64)
	groups[front] = bridge{Name: "front", Id: front}
	groups[back] = bridge{Name: "back", Id: back}
	defer delete(groups, front)
	defer delete(groups, back)
	req := httptest.NewRequest("POST", "/containers/create", strings.NewReader(`{"HostConfig":{"NetworkMode":"front"},"Labels":{"com.docker.compose.service":"web","dev.asl.ng.endpoints":"forged"},"NetworkingConfig":{"EndpointsConfig":{"front":{"Aliases":["portal"]},"back":{"Aliases":["api"]}}}}`))
	if !rewrite(httptest.NewRecorder(), req) {
		t.Fatal("rejected")
	}
	var m obj
	if err := json.NewDecoder(req.Body).Decode(&m); err != nil {
		t.Fatal(err)
	}
	var names map[string][]string
	if err := json.Unmarshal([]byte(field(m, "Labels")["dev.asl.ng.endpoints"].(string)), &names); err != nil {
		t.Fatal(err)
	}
	if len(names) != 2 || strings.Join(names[front], ",") != "portal,web" || strings.Join(names[back], ",") != "api,web" {
		t.Fatal(names)
	}
}

func TestProjectNetworkFilter(t *testing.T) {
	b := bridge{Name: "project_backend", Labels: map[string]string{"com.docker.compose.project": "project"}}
	if !matchesNetwork(b, `{"label":{"com.docker.compose.project=project":true}}`) || matchesNetwork(b, `{"label":["com.docker.compose.project=another"]}`) {
		t.Fatal("project network leak")
	}
}

func TestContainerListIsNotInspect(t *testing.T) {
	req := httptest.NewRequest("GET", "/v1.56/containers/json", nil)
	res := &http.Response{Request: req, StatusCode: 200, Body: io.NopCloser(strings.NewReader("[]"))}
	if err := modify(res); err != nil {
		t.Fatal(err)
	}
	data, err := io.ReadAll(res.Body)
	if err != nil || string(data) != "[]" {
		t.Fatal(err, string(data))
	}
}

func TestIPAM(t *testing.T) {
	p, e := createPool(ipam{Config: []pool{{Subnet: "172.28.4.0/29", Gateway: "172.28.4.2"}}})
	if e != nil {
		t.Fatal(e)
	}
	groups["iptest"] = bridge{IPAM: p}
	defer delete(groups, "iptest")
	if _, e = createPool(ipam{Config: []pool{{Subnet: "172.28.4.0/28"}}}); e == nil {
		t.Fatal("overlap")
	}
	m := member{links: map[string]attachment{}}
	for _, ip := range []string{"172.28.4.0", "172.28.4.2", "172.28.4.7", "172.28.5.1"} {
		if m.attach("iptest", ip, nil) == nil {
			t.Fatal("accepted", ip)
		}
	}
	if m.attach("iptest", "", nil) != nil || m.links["iptest"].IP != "172.28.4.1" {
		t.Fatal(m.links)
	}
	members["owner"] = &m
	defer delete(members, "owner")
	n := member{links: map[string]attachment{}}
	if n.attach("iptest", "172.28.4.1", nil) == nil {
		t.Fatal("duplicate")
	}
	if n.attach("iptest", "", nil) != nil || n.links["iptest"].IP != "172.28.4.3" {
		t.Fatal(n.links)
	}
}
func TestDNSDisconnect(t *testing.T) {
	a := member{Name: "server", links: map[string]attachment{"a": {IP: "10.2.0.12", Aliases: []string{"alias"}}}}
	members["server"] = &a
	defer delete(members, "server")
	b := member{links: map[string]attachment{"a": {}}}
	q := []byte{1, 2, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 5, 97, 108, 105, 97, 115, 0, 0, 1, 0, 1}
	r := b.answer(q)
	if len(r) != len(q)+16 || r[7] != 1 || r[len(r)-1] != 12 {
		t.Fatal(r)
	}
	delete(b.links, "a")
	if r = b.answer(q); r[3]&15 != 3 || r[7] != 0 {
		t.Fatal(r)
	}
}

func TestPoolRange(t *testing.T) {
	cfg := pool{Subnet: "10.33.0.0/24", Gateway: "10.33.0.1", IPRange: "10.33.0.16/28", AuxiliaryAddresses: map[string]string{"router": "10.33.0.16"}}
	p, e := createPool(ipam{Config: []pool{cfg}})
	if e != nil {
		t.Fatal(e)
	}
	groups["range"] = bridge{IPAM: p}
	defer delete(groups, "range")
	m := member{links: map[string]attachment{}}
	if m.attach("range", "10.33.0.16", nil) == nil {
		t.Fatal("reserved address accepted")
	}
	if m.attach("range", "", nil) != nil || m.links["range"].IP != "10.33.0.17" {
		t.Fatal(m.links)
	}
	cfg.IPRange = "10.34.0.0/28"
	delete(groups, "range")
	if _, e := createPool(ipam{Config: []pool{cfg}}); e == nil {
		t.Fatal("range outside subnet")
	}
}

func TestDualPools(t *testing.T) {
	cfg := ipam{Config: []pool{{Subnet: "10.3.0.0/30"}, {Subnet: "10.4.0.0/24"}, {Subnet: "fd42:ab::/64"}, {Subnet: "fd42:bc::/64"}}}
	pools, e := normalizePools(cfg, true)
	if e != nil {
		t.Fatal(e)
	}
	groups["dual"] = bridge{Id: "dual", EnableIPv6: true, IPAM: pools}
	defer delete(groups, "dual")
	m := member{links: map[string]attachment{}}
	if e = m.dual("dual", "", "fd42:bc::24", nil); e != nil {
		t.Fatal(e)
	}
	if m.links["dual"].IP != "10.3.0.2" {
		t.Fatal(m.links)
	}
	members["first"] = &m
	defer delete(members, "first")
	n := member{links: map[string]attachment{}}
	if n.dual("dual", "", "fd42:bc::24", nil) == nil {
		t.Fatal("duplicate IPv6 address")
	}
	if e = n.dual("dual", "", "", nil); e != nil || n.links["dual"].IP != "10.4.0.2" || n.links["dual"].IP6 != "fd42:ab::2" {
		t.Fatal(n.links, e)
	}
	cfg.Config[1].Subnet = "10.3.0.0/24"
	delete(groups, "dual")
	if _, e = normalizePools(cfg, true); e == nil {
		t.Fatal("overlapping pools")
	}
}

func TestSocketIdentity(t *testing.T) {
	path := filepath.Join(t.TempDir(), "socket")
	if e := os.WriteFile(path, nil, 0600); e != nil {
		t.Fatal(e)
	}
	if _, e := socketID(path); e == nil {
		t.Fatal("accepted regular file")
	}
	if e := os.Remove(path); e != nil {
		t.Fatal(e)
	}
	l, e := net.ListenUnix("unix", &net.UnixAddr{Name: path, Net: "unix"})
	if e != nil {
		t.Fatal(e)
	}
	l.SetUnlinkOnClose(false)
	id, e := socketID(path)
	l.Close()
	if e != nil {
		t.Fatal(e)
	}
	if after, e := socketID(path); e != nil || id != after {
		t.Fatal("socket identity changed on close")
	}
	alias := path + ".alias"
	if e := os.Symlink(path, alias); e != nil {
		t.Fatal(e)
	}
	if _, e := socketID(alias); e == nil {
		t.Fatal("accepted symlink")
	}
}

func TestRetiredListenerReleasesBothPorts(t *testing.T) {
	k := flowKey{src: "test", dst: "server", network: "test", port: 19000}
	p, e := routePort(k, "127.0.0.1:1", map[flowKey]bool{})
	if e != nil {
		t.Fatal(e)
	}
	r := flows[k]
	delete(flows, k)
	addr := r.tcp.Addr().String()
	if p != r.udp.LocalAddr().(*net.UDPAddr).Port {
		t.Fatal("relay ports differ")
	}
	r.retire(k)
	tcp, e := net.Listen("tcp4", addr)
	if e != nil {
		t.Fatal(e)
	}
	defer tcp.Close()
	udp, e := net.ListenPacket("udp4", addr)
	if e != nil {
		t.Fatal(e)
	}
	udp.Close()
	if _, ok := draining[r]; ok {
		t.Fatal("unconnected relay retained")
	}
}
