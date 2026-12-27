// NG's local Docker network API adapter. All non-network operations, including
// upgraded attach streams, are forwarded to the private dockerd Unix socket.
package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httputil"
	"os"
	"os/signal"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"syscall"
	"time"
)

const store = "/var/lib/asl-docker/networks"
const label = "dev.asl.ng.bridge"

var version = regexp.MustCompile("^/v[0-9]+[.][0-9]+/")
var valid = regexp.MustCompile("^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,62}$")
var idFormat = regexp.MustCompile("^[0-9a-f]{64}$")

type obj = map[string]any
type bridge struct {
	Name, Id, Driver, Scope string
	EnableIPv6              bool
	IPAM                    ipam
	Containers              obj
	Labels                  map[string]string
	Created                 time.Time
}

var mu sync.Mutex
var groups = map[string]bridge{}

func route(p string) string { return version.ReplaceAllString(p, "/") }
func lookup(k string) (bridge, bool) {
	for _, v := range groups {
		if v.Name == k || v.Id == k || (len(k) >= 12 && strings.HasPrefix(v.Id, k)) {
			return v, true
		}
	}
	return bridge{}, false
}
func reject(w http.ResponseWriter, status int, text string) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	json.NewEncoder(w).Encode(obj{"message": text})
}
func network(w http.ResponseWriter, r *http.Request, p string) bool {
	mu.Lock()
	defer mu.Unlock()
	key := strings.TrimPrefix(p, "/networks/")
	if key == "create" && r.Method == "POST" {
		var v struct {
			Name, Driver         string
			Labels               map[string]string
			Options              map[string]string
			Internal, EnableIPv6 bool
			IPAM                 ipam
		}
		if json.NewDecoder(io.LimitReader(r.Body, 1<<20)).Decode(&v) != nil || !valid.MatchString(v.Name) || v.Internal || len(v.Options) > 0 || (v.Driver != "" && v.Driver != "bridge") {
			reject(w, 400, "unsupported bridge options")
			return true
		}
		if _, ok := lookup(v.Name); ok || v.Name == "bridge" || v.Name == "host" || v.Name == "none" || v.Name == "default" {
			reject(w, 409, "network already exists")
			return true
		}
		var id [32]byte
		rand.Read(id[:])
		pool, err := normalizePools(v.IPAM, v.EnableIPv6)
		if err != nil {
			reject(w, 400, err.Error())
			return true
		}
		if len(groups) >= 64 {
			reject(w, 409, "network limit")
			return true
		}
		b := bridge{Name: v.Name, Id: fmt.Sprintf("%x", id), Driver: "bridge", Scope: "local", Labels: v.Labels, Created: time.Now(), IPAM: pool, EnableIPv6: v.EnableIPv6}
		data, _ := json.Marshal(b)
		if err := os.WriteFile(filepath.Join(store, b.Id), data, 0600); err != nil {
			reject(w, 500, err.Error())
			return true
		}
		groups[b.Id] = b
		if err := refresh(); err != nil {
			delete(groups, b.Id)
			os.Remove(filepath.Join(store, b.Id))
			refresh()
			reject(w, 500, err.Error())
			return true
		}
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(201)
		json.NewEncoder(w).Encode(obj{"Id": b.Id, "Warning": ""})
		return true
	}
	if name, op, ok := strings.Cut(key, "/"); ok && r.Method == "POST" && (op == "connect" || op == "disconnect") {
		if b, ok := lookup(name); ok {
			change(w, r, b, op)
			return true
		}
	}
	if b, ok := lookup(key); ok {
		b.Containers = obj{}
		for id, m := range members {
			if a, yes := m.links[b.Id]; yes {
				bits, _ := metadata(b, a.IP)
				v6 := ""
				if a.IP6 != "" {
					n, _ := metadata(b, a.IP6)
					v6 = fmt.Sprintf("%s/%d", a.IP6, n)
				}
				b.Containers[id] = obj{"Name": m.Name, "IPv4Address": fmt.Sprintf("%s/%d", a.IP, bits), "IPv6Address": v6}
			}
		}
		if r.Method == "GET" {
			w.Header().Set("Content-Type", "application/json")
			json.NewEncoder(w).Encode(b)
			return true
		}
		if r.Method == "DELETE" {
			if len(b.Containers) > 0 || active(b.Id) {
				reject(w, 409, "network has active endpoints")
				return true
			}
			if err := os.Remove(filepath.Join(store, b.Id)); err != nil {
				reject(w, 500, err.Error())
				return true
			}
			delete(groups, b.Id)
			refresh()
			w.WriteHeader(204)
			return true
		}
	}
	return false
}
func field(m obj, k string) obj { v, _ := m[k].(obj); return v }
func encode(x any) (io.ReadCloser, int64) {
	data, _ := json.Marshal(x)
	return io.NopCloser(bytes.NewReader(data)), int64(len(data))
}
func rewrite(w http.ResponseWriter, r *http.Request) bool {
	defer r.Body.Close()
	d := json.NewDecoder(io.LimitReader(r.Body, 16<<20))
	d.UseNumber()
	var m obj
	if d.Decode(&m) != nil {
		reject(w, 400, "invalid create body")
		return false
	}
	host := field(m, "HostConfig")
	mode, _ := host["NetworkMode"].(string)
	mu.Lock()
	defer mu.Unlock()
	labels := field(m, "Labels")
	delete(labels, label)
	delete(labels, "dev.asl.ng.endpoints")
	delete(labels, "dev.asl.ng.ipv4")
	requested := map[string]string{}
	endpoints := field(field(m, "NetworkingConfig"), "EndpointsConfig")
	networks := map[string][]string{}
	if b, ok := lookup(mode); ok {
		networks[b.Id] = nil
	}
	for key, raw := range endpoints {
		b, ok := lookup(key)
		if !ok {
			continue
		}
		ep, _ := raw.(obj)
		if cfg := field(ep, "IPAMConfig"); len(cfg) > 0 {
			ip, _ := cfg["IPv4Address"].(string)
			ip6, _ := cfg["IPv6Address"].(string)
			if ip6 != "" {
				requested[b.Id+"/6"] = ip6
			}
			test := member{links: map[string]attachment{}}
			if err := test.dual(b.Id, ip, ip6, nil); err != nil {
				reject(w, 409, err.Error())
				return false
			}
			requested[b.Id] = ip
		}
		networks[b.Id] = nil
		if aliases, ok := ep["Aliases"].([]any); ok {
			for _, value := range aliases {
				alias, ok := value.(string)
				if !ok || !valid.MatchString(alias) {
					reject(w, 400, "invalid network alias")
					return false
				}
				networks[b.Id] = append(networks[b.Id], alias)
			}
		}
	}
	if len(networks) > 0 {
		if len(networks) > 8 || len(networks) < len(endpoints) || host == nil {
			reject(w, 400, "invalid network set")
			return false
		}
		for k := range endpoints {
			if _, ok := lookup(k); !ok {
				reject(w, 400, "unknown bridge")
				return false
			}
		}
		if mode != "" && mode != "default" {
			if _, ok := lookup(mode); !ok {
				reject(w, 400, "mixed network modes")
				return false
			}
		}
		if labels == nil {
			labels = obj{}
			m["Labels"] = labels
		}
		if service := labels["com.docker.compose.service"]; service != nil {
			if name, ok := service.(string); ok && valid.MatchString(name) {
				for id := range networks {
					networks[id] = append(networks[id], name)
				}
			}
		}
		encoded, _ := json.Marshal(networks)
		labels["dev.asl.ng.endpoints"] = string(encoded)
		ips, _ := json.Marshal(requested)
		labels["dev.asl.ng.ipv4"] = string(ips)
		host["NetworkMode"] = "bridge"
		delete(m, "NetworkingConfig")
	}
	r.Body, r.ContentLength = encode(m)
	r.TransferEncoding = nil
	r.Header.Del("Content-Length")
	return true
}

