package controlplane

import (
	"cmp"
	"crypto/rand"
	"encoding/base32"
	"fmt"
	"math"
	"slices"
	"strings"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
	core "k8s.io/api/core/v1"
)

type planRecord struct {
	Rank          int   `json:"rank"`
	MaxOwned      int32 `json:"max_owned"`
	MaxMemoryMB   int32 `json:"max_memory_mb"`
	Persistent    bool  `json:"persistent"`
	CustomDomains int   `json:"custom_domains"`
}

var defaultPlans = map[string]planRecord{
	"free": {Rank: 0, MaxOwned: 1, MaxMemoryMB: 2048, Persistent: true},
	"plus": {Rank: 1, MaxOwned: 3, MaxMemoryMB: 4096, Persistent: true, CustomDomains: 3},
	"pro":  {Rank: 2, MaxOwned: 10, MaxMemoryMB: 8192, Persistent: true, CustomDomains: 10},
}

type serverRecord struct {
	Server          *v1.Server    `json:"server"`
	BootTime        time.Duration `json:"boot_time,omitempty"`
	WakeOnPing      bool          `json:"wake_on_ping,omitempty"`
	LastPingWake    time.Time     `json:"last_ping_wake,omitempty"`
	LastGuestWake   time.Time     `json:"last_guest_wake,omitempty"`
	WakeRequestedAt time.Time     `json:"wake_requested_at,omitempty"`
	SnapshotPrefix  string        `json:"snapshot_prefix,omitempty"`
	Managed         bool          `json:"managed,omitempty"`
	Deleting        bool          `json:"deleting,omitempty"`
	OfficialKey     string        `json:"official_key,omitempty"`
	OfficialLost    bool          `json:"official_lost,omitempty"`
	// Retired mirrors the operator's RetirementConfirmed condition: the server
	// has no pod and gets none until its spec changes. A deleted or terminated
	// server keeps charging its owner's quota until this is set.
	Retired bool `json:"retired,omitempty"`
	// OverQuota marks a server the owner's current plan does not cover. It is
	// kept, hibernated and cannot be woken until the plan covers it again.
	OverQuota bool `json:"over_quota,omitempty"`
	// PlanExempt records an administrator's decision to create the server
	// outside the owner's plan limits.
	PlanExempt bool `json:"plan_exempt,omitempty"`
	// RequiredPlan and TemplateRegion capture the template's terms at creation.
	RequiredPlan   string `json:"required_plan,omitempty"`
	TemplateRegion string `json:"template_region,omitempty"`
	// SnapshotTarget is the object store holding this world's archives.
	SnapshotTarget SnapshotTarget `json:"snapshot_target,omitzero"`
	KubeUID        string         `json:"kube_uid,omitempty"`
	KubeVersion    string         `json:"kube_version,omitempty"`
}

type hostnameRecord struct {
	Verified  bool   `json:"verified"`
	Dedicated bool   `json:"dedicated,omitempty"`
	Token     string `json:"token,omitempty"`
	Target    string `json:"target,omitempty"`
	// PlanBlocked keeps a custom domain reserved but unroutable while the
	// owner's plan does not cover it. PlanExempt marks an administrator's claim.
	PlanBlocked bool `json:"plan_blocked,omitempty"`
	PlanExempt  bool `json:"plan_exempt,omitempty"`
	// ClaimedAt and LeaseUntil bound an unverified claim. VerifiedAt, CheckAfter
	// and Failures drive periodic revalidation of a verified route.
	ClaimedAt  time.Time `json:"claimed_at,omitzero"`
	LeaseUntil time.Time `json:"lease_until,omitzero"`
	VerifiedAt time.Time `json:"verified_at,omitzero"`
	CheckAfter time.Time `json:"check_after,omitzero"`
	Failures   int       `json:"failures,omitempty"`
}

type wakeRecord struct {
	Requested time.Time     `json:"requested"`
	Duration  time.Duration `json:"duration,omitempty"`
	Source    string        `json:"source"`
}

var encodedID = base32.NewEncoding("0123456789abcdefghjkmnpqrstvwxyz").WithPadding(base32.NoPadding)

// newServerID returns a 128-bit identifier. It is never reissued, so it also
// names the storage incarnation ("servers/<id>/") of a persistent world.
// Earlier 40-bit identifiers remain valid.
func newServerID() string {
	var bits [16]byte
	rand.Read(bits[:])
	return "srv-" + encodedID.EncodeToString(bits[:])
}

