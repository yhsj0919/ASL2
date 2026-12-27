package main

import (
	"encoding/json"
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
		if tc.expected == "bridge" && labels[label] != id || tc.expected == "none" && labels[label] != nil {
			t.Fatal(labels)
		}
	}
}
