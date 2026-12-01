// Package operator reconciles the namespaced Nexus game server resources.
package operator

import (
	"cmp"
	"fmt"
	"maps"
	"net/url"
	"path"
	"strings"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	core "k8s.io/api/core/v1"
	"k8s.io/apimachinery/pkg/util/validation"
)

func validateTemplate(t *api.ServerTemplate) error {
	s := &t.Spec
	switch s.Kind {
	case api.KindPersistent, api.KindLobby, api.KindMinigame, api.KindCustomGame, api.KindLimbo:
	default:
		return fmt.Errorf("unsupported server kind %q", s.Kind)
	}
	if err := validatePersistence(s.Kind, cmp.Or(s.Persistence.Mode, api.PersistenceEphemeral)); err != nil {
		return err
	}
	if strings.TrimSpace(s.Image) == "" || strings.TrimSpace(s.GameType) == "" {
		return fmt.Errorf("image and gameType are required")
	}
	if errors := validation.IsValidLabelValue(s.GameType); len(errors) > 0 {
		return fmt.Errorf("invalid gameType label: %s", errors[0])
	}
	if s.MemoryMB < 0 || s.MaxPlayers < 0 || s.Lifecycle.IdleTimeoutSeconds < 0 || s.Lifecycle.MaxLifetimeSeconds < 0 || s.Persistence.RetainSnapshots < 0 || s.Persistence.BackupIntervalSeconds < 0 {
		return fmt.Errorf("negative limits, timeouts or retention")
	}
	for _, p := range s.Plugins {
		if path.Base(p) != p || !strings.HasSuffix(p, ".jar") || strings.ContainsAny(p, ",\\") {
			return fmt.Errorf("invalid plugin filename %q", p)
		}
	}
	for _, f := range s.Files {
		u, err := url.Parse(f.Source)
		if err != nil || u.Host == "" || u.User != nil || u.Fragment != "" || (u.Scheme != "s3" && u.Scheme != "https" && u.Scheme != "configmap") {
			return fmt.Errorf("unsupported template file source %q", f.Source)
		}
		if u.Scheme == "configmap" {
			key := strings.TrimPrefix(u.Path, "/")
			if len(validation.IsDNS1123Subdomain(u.Host)) > 0 || len(validation.IsConfigMapKey(key)) > 0 || u.RawQuery != "" {
				return fmt.Errorf("invalid ConfigMap template reference %q", f.Source)
			}
		}
		if u.Scheme == "s3" && (len(strings.TrimPrefix(u.Path, "/")) == 0 || u.RawQuery != "") {
			return fmt.Errorf("S3 template source requires a bucket and key")
		}
		if f.Path == "" || path.IsAbs(f.Path) || strings.Contains("/"+f.Path+"/", "/../") || strings.Contains(f.Path, "\\") {
			return fmt.Errorf("invalid template file destination %q", f.Path)
		}
	}
	keys := map[string]bool{}
	for _, o := range s.Options {
		if o.Key == "" || keys[o.Key] {
			return fmt.Errorf("empty or duplicate option key %q", o.Key)
		}
		keys[o.Key] = true
		switch o.Type {
		case "int", "bool", "string":
		case "enum", "multi_enum":
			if len(o.Choices) == 0 {
				return fmt.Errorf("option %q needs choices", o.Key)
			}
		default:
			return fmt.Errorf("invalid option type %q", o.Type)
		}
	}
	return nil
}

func validatePersistence(kind api.ServerKind, mode api.PersistenceMode) error {
	if (kind == api.KindPersistent && mode != api.PersistenceSnapshot) || (kind != api.KindPersistent && mode != api.PersistenceEphemeral) {
		return fmt.Errorf("server kind %s cannot use persistence %s", kind, mode)
	}
	return nil
}

func overlay(base, override map[string]string) map[string]string {
	m := map[string]string{}
	maps.Copy(m, base)
	maps.Copy(m, override)
	return m
}

func placement(base, p api.PlacementSpec) api.PlacementSpec {
	p.Region = cmp.Or(p.Region, base.Region)
	p.NodePool = cmp.Or(p.NodePool, base.NodePool)
	p.PriorityClassName = cmp.Or(p.PriorityClassName, base.PriorityClassName)
	p.NodeSelector = overlay(base.NodeSelector, p.NodeSelector)
	p.Tolerations = append(append([]core.Toleration{}, base.Tolerations...), p.Tolerations...)
	return p
}

func resolve(server *api.MinecraftServer, t *api.ServerTemplate) api.MinecraftServerSpec {
	s := server.Spec.DeepCopy()
	d := &t.Spec
	s.Kind = cmp.Or(s.Kind, d.Kind)
	s.GameType = cmp.Or(s.GameType, d.GameType)
	s.Image = cmp.Or(s.Image, d.Image)
	s.DisplayName = cmp.Or(s.DisplayName, d.DisplayName, server.Name)
	s.MemoryMB = cmp.Or(s.MemoryMB, d.MemoryMB, 1024)
	s.MaxPlayers = cmp.Or(s.MaxPlayers, d.MaxPlayers, 20)
	s.Settings = overlay(d.DefaultSettings, s.Settings)
	resources := d.Resources.DeepCopy()
	if resources.Requests == nil {
		resources.Requests = core.ResourceList{}
	}
	if resources.Limits == nil {
		resources.Limits = core.ResourceList{}
	}
	maps.Copy(resources.Requests, s.Resources.Requests)
	maps.Copy(resources.Limits, s.Resources.Limits)
	if len(s.Resources.Claims) > 0 {
		resources.Claims = s.Resources.Claims
	}
	s.Resources = *resources
	s.Persistence.Mode = cmp.Or(s.Persistence.Mode, d.Persistence.Mode, api.PersistenceEphemeral)
	s.Persistence.SnapshotPrefix = cmp.Or(s.Persistence.SnapshotPrefix, d.Persistence.SnapshotPrefix, "servers/"+server.Name+"/")
	s.Persistence.RetainSnapshots = cmp.Or(s.Persistence.RetainSnapshots, d.Persistence.RetainSnapshots, 5)
	if !s.Persistence.BackupIntervalSecondsSet && s.Persistence.BackupIntervalSeconds == 0 {
		s.Persistence.BackupIntervalSeconds = d.Persistence.BackupIntervalSeconds
		if s.Persistence.Mode == api.PersistenceSnapshot && s.Persistence.BackupIntervalSeconds == 0 && !d.Persistence.BackupIntervalSecondsSet {
			s.Persistence.BackupIntervalSeconds = 900
		}
	}
	if !s.Lifecycle.IdleTimeoutSecondsSet && s.Lifecycle.IdleTimeoutSeconds == 0 {
		s.Lifecycle.IdleTimeoutSeconds = d.Lifecycle.IdleTimeoutSeconds
	}
	if !s.Lifecycle.MaxLifetimeSecondsSet && s.Lifecycle.MaxLifetimeSeconds == 0 {
		s.Lifecycle.MaxLifetimeSeconds = d.Lifecycle.MaxLifetimeSeconds
	}
	s.Placement = placement(d.Placement, s.Placement)
	return *s
}
