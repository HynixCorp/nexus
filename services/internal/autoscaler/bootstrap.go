package autoscaler

import (
	"bytes"
	"crypto/rand"
	_ "embed"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"regexp"
	"sort"
	"strings"
	"text/template"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
)

//go:embed cloud-init.tmpl
var cloudInit string
var bootstrapTemplate = template.Must(template.New("cloud-init").Parse(cloudInit))
var pinned = regexp.MustCompile(`^v[0-9]+\.[0-9]+\.[0-9]+\+k3s[0-9]+$`)
var slot = regexp.MustCompile(`^[0-9a-f]{10}$`)

func nextName(p *api.NodePool, secret map[string][]byte, occupied map[string]bool) (string, error) {
	if p.Spec.Bootstrap.Network == "wireguard" {
		var names []string
		prefix := "wg." + p.Name + "-"
		for k := range secret {
			if strings.HasPrefix(k, prefix) && slot.MatchString(strings.TrimPrefix(k, prefix)) &&
				!occupied[strings.TrimPrefix(k, "wg.")] {
				names = append(names, strings.TrimPrefix(k, "wg."))
			}
		}
		sort.Strings(names)
		if len(names) == 0 {
			return "", errors.New("no free WireGuard peer slots")
		}
		return names[0], nil
	}
	for {
		b := make([]byte, 5)
		rand.Read(b)
		name := p.Name + "-" + hex.EncodeToString(b)
		if !occupied[name] {
			return name, nil
		}
	}
}

func renderBootstrap(p *api.NodePool, name string, secret map[string][]byte) ([]byte, error) {
	b := p.Spec.Bootstrap
	u, err := url.Parse(b.JoinURL)
	if err != nil || u.Scheme != "https" || u.Host == "" || u.User != nil {
		return nil, errors.New("bootstrap joinURL must be HTTPS")
	}
	if !pinned.MatchString(b.K3sVersion) || len(secret["token"]) == 0 {
		return nil, errors.New("bootstrap requires pinned k3sVersion and token")
	}
	iface, path, key := "tailscale0", "/run/nexus-tailscale-key", "tailscaleAuthKey"
	switch b.Network {
	case "", "tailscale":
	case "wireguard":
		iface, path, key = "wg0", "/etc/wireguard/wg0.conf", "wg."+name
	default:
		return nil, errors.New("unknown bootstrap network")
	}
	if len(secret[key]) == 0 {
		return nil, fmt.Errorf("bootstrap secret missing %s", key)
	}
	n := templateNode(p, name)
	var labels, taints []string
	for k, v := range n.Labels {
		labels = append(labels, k+"="+v)
	}
	sort.Strings(labels)
	for _, t := range n.Spec.Taints {
		taints = append(taints, t.ToString())
	}
	config, _ := json.Marshal(
		map[string]any{
			"server":        b.JoinURL,
			"token-file":    "/etc/rancher/k3s/agent-token",
			"node-name":     name,
			"node-label":    labels,
			"node-taint":    taints,
			"flannel-iface": iface,
		},
	)
	enc := base64.StdEncoding.EncodeToString
	var buf bytes.Buffer
	err = bootstrapTemplate.Execute(
		&buf,
		map[string]string{
			"Config":        enc(config),
			"Token":         enc(secret["token"]),
			"NetworkConfig": enc(secret[key]),
			"Path":          path,
			"Iface":         iface,
			"Version":       b.K3sVersion,
		},
	)
	return buf.Bytes(), err
}
