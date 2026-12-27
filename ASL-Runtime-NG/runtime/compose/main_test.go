package main

import (
	"encoding/json"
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
