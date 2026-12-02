package controlplane

import (
	"cmp"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"maps"
	"slices"
	"strings"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/jackc/pgx/v5"
	core "k8s.io/api/core/v1"
	kerrors "k8s.io/apimachinery/pkg/api/errors"
	"k8s.io/apimachinery/pkg/api/resource"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

const officialRealmTag = "official-realm"

type officialServer struct {
	Enabled            *bool             `json:"enabled"`
	Template           string            `json:"template"`
	DisplayName        string            `json:"displayName"`
	Settings           map[string]string `json:"settings"`
	MemoryMB           int32             `json:"memoryMB"`
	IdleTimeoutSeconds int32             `json:"idleTimeoutSeconds"`
	Delete             bool              `json:"delete"`
	ExpectedServerID   string            `json:"expectedServerId"`
}

// UseOfficialServers validates the deployment's declarations before starting
// workers. The map is immutable for this process's lifetime.
func (s *Service) UseOfficialServers(raw string) error {
	if raw == "" {
		return nil
	}
	var realms map[string]officialServer
	decoder := json.NewDecoder(strings.NewReader(raw))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&realms); err != nil {
		return fmt.Errorf("decode officialServers: %w", err)
	}
	if err := decoder.Decode(new(any)); err != io.EOF || realms == nil {
		return errors.New("officialServers must contain one JSON object")
	}
	for key, realm := range realms {
		if !validLabel(key) || reservedSlugs[key] {
			return fmt.Errorf("officialServers key %q must be an unreserved DNS label", key)
		}
		if realm.Enabled != nil && !*realm.Enabled {
			continue
		}
		if realm.Delete {
			if !validLabel(realm.ExpectedServerID) {
				return fmt.Errorf("officialServers.%s deletion requires expectedServerId", key)
			}
			continue
		}
		if !validLabel(realm.Template) || realm.ExpectedServerID != "" ||
			realm.MemoryMB < 0 || realm.IdleTimeoutSeconds < 0 {
			return fmt.Errorf("officialServers.%s requires a valid template and nonnegative limits", key)
		}
		if err := validateServerText(realm.DisplayName, "", ""); err != nil {
			return fmt.Errorf("officialServers.%s: %w", key, err)
		}
	}
	s.officialServers = realms
	return nil
}

func (r officialServer) applyDefaults(spec *api.ServerTemplateSpec, resources *v1.Resources) error {
	if spec.Kind != api.KindPersistent && spec.Kind != api.KindMinigame {
		return invalid("official servers require a Persistent or Minigame template")
	}
	if spec.Kind != api.KindPersistent && r.IdleTimeoutSeconds != 0 {
		return invalid("only Persistent official servers may configure an idle timeout")
	}
	resources.MemoryMb = cmp.Or(r.MemoryMB, resources.MemoryMb)
	limit := resource.NewQuantity(int64(resources.MemoryMb)<<20, resource.BinarySI)
	if request := spec.Resources.Requests.Memory(); request.Cmp(*limit) > 0 {
		return invalid("official server memory limit is below the template request")
	}
	spec.Lifecycle.IdleTimeoutSeconds = r.IdleTimeoutSeconds
	spec.Lifecycle.IdleTimeoutSecondsSet = r.IdleTimeoutSeconds == 0
	spec.Lifecycle.MaxLifetimeSeconds = 0
	spec.Lifecycle.MaxLifetimeSecondsSet = true
	return nil
}

func setOfficialMemory(spec *api.MinecraftServerSpec, memoryMB int32) {
	spec.MemoryMB = memoryMB
	if spec.Resources.Limits == nil {
		spec.Resources.Limits = make(core.ResourceList)
	}
	spec.Resources.Limits[core.ResourceMemory] = *resource.NewQuantity(int64(memoryMB)<<20, resource.BinarySI)
}

func (s *Service) reconcileOfficialServers(ctx context.Context) error {
	ctx = context.WithValue(ctx, identityKey{}, platform.Claims{Role: "admin"})
	var failures []error
	for _, key := range slices.Sorted(maps.Keys(s.officialServers)) {
		realm := s.officialServers[key]
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if realm.Enabled != nil && !*realm.Enabled {
			continue
		}
		if err := s.reconcileOfficialServer(ctx, key, realm); err != nil {
			failures = append(failures, fmt.Errorf("official server %s: %w", key, err))
		}
	}
	return errors.Join(failures...)
}

