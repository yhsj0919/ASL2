// NG local Compose plugin. The unmodified plugin still parses Compose files,
// resolves project names and environment, and performs all Docker operations.
package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"syscall"
)

const stock = "/usr/local/libexec/ng-upstream/docker-compose"

type obj = map[string]any
type endpoint struct {
	name  string
	ip    int
	nets  obj
	ports map[int]int
}

func number(n any) int { v, _ := strconv.Atoi(fmt.Sprint(n)); return v }
func object(n any) obj { v, _ := n.(obj); return v }
func list(n any) []any { v, _ := n.([]any); return v }
func translate(config obj) error {
	project, _ := config["name"].(string)
	services := object(config["services"])
	if project == "" || len(services) == 0 {
		return errors.New("missing project or services")
	}
	var names []string
	for name := range services {
		names = append(names, name)
	}
	sort.Strings(names)
	var eps []endpoint
	used := map[int]bool{}
	ips := map[int]bool{}
	for _, name := range names {
		s := object(services[name])
		if s["network_mode"] != nil {
			continue
		}
		if s["runtime"] != "ng" || len(name) > 63 || number(s["scale"]) > 1 || number(object(s["deploy"])["replicas"]) > 1 {
			return fmt.Errorf("%s: expected single instance with runtime ng", name)
		}
		hash := sha256.Sum256([]byte(project + "/" + name))
		ip := 0x7f400000 | int(hash[0]&63)<<16 | int(hash[1])<<8 | (1 + int(hash[2])%254)
		if ips[ip] {
			return errors.New("project address collision")
		}
		ips[ip] = true
		nets := object(s["networks"])
		if len(nets) == 0 {
			nets = obj{"default": nil}
		}
		for group, settings := range nets {
			n := object(object(config["networks"])[group])
			if n == nil || len(object(settings)) > 0 || n["external"] == true || n["enable_ipv6"] == true || len(object(n["ipam"])) > 0 || len(object(n["driver_opts"])) > 0 || (n["driver"] != nil && n["driver"] != "bridge") || n["internal"] == true && object(s["annotations"])["dev.asl.ng.outbound"] != nil {
				return fmt.Errorf("unsupported network %s", group)
			}
		}
		ports := map[int]int{}
		for _, raw := range list(s["ports"]) {
			p := object(raw)
			g, h := number(p["target"]), number(p["published"])
			if g < 1 || g > 65535 || h < 1024 || h > 65535 || used[h] || ports[g] != 0 || (p["host_ip"] != nil && p["host_ip"] != "127.0.0.1" && p["host_ip"] != "") || (p["protocol"] != nil && p["protocol"] != "tcp") {
				return fmt.Errorf("%s: expected distinct fixed loopback TCP ports", name)
			}
			used[h] = true
			ports[g] = h
		}
		for _, raw := range list(s["expose"]) {
			g := number(strings.TrimSuffix(fmt.Sprint(raw), "/tcp"))
			if g < 1024 || g > 65535 {
				return fmt.Errorf("invalid expose %v", raw)
			}
			if _, ok := ports[g]; !ok {
				ports[g] = 0
			}
		}
		eps = append(eps, endpoint{name, ip, nets, ports})
	}
	if len(eps) == 0 {
		return nil
	}
	if len(eps) != len(names) {
		return errors.New("mixed network modes")
	}
	for _, e := range eps {
		s := object(services[e.name])
		a := object(s["annotations"])
		if a == nil {
			a = obj{}
		}
		for _, key := range []string{"dev.asl.ng.routes", "dev.asl.ng.inetd", "dev.asl.ng.publish"} {
			if a[key] != nil {
				return fmt.Errorf("conflicting annotation %s", key)
			}
		}
		var lines []string
		for _, p := range eps {
			shared := false
			for group := range e.nets {
				if _, ok := p.nets[group]; ok {
					shared = true
				}
			}
			if !shared {
				continue
			}
			for g, h := range p.ports {
				addr := 0x7f000001
				if h == 0 {
					addr = p.ip
					h = g
				}
				if p.name == e.name {
					lines = append(lines, fmt.Sprintf("B %d %d %d", addr, g, h))
				}
				lines = append(lines, fmt.Sprintf("P %d %d %d %d %s", p.ip, g, addr, h, p.name))
			}
		}
		if len(strings.Join(lines, ";"))+5 >= 16384 {
			return errors.New("static routes exceed job manifest capacity")
		}
		sort.Strings(lines)
		if len(lines) > 0 {
			a["dev.asl.ng.routes"] = strings.Join(lines, ";")
			s["annotations"] = a
		}
		delete(s, "networks")
		delete(s, "ports")
		delete(s, "expose")
		s["network_mode"] = "host"
	}
	delete(config, "networks")
	return nil
}

func run(args []string, input *bytes.Reader, capture bool) ([]byte, error) {
	cmd := exec.Command(stock, args...)
	cmd.Stderr = os.Stderr
	if input == nil {
		cmd.Stdin = os.Stdin
	} else {
		cmd.Stdin = input
	}
	if capture {
		return cmd.Output()
	}
	cmd.Stdout = os.Stdout
	return nil, cmd.Run()
}