// Docker clients send either an array or a set for each filter.
func matchesNetwork(b bridge, raw string) bool {
	if raw == "" {
		return true
	}
	var filters obj
	if json.Unmarshal([]byte(raw), &filters) != nil {
		return false
	}
	for key, rawValues := range filters {
		var values []string
		switch v := rawValues.(type) {
		case map[string]any:
			for name, enabled := range v {
				if enabled == true {
					values = append(values, name)
				}
			}
		case []any:
			for _, value := range v {
				if s, ok := value.(string); ok {
					values = append(values, s)
				}
			}
		default:
			return false
		}
		matched := len(values) == 0
		for _, v := range values {
			switch key {
			case "label":
				k, want, specified := strings.Cut(v, "=")
				if actual, ok := b.Labels[k]; !ok || specified && actual != want {
					return false
				}
				matched = true
			case "driver":
				matched = matched || v == b.Driver
			case "scope":
				matched = matched || v == b.Scope
			case "type":
				matched = matched || v == "custom"
			case "id":
				matched = matched || strings.HasPrefix(b.Id, v)
			case "name":
				ok, _ := regexp.MatchString(v, b.Name)
				matched = matched || ok
			default:
				return false
			}
		}
		if !matched {
			return false
		}
	}
	return true
}
func modify(res *http.Response) error {
	if res.StatusCode != 200 || res.Request.Method != "GET" {
		return nil
	}
	p := route(res.Request.URL.Path)
	if p == "/networks" {
		var list []obj
		defer res.Body.Close()
		if e := json.NewDecoder(res.Body).Decode(&list); e != nil {
			return e
		}
		mu.Lock()
		for _, b := range groups {
			if !matchesNetwork(b, res.Request.URL.Query().Get("filters")) {
				continue
			}
			list = append(list, obj{"Name": b.Name, "Id": b.Id, "IPAM": b.IPAM, "EnableIPv6": b.EnableIPv6, "Scope": b.Scope, "Driver": b.Driver, "Labels": b.Labels, "Created": b.Created})
		}
		mu.Unlock()
		res.Body, res.ContentLength = encode(list)
	} else if strings.HasPrefix(p, "/containers/") && strings.Count(p, "/") == 3 && strings.HasSuffix(p, "/json") {
		var m obj
		defer res.Body.Close()
		d := json.NewDecoder(res.Body)
		d.UseNumber()
		if e := d.Decode(&m); e != nil {
			return e
		}
		id, _ := m["Id"].(string)
		if idFormat.MatchString(id) && field(m, "State")["Running"] == true {
			mu.Lock()
			if mbr := members[id]; mbr != nil && field(m, "NetworkSettings") != nil {
				mbr.inspect(field(m, "NetworkSettings"))
			}
			mu.Unlock()
			var ports []struct{ Address, Key string }
			data, _ := os.ReadFile("/run/asl-docker/ports-" + id)
			if json.Unmarshal(data, &ports) == nil && len(ports) > 0 {
				bindings := map[string][]obj{}
				for _, item := range ports {
					ip, port, e := net.SplitHostPort(item.Address)
					if e == nil {
						bindings[item.Key] = append(bindings[item.Key], obj{"HostIp": ip, "HostPort": port})
					}
				}
				if ns := field(m, "NetworkSettings"); ns != nil {
					ns["Ports"] = bindings
				}
			}
		}
		res.Body, res.ContentLength = encode(m)
	} else {
		return nil
	}
	res.Header.Set("Content-Length", fmt.Sprint(res.ContentLength))
	res.TransferEncoding = nil
	return nil
}

