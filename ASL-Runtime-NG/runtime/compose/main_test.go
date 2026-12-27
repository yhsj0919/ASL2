package main

import (
	"encoding/json"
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

func TestBuildTransport(t *testing.T) {
	for _, cmd := range []string{"build --network none .", "build --network=host .", "build --builder custom .", "run test"} {
		if got := strings.Join(buildArgs(strings.Fields(cmd)), " "); got != cmd {
			t.Errorf("changed explicit option: %s", got)
		}
	}
	if got := strings.Join(buildArgs([]string{"build", "."}), " "); got != "build --network=host ." {
		t.Fatal(got)
	}
	isolated, normal := obj{"network": "none"}, obj{"context": "."}
	spec := obj{"services": obj{"offline": obj{"build": isolated}, "web": obj{"build": normal}}}
	if !composeDefault(spec) || isolated["network"] != "none" || normal["network"] != "host" || composeDefault(spec) {
		t.Fatal(spec)
	}
}
