package autoscaler

import (
	"bytes"
	"os"
	"testing"

	"sigs.k8s.io/yaml"
)

func TestBootstrapGolden(t *testing.T) {
	for _, network := range []string{"tailscale", "wireguard"} {
		t.Run(network, func(t *testing.T) {
			p := testPool("cheap", 10).pool
			p.Spec.Bootstrap.Network = network
			name := "cheap-0011223344"
			secret := map[string][]byte{
				"token":            []byte("test-only"),
				"wg." + name:       []byte("[Interface]\nAddress=10.0.0.10/32"),
				"tailscaleAuthKey": []byte("test-auth"),
			}
			got, err := renderBootstrap(p, name, secret)
			if err != nil {
				t.Fatal(err)
			}
			var doc map[string]any
			if err = yaml.UnmarshalStrict(got, &doc); err != nil {
				t.Fatal(err)
			}
			file := "testdata/" + network + ".golden"
			want, err := os.ReadFile(file)
			if err != nil {
				t.Fatal(err)
			}
			if !bytes.Equal(got, want) {
				t.Error("bootstrap differs from " + file)
			}
			if network == "wireguard" {
				if _, err := nextName(p, secret, map[string]bool{name: true}); err == nil {
					t.Error("allocated occupied peer")
				}
			}
		})
	}
}
