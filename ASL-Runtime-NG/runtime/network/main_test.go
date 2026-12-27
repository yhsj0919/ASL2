package main

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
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