const ownerFile = "/run/asl-docker/network-owner.json"

var endpoints = []string{"/run/docker.sock", "/run/asl-docker/net-control.sock", "/run/asl-docker/daemon.sock", "/run/asl-docker/ctr.sock"}

func socketID(path string) (string, error) {
	f, e := os.Lstat(path)
	if e != nil {
		return "", e
	}
	if f.Mode()&os.ModeSocket == 0 {
		return "", fmt.Errorf("unexpected endpoint %s", path)
	}
	st := f.Sys().(*syscall.Stat_t)
	return fmt.Sprintf("%d-%d-%d", st.Dev, st.Ino, f.ModTime().UnixNano()), nil
}
func saveOwner() error {
	ids := map[string]string{}
	for _, p := range endpoints {
		id, e := socketID(p)
		if e != nil {
			return e
		}
		ids[p] = id
	}
	data, _ := json.Marshal(ids)
	f, e := os.CreateTemp(filepath.Dir(ownerFile), ".owner-")
	if e != nil {
		return e
	}
	defer os.Remove(f.Name())
	_, e = f.Write(data)
	if e == nil {
		e = f.Sync()
	}
	closeErr := f.Close()
	if e != nil {
		return e
	}
	if closeErr != nil {
		return closeErr
	}
	if err := os.Rename(f.Name(), ownerFile); err != nil {
		return err
	}
	return syncDir(filepath.Dir(ownerFile))
}

