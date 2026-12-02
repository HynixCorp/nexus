package controlplane

import (
	"cmp"
	"context"
	"errors"
	"slices"
	"strings"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/jackc/pgx/v5"
	"google.golang.org/protobuf/types/known/timestamppb"
)

// pausedDeny is shown to a player whose login would have to wake a world that
// its owner's plan no longer covers.
const pausedDeny = "<red>This world is paused because its owner's plan no longer covers it."

// errOverQuota is returned to an owner or member who starts a paused server.
func errOverQuota() error {
	return rpcError(connect.CodeFailedPrecondition,
		"this server exceeds the owner's current plan; upgrade the plan or delete another server to use it")
}

// WriteBillingPlan applies a provider-verified plan in the caller's PostgreSQL
// transaction and reconciles what the new plan covers. A downgrade pauses the
// excess servers and custom domains. It never deletes a world.
func (s *Service) WriteBillingPlan(ctx context.Context, tx pgx.Tx, id, plan string) error {
	if _, err := tx.Exec(ctx, "SELECT pg_advisory_xact_lock($1)", metadataWriteLock); err != nil {
		return err
	}
	return s.applyPlan(ctx, postgresTx{ctx: ctx, tx: tx}, id, plan)
}

// applyPlan stores the player's plan and reconciles their entitlements.
func (s *Service) applyPlan(ctx context.Context, tx transaction, id, plan string) error {
	if _, err := namedPlan(tx, plan); err != nil {
		return err
	}
	profile, found, err := get[*v1.PlayerProfile](tx, players, id)
	if err != nil {
		return err
	}
	if !found {
		profile = &v1.PlayerProfile{Uuid: id, Locale: "en_US", FirstSeen: timestamppb.New(s.now())}
	}
	profile.Plan = plan
	if err := put(tx, players, id, plan, profile); err != nil {
		return err
	}
	_, err = s.reconcileEntitlements(ctx, tx, id)
	return err
}

// entitlements is the outcome of reconciling one owner's plan.
type entitlements struct {
	// over names the owner's servers that the plan does not cover.
	over map[string]bool
	// changed names servers whose routing or pause state changed.
	changed []string
}

// reconcileEntitlements recomputes which of the owner's servers and custom
// domains the current plan covers and persists every difference.
//
// A server still being retired holds its slot, because its pod may still run.
// The remaining slots go to the oldest servers. A server an administrator
// created for the player, or one the control plane does not manage, is never
// paused and takes no slot away from the player's own servers. A server beyond
// the slot count, the plan's memory limit, its template's plan or its region's
// plan is marked over quota and asked to stop: a persistent world hibernates
// with its snapshot and an ephemeral game terminates. The server record is
// retained. The mark clears when the allowance again covers a server that can
// still be started. Excess custom domains stay reserved with routing disabled.
func (s *Service) reconcileEntitlements(ctx context.Context, tx transaction, owner string) (entitlements, error) {
	result := entitlements{over: make(map[string]bool)}
	if owner == "" {
		return result, nil
	}
	_, plan, err := playerPlan(tx, owner)
	if err != nil {
		return result, err
	}
	owned, err := scan[serverRecord](tx, servers, owner)
	if err != nil {
		return result, err
	}
	slices.SortStableFunc(owned, func(a, b record[serverRecord]) int {
		return cmp.Or(cmp.Compare(slotPriority(a.value), slotPriority(b.value)),
			a.value.Server.GetCreatedAt().AsTime().Compare(b.value.Server.GetCreatedAt().AsTime()),
			cmp.Compare(a.id, b.id))
	})
	changed := make(map[string]bool)
	slots := hostingSlots{general: int64(plan.MaxOwned)}
	if slices.ContainsFunc(owned, func(item record[serverRecord]) bool {
		return privateGame(item.value.Server.Kind) && chargesSlot(item.value)
	}) {
		slots.private, err = s.extraPrivateSlots(ctx, tx, owner)
		if err != nil {
			return result, err
		}
	}
	for _, item := range owned {
		record := item.value
		if !chargesSlot(record) {
			// A retired quota-stopped game keeps its pause marker and data.
			// It has no running instance and releases its slot.
			if record.OverQuota && !record.Deleting && !(privateGame(record.Server.Kind) && enforced(record)) {
				record.OverQuota = false
				if err := saveServer(tx, record); err != nil {
					return result, err
				}
			}
			continue
		}
		if record.Deleting {
			// Its runtime is not confirmed gone, so it still holds the slot.
			slots.use(record.Server.Kind)
			continue
		}
		over, err := s.exceedsPlan(tx, record, plan, slots)
		if err != nil {
			return result, err
		}
		if !over {
			slots.use(record.Server.Kind)
		}
		result.over[item.id] = over
		if over == record.OverQuota {
			continue
		}
		record.OverQuota = over
		if over {
			desired := api.DesiredTerminated
			if record.Server.Kind == v1.ServerKind_SERVER_KIND_PERSISTENT {
				desired = api.DesiredHibernated
			}
			record.WakeRequestedAt = time.Time{}
			if err := stageOperation(tx, item.id, func(op *serverOperation) { op.Desired = desired }); err != nil {
				return result, err
			}
		}
		if err := saveServer(tx, record); err != nil {
			return result, err
		}
		changed[item.id] = true
	}
	blocked, err := s.reconcileDomains(tx, owned, plan)
	if err != nil {
		return result, err
	}
	for _, id := range blocked {
		changed[id] = true
	}
	for _, item := range owned {
		if !changed[item.id] {
			continue
		}
		record, found, err := get[serverRecord](tx, servers, item.id)
		if err != nil || !found {
			return result, err
		}
		server, err := hydrateServer(tx, record)
		if err != nil {
			return result, err
		}
		if err := s.queueLifecycle(tx, server, server.Phase, "updated"); err != nil {
			return result, err
		}
		result.changed = append(result.changed, item.id)
	}
	return result, nil
}

