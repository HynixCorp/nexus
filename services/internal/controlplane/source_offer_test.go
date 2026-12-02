package controlplane

import (
	"bytes"
	"net/http"
	"net/http/httptest"
	"os"
	"testing"
)

func TestSourceOfferRedirect(t *testing.T) {
	for _, tc := range []struct{ configured, want string }{
		{"", defaultSourceURL},
		{"https://code.example/nexus/tree/cb97?view=source#files", "https://code.example/nexus/tree/cb97?view=source#files"},
	} {
		s, _ := testService(t)
		var err error
		s.config.SourceURL, err = sourceURL(tc.configured)
		must(t, err)
		result := httptest.NewRecorder()
		handler := s.Handler(nil, nil)
		handler.ServeHTTP(result, httptest.NewRequest(http.MethodGet, "/source", nil))
		if result.Code != http.StatusFound || result.Header().Get("Location") != tc.want ||
			result.Header().Get("Cache-Control") != "no-store" {
			t.Fatalf("source offer: status=%d headers=%v", result.Code, result.Header())
		}
	}
	for _, invalid := range []string{"//code.example", "javascript:alert(1)", "https://user@code.example/nexus"} {
		if _, err := sourceURL(invalid); err == nil {
			t.Errorf("source URL %q accepted", invalid)
		}
	}
}

func TestChartSourceOfferConfiguresAllEntryPoints(t *testing.T) {
	const custom = "https://code.example/nexus/tree/built"
	for _, tc := range []struct {
		name string
		args []string
		want string
	}{
		{"custom", []string{"--set-string", "global.sourceUrl=" + custom}, custom},
		{"legacy values", []string{"--set-json", "global.sourceUrl=null"}, defaultSourceURL},
	} {
		t.Run(tc.name, func(t *testing.T) {
			manifest := renderChart(t, tc.args...)
			raw, err := os.ReadFile(manifest)
			must(t, err)
			if count := bytes.Count(raw, []byte(`name: NEXUS_SOURCE_URL, value: "`+tc.want+`"`)); count != 3 {
				t.Fatalf("source offer URL found in %d deployments, want control plane, operator, and proxy", count)
			}
		})
	}
}