var reservedSlugs = map[string]bool{
	"admin": true, "api": true, "cdn": true, "controlplane": true, "discord": true,
	"join": true, "lobby": true, "mail": true, "minecraft": true, "nexus": true, "play": true,
	"proxy": true, "status": true, "support": true, "www": true,
}

func slugFromName(name string) string {
	var result strings.Builder
	for _, ch := range strings.ToLower(name) {
		if result.Len() >= 63 {
			break
		}
		switch {
		case ch >= 'a' && ch <= 'z', ch >= '0' && ch <= '9':
			result.WriteRune(ch)
		case result.Len() > 0 && !strings.HasSuffix(result.String(), "-"):
			result.WriteByte('-')
		}
	}
	return strings.TrimSuffix(result.String(), "-")
}

func reserveSlug(tx transaction, playDomain, explicit, displayName, serverID string) (string, error) {
	base := strings.ToLower(strings.TrimSpace(explicit))
	if explicit != "" {
		if !validLabel(base) || reservedSlugs[base] {
			return "", invalid("slug must be a valid, unreserved DNS label")
		}
	} else {
		base = slugFromName(displayName)
		if base == "" || reservedSlugs[base] {
			base = serverID
		}
	}
	candidate := base
	for retry := 0; retry < 8; retry++ {
		_, exists, err := tx.get(hostnames, candidate+"."+playDomain)
		if err != nil {
			return "", err
		}
		if !exists {
			exists, err = tx.slugInUse(candidate)
			if err != nil || !exists {
				return candidate, err
			}
		}
		if explicit != "" {
			return "", rpcError(connect.CodeAlreadyExists, "slug is already in use")
		}
		suffix := newServerID()[4:12]
		candidate = strings.TrimRight(base[:min(63-len(suffix)-1, len(base))], "-") + "-" + suffix
	}
	return "", rpcError(connect.CodeAlreadyExists, "could not allocate a unique slug")
}

func validLabel(label string) bool {
	if label == "" || len(label) > 63 || label[0] == '-' || label[len(label)-1] == '-' {
		return false
	}
	for _, ch := range label {
		if !(ch >= 'a' && ch <= 'z' || ch >= '0' && ch <= '9' || ch == '-') {
			return false
		}
	}
	return true
}

func kind(kind api.ServerKind) v1.ServerKind {
	switch kind {
	case api.KindLobby:
		return v1.ServerKind_SERVER_KIND_LOBBY
	case api.KindMinigame:
		return v1.ServerKind_SERVER_KIND_MINIGAME
	case api.KindPersistent:
		return v1.ServerKind_SERVER_KIND_PERSISTENT
	case api.KindCustomGame:
		return v1.ServerKind_SERVER_KIND_CUSTOM_GAME
	case api.KindLimbo:
		return v1.ServerKind_SERVER_KIND_LIMBO
	default:
		return v1.ServerKind_SERVER_KIND_UNSPECIFIED
	}
}

func serverPhase(phase api.ServerPhase) v1.ServerPhase {
	if phase == "" {
		phase = api.PhasePending
	}
	return v1.ServerPhase(v1.ServerPhase_value["SERVER_PHASE_"+strings.ToUpper(string(phase))])
}

func resources(memory int32, limits core.ResourceRequirements) *v1.Resources {
	memory = cmp.Or(memory, 1024)
	if limit := limits.Limits.Memory(); !limit.IsZero() {
		bytes := limit.Value()
		memory = int32(min(math.MaxInt32, (bytes-1)/(1<<20)+1))
	}
	cpu := limits.Limits.Cpu().MilliValue()
	if cpu == 0 {
		cpu = limits.Requests.Cpu().MilliValue()
	}
	return &v1.Resources{MemoryMb: memory, CpuMillis: int32(min(cpu, math.MaxInt32))}
}

func saveServer(tx transaction, record serverRecord) error {
	return put(tx, servers, record.Server.Id, record.Server.OwnerUuid, record)
}

func readServer(tx transaction, id string) (serverRecord, error) {
	if !validLabel(id) {
		return serverRecord{}, invalid("id must be a server DNS label")
	}
	record, found, err := get[serverRecord](tx, servers, id)
	if err != nil {
		return record, err
	}
	if !found || record.Deleting {
		return record, rpcError(connect.CodeNotFound, "server not found")
	}
	return record, nil
}