func (s *Service) reconcileOfficialServer(ctx context.Context, key string, config officialServer) error {
	var record serverRecord
	if err := s.store.Read(ctx, func(tx transaction) error {
		var err error
		record, err = tx.officialRealm(key)
		return err
	}); err != nil {
		return err
	}
	if config.Delete {
		if record.Server == nil {
			return nil
		}
		if record.Server.Id != config.ExpectedServerID {
			return errors.New("expectedServerId does not match the current server")
		}
		_, err := s.deleteServer(ctx, &v1.DeleteServerRequest{Id: record.Server.Id}, key)
		if connect.CodeOf(err) == connect.CodeNotFound {
			return nil
		}
		return err
	}
	if record.Server == nil {
		_, err := s.createServer(ctx, &v1.CreateServerRequest{
			TemplateId: config.Template, Slug: key, DisplayName: config.DisplayName,
			Settings: config.Settings, Visibility: v1.Visibility_VISIBILITY_PUBLIC,
		}, &config)
		return err
	}
	if record.Deleting {
		return nil
	}
	if record.Server.TemplateId != config.Template {
		return errors.New("the template of an existing realm cannot be changed")
	}
	template, err := s.template(ctx, config.Template)
	if err != nil {
		return err
	}
	spec := template.Spec
	if kind(spec.Kind) != record.Server.Kind || spec.GameType != record.Server.GameType {
		return errors.New("the kind and game of an existing realm cannot be changed")
	}
	resources := templateMessage(template).DefaultResources
	if err := config.applyDefaults(&spec, resources); err != nil {
		return err
	}
	settings, err := templateSettings(spec, config.Settings, nil, false)
	if err != nil {
		return err
	}
	display := cmp.Or(strings.TrimSpace(config.DisplayName), spec.DisplayName, record.Server.Id)

	var cr api.MinecraftServer
	lookup := s.kube.Get(ctx, client.ObjectKey{Namespace: s.config.Namespace, Name: record.Server.Id}, &cr)
	if lookup != nil && !kerrors.IsNotFound(lookup) {
		return lookup
	}
	if lookup == nil && !officialResourceMatches(record, &cr) {
		return errors.New("the realm's MinecraftServer ID is occupied by another resource")
	}
	if lookup == nil && !cr.DeletionTimestamp.IsZero() {
		return nil
	}
	if lookup != nil && record.KubeUID != "" {
		// A lost watch event must not lead to a new server ID or fresh world.
		return s.finalizeDelete(ctx, record.Server.Id, record.KubeUID)
	}
	var staged bool
	err = s.store.Write(ctx, func(tx transaction) error {
		current, err := tx.officialRealm(key)
		if err != nil || current.Server == nil || current.Deleting || current.Server.Id != record.Server.Id ||
			current.KubeUID != record.KubeUID || current.OfficialLost != record.OfficialLost {
			return err
		}
		v := current.Server
		_, queued, err := tx.get(operations, v.Id)
		if err != nil {
			return err
		}
		// Complete any previously committed change before replacing its spec.
		if queued {
			return nil
		}
		needRuntime := lookup != nil ||
			cr.Spec.DisplayName != display || !maps.Equal(cr.Spec.Settings, settings) ||
			cr.Spec.MemoryMB != resources.MemoryMb || cr.Spec.Resources.Limits.Memory().Value() != int64(resources.MemoryMb)<<20 ||
			cr.Spec.Lifecycle.IdleTimeoutSeconds != spec.Lifecycle.IdleTimeoutSeconds ||
			!cr.Spec.Lifecycle.MaxLifetimeSecondsSet ||
			spec.Lifecycle.IdleTimeoutSeconds == 0 && !cr.Spec.Lifecycle.IdleTimeoutSecondsSet
		// A positive idle timeout leaves an idle hibernation in effect. An
		// always-on realm is brought back after a fully settled stop.
		wake := lookup == nil && config.IdleTimeoutSeconds == 0 && retirementConfirmed(&cr)
		changed := v.DisplayName != display || v.Resources.GetMemoryMb() != resources.MemoryMb ||
			v.Resources.GetCpuMillis() != resources.CpuMillis || !maps.Equal(v.Settings, settings)
		if needRuntime || wake {
			var op serverOperation
			op.Official = &officialRuntime{MemoryMB: resources.MemoryMb, IdleTimeoutSeconds: config.IdleTimeoutSeconds}
			op.DisplayName, op.Settings = &display, &settings
			if wake {
				op.Desired = api.DesiredRunning
			}
			if lookup != nil {
				spec.Persistence.SnapshotPrefix = current.SnapshotPrefix
				spec.Persistence.Mode = api.PersistenceEphemeral
				if current.SnapshotPrefix != "" {
					spec.Persistence.Mode = api.PersistenceSnapshot
				}
				spec.Lifecycle.DesiredState = api.DesiredRunning
				op.Create = &api.MinecraftServerSpec{
					ServerID: v.Id, TemplateRef: v.TemplateId, Kind: spec.Kind, GameType: v.GameType,
					MaxPlayers: v.MaxPlayers, Persistence: spec.Persistence, Lifecycle: spec.Lifecycle,
					Placement: api.PlacementSpec{Region: v.Region},
				}
			}
			if err := stageOperation(tx, v.Id, func(item *serverOperation) {
				op.Revision = item.Revision
				*item = op
			}); err != nil {
				return err
			}
			staged = true
		}
		if !changed {
			return nil
		}
		v.DisplayName, v.Settings, v.Resources = display, settings, resources
		if err := saveServer(tx, current); err != nil {
			return err
		}
		response, err := hydrateServer(tx, current)
		if err != nil {
			return err
		}
		return s.queueLifecycle(tx, response, v.Phase, "updated")
	})
	if err == nil && staged {
		s.hostCache.invalidate(record.Server.Id)
		s.tryApply(ctx, record.Server.Id)
	}
	return err
}

func (tx postgresTx) officialRealm(key string) (serverRecord, error) {
	var data []byte
	err := tx.tx.QueryRow(tx.ctx, "SELECT document FROM servers WHERE document->>'official_key' = $1", key).Scan(&data)
	var record serverRecord
	if errors.Is(err, pgx.ErrNoRows) {
		return record, nil
	}
	if err != nil {
		return record, err
	}
	err = json.Unmarshal(data, &record)
	return record, err
}

func (tx memoryTx) officialRealm(key string) (serverRecord, error) {
	// Official keys equal their reserved slugs, so an owner-scoped server with
	// the same name can never be mistaken for a declaration.
	for _, row := range tx.data[servers] {
		if row.group != "" {
			continue
		}
		var record serverRecord
		if err := json.Unmarshal(row.data, &record); err != nil {
			return record, err
		}
		if record.OfficialKey == key {
			return record, nil
		}
	}
	return serverRecord{}, nil
}