func dispatch(args []string) error {
	pass := func() error { _, err := run(args, nil, false); return err }
	// The NG network adapter consumes the upstream Compose endpoint configuration.
	if info, err := os.Stat("/run/asl-docker/daemon.sock"); err == nil && info.Mode()&os.ModeSocket != 0 {
		return pass()
	}
	if os.Getenv("DOCKER_CONTEXT") != "" || os.Getenv("COMPOSE_FILE") == "-" {
		return pass()
	}
	if host := os.Getenv("DOCKER_HOST"); host != "" && host != "unix:///run/docker.sock" && host != "unix:///var/run/docker.sock" {
		return pass()
	}
	index := -1
	for i, v := range args {
		if v == "compose" {
			index = i
			break
		}
		if strings.HasPrefix(v, "-H") || strings.HasPrefix(v, "-c") || v == "--host" || v == "--context" || strings.HasPrefix(v, "--host=") || strings.HasPrefix(v, "--context=") {
			return pass()
		}
	}
	if index < 0 {
		return pass()
	}
	prefix := append([]string{}, args[:index+1]...)
	for i := index + 1; i < len(args); i++ {
		v := args[i]
		switch v {
		case "-f", "--file", "-p", "--project-name", "--project-directory", "--env-file", "--profile", "--ansi", "--progress", "--parallel":
			if i+1 >= len(args) || args[i+1] == "-" {
				return pass()
			}
			i++
		case "--file=-":
			return pass()
		case "--compatibility":
			continue
		case "up", "create", "down", "start", "stop", "restart", "ps", "logs", "rm", "kill", "pause", "unpause", "images", "top":
			cfg, err := run(append(append([]string{}, args[:i]...), "config", "--format", "json"), nil, true)
			if err != nil {
				return err
			}
			var spec obj
			dec := json.NewDecoder(bytes.NewReader(cfg))
			dec.UseNumber()
			if err = dec.Decode(&spec); err != nil {
				return err
			}
			if err = translate(spec); err != nil {
				return err
			}
			data, err := json.Marshal(spec)
			if err != nil {
				return err
			}
			data = bytes.ReplaceAll(data, []byte("$"), []byte("$$"))
			invoke := append(prefix, "--project-name", spec["name"].(string), "-f", "-")
			_, err = run(append(invoke, args[i:]...), bytes.NewReader(data), false)
			return err
		default:
			if !strings.HasPrefix(v, "--") || !strings.Contains(v, "=") || strings.HasPrefix(v, "--context=") || strings.HasPrefix(v, "--host=") {
				return pass()
			}
		}
	}
	return pass()
}

// Classic Docker can execute VFS build steps without BuildKit's private
// bind mounts. Only select it for builds against the local NG engine.
func preferClassic(args []string) bool {
	if os.Getenv("DOCKER_BUILDKIT") != "" || os.Getenv("BUILDX_BUILDER") != "" || os.Getenv("DOCKER_CONTEXT") != "" {
		return false
	}
	host := os.Getenv("DOCKER_HOST")
	for len(args) > 0 && strings.HasPrefix(args[0], "-") {
		v := args[0]
		args = args[1:]
		switch {
		case v == "-H" || v == "--host":
			if len(args) == 0 {
				return false
			}
			host = args[0]
			args = args[1:]
		case strings.HasPrefix(v, "--host="):
			host = strings.TrimPrefix(v, "--host=")
		case v == "--debug" || v == "-D":
		default:
			return false
		}
	}
	if len(args) == 0 {
		return false
	}
	if args[0] != "build" && !(args[0] == "image" && len(args) > 1 && args[1] == "build") && args[0] != "compose" {
		return false
	}
	for _, v := range args {
		if v == "--builder" || strings.HasPrefix(v, "--builder=") {
			return false
		}
	}
	switch host {
	case "unix:///run/docker.sock", "unix:///var/run/docker.sock":
		return true
	case "":
		dir := os.Getenv("DOCKER_CONFIG")
		if dir == "" {
			dir = filepath.Join(os.Getenv("HOME"), ".docker")
		}
		data, err := os.ReadFile(filepath.Join(dir, "config.json"))
		if os.IsNotExist(err) {
			return true
		}
		var cfg struct{ CurrentContext string }
		return err == nil && json.Unmarshal(data, &cfg) == nil && (cfg.CurrentContext == "" || cfg.CurrentContext == "default")
	}
	return false
}
func main() {
	if filepath.Base(os.Args[0]) == "docker" {
		args := os.Args[1:]
		if preferClassic(args) {
			if info, err := os.Stat("/run/asl-docker/daemon.sock"); err == nil && info.Mode()&os.ModeSocket != 0 {
				os.Setenv("DOCKER_BUILDKIT", "0")
			}
		}
		if err := syscall.Exec("/usr/local/libexec/ng-upstream/docker", os.Args, os.Environ()); err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
	}
	if err := dispatch(os.Args[1:]); err != nil {
		if e, ok := err.(*exec.ExitError); ok {
			os.Exit(e.ExitCode())
		}
		fmt.Fprintln(os.Stderr, "ng-compose:", err)
		os.Exit(1)
	}
}
