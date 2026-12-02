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
	const source = "https://code.example/nexus/tree/built"
	manifest := renderChart(t, "--set-string", "global.sourceUrl="+source)
	raw, err := os.ReadFile(manifest)
	must(t, err)
	if count := bytes.Count(raw, []byte(`name: NEXUS_SOURCE_URL, value: "`+source+`"`)); count != 3 {
		t.Fatalf("source offer URL found in %d deployments, want control plane, operator, and proxy", count)
	}
}