// slotPriority orders servers that hold a slot regardless of the plan first.
func slotPriority(record serverRecord) int {
	if record.Deleting {
		return 0
	}
	return 1
}

// enforced reports whether plan limits may pause this server.
func enforced(record serverRecord) bool {
	return record.Managed && !record.PlanExempt
}

type hostingSlots struct {
	general, private int64
}

func privateGame(kind v1.ServerKind) bool { return kind == v1.ServerKind_SERVER_KIND_CUSTOM_GAME }

func (s hostingSlots) available(kind v1.ServerKind) bool {
	return s.general > 0 || privateGame(kind) && s.private > 0
}

func (s *hostingSlots) use(kind v1.ServerKind) {
	if privateGame(kind) && s.private > 0 {
		s.private--
	} else {
		s.general--
	}
}

func (s *Service) exceedsPlan(tx transaction, record serverRecord, plan planRecord, slots hostingSlots) (bool, error) {
	server := record.Server
	if !slots.available(server.Kind) || server.GetResources().GetMemoryMb() > plan.MaxMemoryMB ||
		server.Kind == v1.ServerKind_SERVER_KIND_PERSISTENT && !plan.Persistent {
		return true, nil
	}
	required, templateRegion := record.RequiredPlan, record.TemplateRegion
	if required == "" {
		// Records created before these terms were captured use the template projection.
		template, _, err := get[api.ServerTemplateSpec](tx, templates, server.TemplateId)
		if err != nil {
			return false, err
		}
		required, templateRegion = template.RequiredPlan, template.Placement.Region
	}
	if rank, err := planRank(tx, required); err != nil || rank > plan.Rank {
		return err == nil, err
	}
	if server.Region != "" && server.Region != templateRegion {
		if rank, err := planRank(tx, s.regionPlans[server.Region]); err != nil || rank > plan.Rank {
			return err == nil, err
		}
	}
	return false, nil
}

// planRank returns a plan's rank, treating an empty or retired plan as free.
func planRank(tx transaction, id string) (int, error) {
	plan, _, err := get[planRecord](tx, plans, cmp.Or(id, "free"))
	return plan.Rank, err
}