func hydrateServer(tx transaction, record serverRecord) (*v1.Server, error) {
	members, err := scan[string](tx, serverMembers, record.Server.Id)
	if err != nil {
		return nil, err
	}
	domains, err := scan[hostnameRecord](tx, hostnames, record.Server.Id)
	if err != nil {
		return nil, err
	}
	return projectServerRelations(record, members, domains), nil
}

func projectServerRelations(entry serverRecord, members []record[string], domains []record[hostnameRecord]) *v1.Server {
	entry.Server = proto.CloneOf(entry.Server)
	entry.Server.MemberUuids = make([]string, 0, len(members))
	for _, member := range members {
		entry.Server.MemberUuids = append(entry.Server.MemberUuids, member.value)
	}
	entry.Server.Hostnames = make([]string, 0, len(domains))
	entry.Server.PendingDomains = nil
	for _, domain := range domains {
		switch {
		case domain.value.routable():
			entry.Server.Hostnames = append(entry.Server.Hostnames, domain.id)
		case !domain.value.Dedicated:
			entry.Server.PendingDomains = append(entry.Server.PendingDomains, pendingDomain(domain.id, domain.value))
		}
	}
	projectOverQuota(entry.Server, entry.OverQuota)
	return entry.Server
}

func ownedCount(tx transaction, owner string) (int32, error) {
	records, err := scan[serverRecord](tx, servers, owner)
	if err != nil {
		return 0, err
	}
	var count int32
	for _, row := range records {
		if !chargesSlot(row.value) {
			continue
		}
		count++
	}
	return count, nil
}

// chargesSlot reports whether a server counts against its owner's plan. A
// deleted or terminated plan-covered server keeps counting until the operator
// confirms its runtime is gone.
func chargesSlot(record serverRecord) bool {
	if !enforced(record) {
		return false
	}
	if record.Deleting || record.Server.Phase == terminated {
		return !record.Retired
	}
	return true
}

func (r hostnameRecord) routable() bool { return r.Verified && !r.PlanBlocked }

// pendingDomain projects a reserved custom hostname that does not route yet.
// The row ID of a challenge carries the challenger's server ID after '#'.
func pendingDomain(id string, record hostnameRecord) *v1.PendingDomain {
	host, challenge := claimHost(id)
	domain := &v1.PendingDomain{
		Hostname: host, VerificationToken: record.Token, CnameTarget: record.Target,
		Challenge: challenge, PlanBlocked: record.PlanBlocked, Verified: record.Verified,
	}
	if !record.Verified && !record.LeaseUntil.IsZero() {
		domain.LeaseExpiresAt = timestamppb.New(record.LeaseUntil)
	}
	return domain
}

func playerPlan(tx transaction, player string) (string, planRecord, error) {
	profile, _, err := get[*v1.PlayerProfile](tx, players, player)
	if err != nil {
		return "", planRecord{}, err
	}
	id := cmp.Or(profile.GetPlan(), "free")
	p, err := namedPlan(tx, id)
	return id, p, err
}

func namedPlan(tx transaction, id string) (planRecord, error) {
	plan, found, err := get[planRecord](tx, plans, id)
	if err == nil && !found {
		err = fmt.Errorf("unknown plan %q", id)
	}
	return plan, err
}

func allowsPlayer(server *v1.Server, player string) bool {
	return server.Visibility != v1.Visibility_VISIBILITY_PRIVATE ||
		isOwnerOrMember(server, player)
}

func isOwnerOrMember(server *v1.Server, player string) bool {
	return player != "" && (server.OwnerUuid == player || slices.Contains(server.MemberUuids, player))
}

func allowsGuestWake(server *v1.Server, player string) bool {
	visibility := server.Visibility
	return player != "" && (visibility == v1.Visibility_VISIBILITY_PUBLIC ||
		visibility == v1.Visibility_VISIBILITY_UNLISTED) && server.Settings["wakeOnJoin"] != "false"
}

// publicServer is the directory projection. It keeps only the over-quota tag,
// which explains why a world is asleep, and never pending domain claims.
func publicServer(server *v1.Server) *v1.Server {
	public := &v1.Server{
		Id: server.Id, Slug: server.Slug, DisplayName: server.DisplayName,
		Description: server.Description, Kind: server.Kind, GameType: server.GameType,
		Visibility: server.Visibility, Hostnames: server.Hostnames, Phase: server.Phase,
		GameState: server.GameState, Region: server.Region,
		OnlinePlayers: server.OnlinePlayers, MaxPlayers: server.MaxPlayers,
	}
	if slices.Contains(server.Tags, overQuotaTag) {
		public.Tags = []string{overQuotaTag}
	}
	return public
}
