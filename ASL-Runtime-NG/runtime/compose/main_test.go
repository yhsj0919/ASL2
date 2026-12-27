package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
)

func sample() obj {
	var spec obj
	if err := json.Unmarshal([]byte(`{"name":"trial","networks":{"backend":{},"other":{}},"services":{
 "web":{"runtime":"ng","ports":[{"target":80,"published":"18763"}],"networks":{"backend":{}}},
 "db":{"runtime":"ng","expose":["5432"],"networks":{"backend":{}}},
 "private":{"runtime":"ng","expose":["8787"],"networks":{"other":{}}}}}`), &spec); err != nil {
		panic(err)
	}
	return spec
}
func TestManyPorts(t *testing.T) {
	s := sample()
	db := object(object(s["services"])["db"])
	var ports []any
	for i := 19000; i < 19096; i++ {
		ports = append(ports, strconv.Itoa(i))
	}
	db["expose"] = ports
	if err := translate(s); err != nil {
		t.Fatal(err)
	}
	web := object(object(s["services"])["web"])
	if strings.Count(object(web["annotations"])["dev.asl.ng.routes"].(string), " db") != 96 {
		t.Fatal("missing peer routes")
	}
}

func TestRoutes(t *testing.T) {
	s := sample()
	if err := translate(s); err != nil {
		t.Fatal(err)
	}
	web := object(object(s["services"])["web"])
	routes := object(web["annotations"])["dev.asl.ng.routes"].(string)
	if !strings.Contains(routes, " 5432 db") || strings.Contains(routes, "private") || !strings.Contains(routes, "B 2130706433 80 18763") || web["ports"] != nil || web["network_mode"] != "host" {
		t.Fatal(web)
	}
}
func TestReject(t *testing.T) {
	for key, val := range (obj{"runtime": "runc", "scale": 2, "annotations": obj{"dev.asl.ng.routes": "x"}, "ports": []any{obj{"target": 80, "published": "8033", "host_ip": "0.0.0.0"}}}) {
		s := sample()
		object(object(s["services"])["web"])[key] = val
		if translate(s) == nil {
			t.Fatal(key)
		}
	}
}

func TestLocalBuilderSelection(t *testing.T) {
	for _, v := range []string{"DOCKER_HOST", "DOCKER_CONTEXT", "DOCKER_BUILDKIT", "BUILDX_BUILDER"} {
		t.Setenv(v, "")
	}
	dir := t.TempDir()
	t.Setenv("DOCKER_CONFIG", dir)
	for _, cmd := range []string{"build .", "image build .", "compose build web", "--host unix:///run/docker.sock compose -f x.yaml build"} {
		if !preferClassic(strings.Fields(cmd)) {
			t.Fatal(cmd)
		}
	}
	for _, cmd := range []string{"buildx build .", "build --builder remote .", "--context remote build .", "-H tcp://remote:1234 compose build", "images"} {
		if preferClassic(strings.Fields(cmd)) {
			t.Fatal(cmd)
		}
	}
	for k, v := range map[string]string{"DOCKER_HOST": "ssh://remote", "DOCKER_CONTEXT": "remote", "DOCKER_BUILDKIT": "1", "BUILDX_BUILDER": "custom"} {
		t.Setenv(k, v)
		if preferClassic([]string{"build", "."}) {
			t.Fatal(k)
		}
		t.Setenv(k, "")
	}
	if err := os.WriteFile(filepath.Join(dir, "config.json"), []byte(`{"currentContext":"remote"}`), 0600); err != nil {
		t.Fatal(err)
	}
	if preferClassic([]string{"build", "."}) {
		t.Fatal("remote config")
	}
}