// reconcileDomains applies the plan's custom-domain limit. Verified routes are
// kept before pending claims, then the oldest claims. It returns the servers
// whose routable hostnames changed.
func (s *Service) reconcileDomains(tx transaction, owned []record[serverRecord], plan planRecord) ([]string, error) {
	var domains []record[hostnameRecord]
	for _, server := range owned {
		if server.value.Deleting {
			continue
		}
		routes, err := scan[hostnameRecord](tx, hostnames, server.id)
		if err != nil {
			return nil, err
		}
		for _, route := range routes {
			if !route.value.Dedicated {
				domains = append(domains, route)
			}
		}
	}
	slices.SortStableFunc(domains, func(a, b record[hostnameRecord]) int {
		return cmp.Or(boolOrder(a.value.PlanExempt, b.value.PlanExempt), boolOrder(a.value.Verified, b.value.Verified),
			a.value.ClaimedAt.Compare(b.value.ClaimedAt), cmp.Compare(a.id, b.id))
	})
	var affected []string
	used := 0
	for _, domain := range domains {
		blocked := !domain.value.PlanExempt && used >= plan.CustomDomains
		if !blocked {
			used++
		}
		if blocked == domain.value.PlanBlocked {
			continue
		}
		domain.value.PlanBlocked = blocked
		if !blocked && !domain.value.Verified {
			// A blocked claim backed off without a lookup. Check it on the
			// verification worker's next pass so an upgrade routes promptly.
			domain.value.CheckAfter, domain.value.Failures = time.Time{}, 0
		}
		if err := put(tx, hostnames, domain.id, domain.group, domain.value); err != nil {
			return nil, err
		}
		if domain.value.Verified && !slices.Contains(affected, domain.group) {
			affected = append(affected, domain.group)
		}
	}
	return affected, nil
}

// boolOrder sorts true before false.
func boolOrder(a, b bool) int {
	switch {
	case a == b:
		return 0
	case a:
		return -1
	default:
		return 1
	}
}

// overQuota reconciles the owner's plan and reports whether it excludes this
// server. Every wake path calls it inside its write transaction.
func (s *Service) overQuota(ctx context.Context, tx transaction, record *serverRecord) (bool, error) {
	owner := record.Server.OwnerUuid
	if owner == "" {
		return false, nil
	}
	result, err := s.reconcileEntitlements(ctx, tx, owner)
	if err != nil {
		return false, err
	}
	record.OverQuota = result.over[record.Server.Id]
	projectOverQuota(record.Server, record.OverQuota)
	return record.OverQuota, nil
}

// reconcilePrivateGameSlots applies supporter expiry and revocation to running
// games even when the owner makes no new requests.
func (s *Service) reconcilePrivateGameSlots(ctx context.Context) error {
	owners := make(map[string]bool)
	if err := s.store.Read(ctx, func(tx transaction) error {
		rows, err := scan[serverRecord](tx, servers, "")
		for _, row := range rows {
			if server := row.value.Server; server.GetOwnerUuid() != "" && privateGame(server.Kind) && chargesSlot(row.value) {
				owners[server.OwnerUuid] = true
			}
		}
		return err
	}); err != nil {
		return err
	}
	var failures []error
	for owner := range owners {
		var result entitlements
		err := s.store.Write(ctx, func(tx transaction) error {
			var err error
			result, err = s.reconcileEntitlements(ctx, tx, owner)
			return err
		})
		if err != nil {
			if ctx.Err() != nil {
				return errors.Join(append(failures, ctx.Err())...)
			}
			failures = append(failures, err)
			continue
		}
		for _, id := range result.changed {
			s.hostCache.invalidate(id)
		}
	}
	return errors.Join(failures...)
}

// UsePlacementCatalog sets the regions players may request and the minimum
// plan for each, for example {"ewr": "free", "fra": "plus"}. A region outside
// the catalog can only be reached through a template that selects it.
func (s *Service) UsePlacementCatalog(regions map[string]string) { s.regionPlans = regions }

// ParsePlacementCatalog reads "region=plan" pairs separated by commas. A bare
// region is available to every plan.
func ParsePlacementCatalog(raw string) (map[string]string, error) {
	regions := make(map[string]string)
	for _, entry := range strings.Split(raw, ",") {
		entry = strings.TrimSpace(entry)
		if entry == "" {
			continue
		}
		region, plan, _ := strings.Cut(entry, "=")
		region, plan = strings.TrimSpace(region), cmp.Or(strings.TrimSpace(plan), "free")
		if !validLabel(region) || !validLabel(plan) {
			return nil, invalid("placement catalog entries must be region=plan pairs")
		}
		regions[region] = plan
	}
	return regions, nil
}

// checkRegion validates a requested region against the placement catalog and
// the creator's plan. The template's own region needs no catalog entry.
func (s *Service) checkRegion(tx transaction, owner, requested, templateRegion string) error {
	if requested == "" || requested == templateRegion {
		return nil
	}
	required, offered := s.regionPlans[requested]
	if !offered {
		return invalid("region is not offered for player servers")
	}
	_, plan, err := playerPlan(tx, owner)
	if err != nil {
		return err
	}
	needed, err := namedPlan(tx, required)
	if err != nil {
		return err
	}
	if plan.Rank < needed.Rank {
		return rpcError(connect.CodePermissionDenied, "region requires a higher plan")
	}
	return nil
}
