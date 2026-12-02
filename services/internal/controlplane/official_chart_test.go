package controlplane

import (
	"bufio"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"

	apps "k8s.io/api/apps/v1"
	"k8s.io/apimachinery/pkg/apis/meta/v1/unstructured"
	"k8s.io/apimachinery/pkg/util/yaml"
	sigsyaml "sigs.k8s.io/yaml"
)

func TestChartOfficialRealmsAreControlPlaneDeclarations(t *testing.T) {
	chart := filepath.Join("..", "..", "..", "deploy", "helm", "nexus")
	for _, enabled := range []bool{false, true} {
		args := []string{"-f", filepath.Join(chart, "values-dev.yaml")}
		if enabled {
			args = append(args, "--set", "officialServers.skyblock-1.enabled=true")
		}
		rendered, err := os.Open(renderChart(t, args...))
		must(t, err)
		t.Cleanup(func() { _ = rendered.Close() })
		reader := yaml.NewYAMLReader(bufio.NewReader(rendered))
		templates := make(map[string]bool)
		var configuration string
		for {
			raw, err := reader.Read()
			if errors.Is(err, io.EOF) {
				break
			}
			must(t, err)
			var doc unstructured.Unstructured
			must(t, sigsyaml.Unmarshal(raw, &doc.Object))
			switch doc.GetKind() {
			case "MinecraftServer":
				t.Fatalf("chart directly rendered MinecraftServer %s", doc.GetName())
			case "ServerTemplate":
				templates[doc.GetName()] = doc.GetAnnotations()[sessionResultsAnnotation] == "enabled"
			case "Deployment":
				if strings.HasSuffix(doc.GetName(), "-controlplane") {
					var deployment apps.Deployment
					must(t, sigsyaml.Unmarshal(raw, &deployment))
					for _, container := range deployment.Spec.Template.Spec.Containers {
						for _, variable := range container.Env {
							if variable.Name == "NEXUS_OFFICIAL_SERVERS" {
								configuration = variable.Value
							}
						}
					}
				}
			}
		}
		for _, game := range []string{"skyblock", "prison", "lifesteal", "kitpvp"} {
			if !templates[game] {
				t.Errorf("template %s did not opt into session results", game)
			}
		}
		s, _ := testService(t)
		must(t, s.UseOfficialServers(configuration))
		if len(s.officialServers) != 4 {
			t.Fatalf("the control plane did not get the four dev declarations: %s", configuration)
		}
		for key, official := range s.officialServers {
			want := key == "skyblock-1" && enabled
			if official.Enabled == nil || *official.Enabled != want {
				t.Errorf("realm %s enabled = %v, want %t", key, official.Enabled, want)
			}
		}
	}
}
