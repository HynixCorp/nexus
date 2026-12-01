package autoscaler

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
)

// Each SDK talks to a real HTTP test listener. Create is deliberately retried,
// then inventory is retagged to ensure Delete refuses a changed owner.
func TestCloudProviders(t *testing.T) {
	for _, kind := range []api.NodeProvider{api.ProviderLinode, api.ProviderVultr} {
		t.Run(string(kind), func(t *testing.T) {
			p := testPool("cheap", 10).pool
			p.Spec.Provider = kind
			p.Spec.Image = "2284"
			ctx := context.Background()
			name := "cheap-ab12345678"
			tags := ownership{p}.tags(name)
			var item map[string]any
			creates, deletes := 0, 0
			h := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.Header.Get("Authorization") != "Bearer test-token" {
					t.Errorf("incorrect authorization")
				}
				w.Header().Set("Content-Type", "application/json")
				single := func() {
					if kind == api.ProviderVultr {
						json.NewEncoder(w).Encode(map[string]any{"instance": item})
					} else {
						json.NewEncoder(w).Encode(item)
					}
				}
				switch r.Method {
				case "POST":
					creates++
					var req map[string]any
					if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
						t.Error(err)
					}
					if req["label"] != name {
						t.Error("lost label")
					}
					b, _ := json.Marshal(req["tags"])
					want, _ := json.Marshal(tags)
					if string(b) != string(want) {
						t.Error("lost ownership tags")
					}
					data := req["user_data"]
					if kind == api.ProviderLinode {
						data = req["metadata"].(map[string]any)["user_data"]
						if req["firewall_id"] != float64(7) || req["root_pass"] == "" {
							t.Error("missing firewall or password")
						}
					} else if req["firewall_group_id"] != "7" {
						t.Error("missing firewall")
					}
					if data != base64.StdEncoding.EncodeToString([]byte("config")) {
						t.Error("incorrect user data encoding")
					}
					item = map[string]any{"label": name, "tags": tags, "id": 42}
					if kind == api.ProviderVultr {
						item["id"] = "42"
					}
					single()
				case "GET":
					if strings.HasSuffix(r.URL.Path, "/42") {
						if item == nil {
							w.WriteHeader(404)
							w.Write([]byte(`{"errors":[{"reason":"absent"}],"error":"absent"}`))
							return
						}
						single()
						return
					}
					all := []map[string]any{{"label": "foreign", "tags": []string{"other"}}}
					if item != nil {
						all = append(all, item)
					}
					if kind == api.ProviderVultr {
						json.NewEncoder(w).
							Encode(map[string]any{"instances": all, "meta": map[string]any{"total": len(all), "links": map[string]string{}}})
					} else {
						json.NewEncoder(w).Encode(map[string]any{"data": all, "page": 1, "pages": 1, "results": len(all)})
					}
				case "DELETE":
					deletes++
					item = nil
					w.WriteHeader(204)
				default:
					t.Errorf("unexpected method %s", r.Method)
					w.WriteHeader(405)
				}
			}))
			defer h.Close()
			pr, err := cloudProvider(p, "test-token", "7")
			if err != nil {
				t.Fatal(err)
			}
			switch c := pr.(type) {
			case *vultrProvider:
				if err := c.api.SetBaseURL(h.URL); err != nil {
					t.Fatal(err)
				}
			case *linodeProvider:
				c.api.SetBaseURL(h.URL)
			}
			for j := 0; j < 2; j++ {
				i, err := pr.Create(ctx, name, []byte("config"))
				if err != nil || i.ID != "42" {
					t.Fatalf("create: %v %v", i, err)
				}
			}
			got, err := pr.List(ctx)
			if err != nil || len(got) != 1 {
				t.Fatalf("list: %v %v", got, err)
			}
			item["tags"] = []string{"foreign"}
			if err := pr.Delete(ctx, "42"); !errors.Is(err, errOwnership) {
				t.Fatalf("retagged: %v", err)
			}
			item["tags"] = tags
			for j := 0; j < 2; j++ {
				if err := pr.Delete(ctx, "42"); err != nil {
					t.Fatal(err)
				}
			}
			if creates != 1 || deletes != 1 {
				t.Fatalf("creates %d, deletes %d", creates, deletes)
			}
		})
	}
}

func TestVultrPaginationAndInventoryErrors(t *testing.T) {
	p := testPool("cheap", 10).pool
	cloud, err := cloudProvider(p, "test-token", "group")
	if err != nil {
		t.Fatal(err)
	}
	v := cloud.(*vultrProvider)
	status := http.StatusOK
	pages := 0
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		if status != http.StatusOK {
			w.WriteHeader(status)
			w.Write([]byte(`{"error":"secret response fixture"}`))
			return
		}
		pages++
		if r.URL.Query().Get("tag") != v.tag() {
			t.Error("inventory request lost owner tag")
		}
		next := "next"
		name := "cheap-first"
		if r.URL.Query().Get("cursor") == "next" {
			next = ""
			name = "cheap-second"
		}
		json.NewEncoder(w).Encode(map[string]any{
			"instances": []map[string]any{{"id": name, "label": name, "tags": v.tags(name)}},
			"meta":      map[string]any{"total": 2, "links": map[string]string{"next": next}},
		})
	}))
	defer server.Close()
	if err := v.api.SetBaseURL(server.URL); err != nil {
		t.Fatal(err)
	}
	items, err := v.List(context.Background())
	if err != nil || pages != 2 || len(items) != 2 {
		t.Fatalf("incomplete inventory: %v %v", items, err)
	}
	status = http.StatusForbidden
	if _, err := v.List(context.Background()); err == nil || !strings.Contains(err.Error(), "403") || strings.Contains(err.Error(), "secret") {
		t.Fatalf("unexpected inventory error: %v", err)
	}
}