func syncDir(dir string) error {
	f, e := os.Open(dir)
	if e != nil {
		return e
	}
	defer f.Close()
	return f.Sync()
}

// Called only after confirming that the recorded engine endpoints are dead.
// Never descend into the image or delete arbitrary bundle contents.
func recoverBuildSteps() {
	const dir = "/var/lib/asl-docker/engine/buildkit/executor"
	const records = "/run/asl-docker/build-steps"
	for _, p := range []string{records, "/var/lib/asl-docker/engine", "/var/lib/asl-docker/engine/buildkit", dir} {
		if st, e := os.Lstat(p); e != nil || !st.IsDir() {
			return
		}
	}
	entries, _ := os.ReadDir(records)
	valid := regexp.MustCompile("^[a-z0-9]{25}$")
	pending := regexp.MustCompile("^[.]pending-[a-z0-9]{25}-[0-9]+$")
	for _, entry := range entries {
		id := entry.Name()
		if entry.Type().IsRegular() && pending.MatchString(id) {
			os.Remove(filepath.Join(records, id))
			continue
		}
		if !entry.Type().IsRegular() || !valid.MatchString(id) {
			continue
		}
		record := filepath.Join(records, id)
		bundle := filepath.Join(dir, id)
		if st, e := os.Lstat(bundle); os.IsNotExist(e) {
			os.Remove(record)
			continue
		} else if e != nil || !st.IsDir() {
			continue
		}
		path := filepath.Join(bundle, "config.json")
		if st, e := os.Lstat(path); os.IsNotExist(e) {
			// Resume if power was lost after unlinking config but before rmdir.
			digest, err := os.ReadFile(record)
			if err == nil && len(digest) == 64 && strings.Trim(string(digest), "0123456789abcdef") == "" && os.Remove(bundle) == nil && syncDir(dir) == nil {
				os.Remove(record)
			}
			continue
		} else if e != nil || !st.Mode().IsRegular() {
			continue
		}
		raw, e := os.ReadFile(path)
		if e != nil {
			continue
		}
		digest, e := os.ReadFile(record)
		if e != nil || string(digest) != fmt.Sprintf("%x", sha256.Sum256(raw)) {
			continue
		}
		var cfg struct {
			Mounts []struct{ Source, Destination string }
		}
		if json.Unmarshal(raw, &cfg) != nil {
			continue
		}
		root := filepath.Join(bundle, "rootfs")
		if st, e := os.Lstat(root); e == nil {
			if !st.IsDir() || os.Remove(root) != nil {
				continue
			}
		} else if !os.IsNotExist(e) {
			continue
		}
		for _, m := range cfg.Mounts {
			if m.Destination == "/etc/hosts" && filepath.Dir(m.Source) == dir && valid.MatchString(strings.TrimPrefix(filepath.Base(m.Source), "hosts.")) && strings.HasPrefix(filepath.Base(m.Source), "hosts.") {
				if st, e := os.Lstat(m.Source); e == nil && st.Mode().IsRegular() {
					os.Remove(m.Source)
				}
			}
		}
		if syncDir(bundle) == nil && os.Remove(path) == nil && os.Remove(bundle) == nil && syncDir(dir) == nil {
			os.Remove(record)
		}
	}
}
func recoverOwner() error {
	data, e := os.ReadFile(ownerFile)
	if os.IsNotExist(e) {
		return nil
	}
	if e != nil {
		return e
	}
	var ids map[string]string
	if e = json.Unmarshal(data, &ids); e != nil {
		return e
	}
	var stale []string
	for _, p := range endpoints {
		id, e := socketID(p)
		if os.IsNotExist(e) {
			continue
		}
		if e != nil || ids[p] != id {
			return fmt.Errorf("foreign endpoint %s", p)
		}
		c, e := net.DialTimeout("unix", p, time.Second)
		if e == nil {
			c.Close()
			return fmt.Errorf("active endpoint %s", p)
		}
		if !errors.Is(e, syscall.ECONNREFUSED) {
			return e
		}
		stale = append(stale, p)
	}
	for _, p := range stale {
		if id, e := socketID(p); e != nil || ids[p] != id {
			return fmt.Errorf("changed endpoint %s", p)
		}
		if e := os.Remove(p); e != nil {
			return e
		}
	}
	recoverBuildSteps()
	if err := os.Remove(ownerFile); err != nil {
		return err
	}
	return syncDir(filepath.Dir(ownerFile))
}
func main() {
	if len(os.Args) == 2 && os.Args[1] == "--recover" {
		if e := recoverOwner(); e != nil {
			panic(e)
		}
		return
	}
	if err := os.MkdirAll(store, 0700); err != nil {
		panic(err)
	}
	entries, _ := os.ReadDir(store)
	for _, e := range entries {
		if idFormat.MatchString(e.Name()) {
			var b bridge
			data, _ := os.ReadFile(filepath.Join(store, e.Name()))
			if json.Unmarshal(data, &b) == nil && b.Id == e.Name() {
				if !prefix(b).IsValid() {
					pool, err := createPool(ipam{})
					if err != nil {
						panic(err)
					}
					b.IPAM = pool
					data, _ := json.Marshal(b)
					if err := os.WriteFile(filepath.Join(store, b.Id), data, 0600); err != nil {
						panic(err)
					}
				}
				groups[b.Id] = b
			}
		}
	}
	proxy := &httputil.ReverseProxy{Director: func(r *http.Request) {
		r.URL.Scheme = "http"
		r.URL.Host = "localhost"
		r.Header.Del("Accept-Encoding")
	}, Transport: &http.Transport{DisableCompression: true, DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
		return (&net.Dialer{}).DialContext(ctx, "unix", "/run/asl-docker/daemon.sock")
	}}, ModifyResponse: modify}
	control, e := net.Listen("unix", "/run/asl-docker/net-control.sock")
	if e != nil {
		panic(e)
	}
	defer control.Close()
	go func() {
		for {
			c, err := control.Accept()
			if err != nil {
				return
			}
			go handleLease(c)
		}
	}()
	l, e := net.Listen("unix", "/run/docker.sock")
	if e != nil {
		panic(e)
	}
	defer l.Close()
	if e := saveOwner(); e != nil {
		panic(e)
	}
	stop := make(chan os.Signal, 1)
	signal.Notify(stop, syscall.SIGTERM, syscall.SIGINT)
	go func() { <-stop; l.Close() }()
	http.Serve(l, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		p := route(r.URL.Path)
		if strings.HasPrefix(p, "/networks/") && network(w, r, p) {
			return
		}
		if p == "/containers/create" && r.Method == "POST" && !rewrite(w, r) {
			return
		}
		proxy.ServeHTTP(w, r)
	}))
}
func active(id string) bool {
	entries, err := os.ReadDir(fmt.Sprintf("/var/lib/asl-docker/engine/ng-live/%x", sha256.Sum256([]byte(id))))
	return len(entries) > 0 || err != nil && !os.IsNotExist(err)
}
