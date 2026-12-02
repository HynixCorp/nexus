package controlplane

import (
	"context"
	"errors"
	"fmt"
	"os"
	"regexp"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/billing"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"google.golang.org/protobuf/proto"
	kerrors "k8s.io/apimachinery/pkg/api/errors"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

// stores runs a contract against the memory store and, when
// NEXUS_TEST_POSTGRES_URL is set, against PostgreSQL in a throwaway schema.
func stores(t *testing.T, run func(t *testing.T, store Store)) {
	t.Run("memory", func(t *testing.T) { run(t, NewMemoryStore()) })
	t.Run("postgres", func(t *testing.T) {
		url := os.Getenv("NEXUS_TEST_POSTGRES_URL")
		if url == "" {
			t.Skip("NEXUS_TEST_POSTGRES_URL is not set")
		}
		pool, err := pgxpool.New(t.Context(), url)
		must(t, err)
		t.Cleanup(pool.Close)
		schema := pgx.Identifier{"controlplane_test_" + strings.ReplaceAll(uuid.NewString(), "-", "")}.Sanitize()
		_, err = pool.Exec(t.Context(), "CREATE SCHEMA "+schema)
		must(t, err)
		t.Cleanup(func() {
			if _, err := pool.Exec(context.Background(), "DROP SCHEMA "+schema+" CASCADE"); err != nil {
				t.Error(err)
			}
		})
		cfg, err := pgxpool.ParseConfig(url)
		must(t, err)
		cfg.ConnConfig.RuntimeParams["search_path"] = schema
		isolated, err := pgxpool.NewWithConfig(t.Context(), cfg)
		must(t, err)
		t.Cleanup(isolated.Close)
		_, err = NewPostgresStore(t.Context(), isolated)
		must(t, err)
		store, err := NewPostgresStore(t.Context(), isolated)
		must(t, err)
		run(t, store)
	})
}

// setPlan changes a player's plan the way the billing webhook does. On
// PostgreSQL it goes through the billing store and the service's plan writer.
func setPlan(t *testing.T, s *Service, player, plan string) {
	t.Helper()
	database, ok := s.store.(*postgresStore)
	if !ok {
		must(t, s.store.Write(t.Context(), func(tx transaction) error { return s.applyPlan(t.Context(), tx, player, plan) }))
		return
	}
	accounts, err := billing.NewPostgresStore(t.Context(), database.pool, s.WriteBillingPlan)
	must(t, err)
	must(t, accounts.WithAccount(t.Context(), player, func(account billing.Account) error { return account.SetPlan(plan) }))
}

func ownedServers(t *testing.T, s *Service, owner string) map[string]*v1.Server {
	t.Helper()
	list, err := s.ListServers(lobby(t), connect.NewRequest(&v1.ListServersRequest{OwnerUuid: owner, ViewerUuid: owner}))
	must(t, err)
	result := make(map[string]*v1.Server)
	for _, server := range list.Msg.Servers {
		result[server.Id] = server
	}
	return result
}

func desired(t *testing.T, s *Service, id string) api.DesiredState {
	t.Helper()
	must(t, s.applyPending(t.Context()))
	return kubeServer(t, s, id).Spec.Lifecycle.DesiredState
}

func start(t *testing.T, s *Service, id, player string) (*v1.Server, error) {
	t.Helper()
	reply, err := s.StartServer(lobby(t), connect.NewRequest(&v1.StartServerRequest{Id: id, ActorUuid: player}))
	if err != nil {
		return nil, err
	}
	return reply.Msg.Server, nil
}

func profile(t *testing.T, s *Service, player string) *v1.PlayerProfile {
	t.Helper()
	reply, err := s.GetProfile(lobby(t), connect.NewRequest(&v1.GetProfileRequest{Uuid: player}))
	must(t, err)
	return reply.Msg.Profile
}

// zoneDNS is a mutable DNS view keyed by hostname.
type zoneDNS struct {
	mu    sync.Mutex
	txt   map[string]string
	alias map[string]string
	fail  bool
}

func (z *zoneDNS) set(host, token, alias string) {
	z.mu.Lock()
	defer z.mu.Unlock()
	if z.txt == nil {
		z.txt, z.alias = make(map[string]string), make(map[string]string)
	}
	z.txt["_nexus-verify."+host+"."], z.alias[host] = token, alias
}

func (z *zoneDNS) outage(fail bool) {
	z.mu.Lock()
	defer z.mu.Unlock()
	z.fail = fail
}

func (z *zoneDNS) LookupTXT(_ context.Context, name string) ([]string, error) {
	z.mu.Lock()
	defer z.mu.Unlock()
	if z.fail {
		return nil, errors.New("resolver unavailable")
	}
	return []string{z.txt[name]}, nil
}

func (z *zoneDNS) LookupAlias(_ context.Context, host string) (string, error) {
	z.mu.Lock()
	defer z.mu.Unlock()
	if z.fail {
		return "", errors.New("resolver unavailable")
	}
	return z.alias[host], nil
}

func claim(t *testing.T, s *Service, server *v1.Server, host string) *v1.AddCustomDomainResponse {
	t.Helper()
	reply, err := s.AddCustomDomain(lobby(t), connect.NewRequest(&v1.AddCustomDomainRequest{
		Id: server.Id, ActorUuid: server.OwnerUuid, Hostname: host,
	}))
	must(t, err)
	return reply.Msg
}

func TestDowngradePausesExcessServersAndDomains(t *testing.T) {
	t.Parallel()
	stores(t, func(t *testing.T, store Store) {
		s, bus := testServiceWith(t, store)
		now := time.Date(2026, 12, 1, 10, 0, 0, 0, time.UTC)
		s.now = func() time.Time { return now }
		dns := new(zoneDNS)
		s.resolve = dns
		setPlan(t, s, ownerID, "pro")
		var worlds []*v1.Server
		for _, name := range []string{"Alpha", "Bravo", "Charlie"} {
			worlds = append(worlds, create(t, s, ownerID, name, v1.Visibility_VISIBILITY_PUBLIC))
			now = now.Add(time.Minute)
		}
		alpha, bravo, charlie := worlds[0], worlds[1], worlds[2]
		const domain = "alpha.example.net"
		proof := claim(t, s, alpha, domain)
		dns.set(domain, proof.VerificationToken, proof.CnameTarget+".")
		must(t, s.verifyDomains(t.Context()))
		if reply := resolve(t, s, domain, "", false, false); reply.Server.GetId() != alpha.Id {
			t.Fatalf("custom domain did not route before the downgrade: %v", reply)
		}
		stopAndHibernate(t, s, alpha.Id)
		stopAndHibernate(t, s, bravo.Id)
		phase(t, s, charlie.Id, api.MinecraftServerStatus{Phase: api.PhaseReady, PodIP: "10.0.0.9", Port: 25565})

		// The Stripe webhook's plan write.
		setPlan(t, s, ownerID, "free")
		now = now.Add(16 * time.Second) // routing caches expire within 15 seconds

		owned := ownedServers(t, s, ownerID)
		if len(owned) != 3 || profile(t, s, ownerID).OwnedServers != 3 {
			t.Fatalf("a downgrade must keep every world, got %v", owned)
		}
		if slices.Contains(owned[alpha.Id].Tags, overQuotaTag) || !slices.Contains(owned[bravo.Id].Tags, overQuotaTag) ||
			!slices.Contains(owned[charlie.Id].Tags, overQuotaTag) {
			t.Fatalf("the oldest world should stay active and the others be marked: %v", owned)
		}
		if slices.Contains(owned[alpha.Id].Hostnames, domain) || resolve(t, s, domain, "", false, false).Server != nil {
			t.Fatalf("custom domain kept routing on a plan without domains: %v", owned[alpha.Id])
		}
		if got := desired(t, s, charlie.Id); got != api.DesiredHibernated {
			t.Fatalf("running excess world should hibernate with its snapshot, desired %s", got)
		}
		stopped := phase(t, s, charlie.Id, api.MinecraftServerStatus{Phase: api.PhaseHibernated})
		if stopped.Spec.Persistence.SnapshotPrefix != snapshotPrefix(charlie.Id) {
			t.Fatalf("world storage changed: %+v", stopped.Spec.Persistence)
		}

		// Every wake path consults the owner's current plan.
		_, err := start(t, s, bravo.Id, ownerID)
		code(t, err, connect.CodeFailedPrecondition)
		_, err = start(t, s, bravo.Id, otherID)
		code(t, err, connect.CodeFailedPrecondition)
		host := bravo.Hostnames[0]
		if reply := resolve(t, s, host, ownerID, false, true); reply.Waking || reply.DenyReason != pausedDeny {
			t.Fatalf("login woke a paused world: %v", reply)
		}
		if reply := resolve(t, s, host, otherID, false, true); reply.Waking || reply.DenyReason != pausedDeny {
			t.Fatalf("guest login woke a paused world: %v", reply)
		}
		if reply := resolve(t, s, host, "", true, false); reply.Waking || reply.DenyReason != "" {
			t.Fatalf("ping woke a paused world: %v", reply)
		}
		for _, id := range []string{bravo.Id, charlie.Id} {
			if got := desired(t, s, id); got != api.DesiredHibernated {
				t.Fatalf("paused world %s has desired state %s", id, got)
			}
		}
		_, err = s.CreateServer(lobby(t), connect.NewRequest(&v1.CreateServerRequest{TemplateId: "survival", ActorUuid: ownerID}))
		code(t, err, connect.CodeResourceExhausted)
		_, err = s.AddCustomDomain(lobby(t), connect.NewRequest(&v1.AddCustomDomainRequest{
			Id: alpha.Id, ActorUuid: ownerID, Hostname: "second.example.net",
		}))
		code(t, err, connect.CodePermissionDenied)

		// The world the plan still covers works as before.
		if _, err := start(t, s, alpha.Id, ownerID); err != nil {
			t.Fatal(err)
		}
		if got := desired(t, s, alpha.Id); got != api.DesiredRunning {
			t.Fatalf("covered world desired %s", got)
		}
		stopAndHibernate(t, s, alpha.Id)

		// Upgrading restores everything that was kept.
		setPlan(t, s, ownerID, "pro")
		now = now.Add(16 * time.Second)
		if _, err := start(t, s, bravo.Id, ownerID); err != nil {
			t.Fatal(err)
		}
		if reply := resolve(t, s, domain, "", false, false); reply.Server.GetId() != alpha.Id {
			t.Fatalf("custom domain was not restored: %v", reply)
		}
		if tags := ownedServers(t, s, ownerID)[charlie.Id].Tags; slices.Contains(tags, overQuotaTag) {
			t.Fatalf("upgrade left the mark: %v", tags)
		}
		stopAndHibernate(t, s, bravo.Id)

		// On the smaller plan, deleting the covered world moves its slot to the next
		// oldest, but only once the deleted world's pod is confirmed gone.
		setPlan(t, s, ownerID, "free")
		if _, err := start(t, s, alpha.Id, ownerID); err != nil {
			t.Fatal(err)
		}
		must(t, s.applyPending(t.Context()))
		phase(t, s, alpha.Id, api.MinecraftServerStatus{Phase: api.PhaseReady, PodIP: "10.0.0.8", Port: 25565})
		_, err = s.DeleteServer(lobby(t), connect.NewRequest(&v1.DeleteServerRequest{Id: alpha.Id, ActorUuid: ownerID}))
		must(t, err)
		_, err = start(t, s, bravo.Id, ownerID)
		code(t, err, connect.CodeFailedPrecondition)
		must(t, s.applyPending(t.Context()))
		phase(t, s, alpha.Id, api.MinecraftServerStatus{Phase: api.PhaseTerminated})
		must(t, s.applyPending(t.Context()))
		if _, err := start(t, s, bravo.Id, ownerID); err != nil {
			t.Fatalf("freed slot was not reassigned: %v", err)
		}
		_, err = start(t, s, charlie.Id, ownerID)
		code(t, err, connect.CodeFailedPrecondition)

		must(t, s.flushEvents(t.Context()))
		updates := 0
		bus.mu.Lock()
		for _, event := range bus.events {
			if event.Subject == lifecycleSubject {
				updates++
			}
		}
		bus.mu.Unlock()
		if updates == 0 {
			t.Fatal("entitlement changes were not announced")
		}
	})
}

func TestAdministratorGrantsSurviveReconciliation(t *testing.T) {
	t.Parallel()
	s, _ := testService(t)
	own := create(t, s, ownerID, "Own", v1.Visibility_VISIBILITY_PUBLIC)
	reply, err := s.CreateServer(admin(t), connect.NewRequest(&v1.CreateServerRequest{
		TemplateId: "survival", ActorUuid: ownerID, DisplayName: "Granted",
	}))
	must(t, err)
	granted := reply.Msg.Server
	_, err = s.AddCustomDomain(admin(t), connect.NewRequest(&v1.AddCustomDomainRequest{Id: granted.Id, Hostname: "event.example.net"}))
	must(t, err)
	setPlan(t, s, ownerID, "free")
	for id, server := range ownedServers(t, s, ownerID) {
		if slices.Contains(server.Tags, overQuotaTag) {
			t.Fatalf("an administrator's grant paused server %s: %v", id, server)
		}
	}
	// Neither the grant nor the player's own world loses the ability to wake.
	for _, id := range []string{own.Id, granted.Id} {
		stopAndHibernate(t, s, id)
		if _, err := start(t, s, id, ownerID); err != nil {
			t.Fatalf("start %s: %v", id, err)
		}
	}
	must(t, s.store.Read(t.Context(), func(tx transaction) error {
		domain, _, err := get[hostnameRecord](tx, hostnames, "event.example.net")
		if err == nil && (domain.PlanBlocked || !domain.PlanExempt) {
			err = fmt.Errorf("administrator's domain claim was blocked: %+v", domain)
		}
		return err
	}))
	// The player's own world still fills their one slot.
	_, err = s.CreateServer(lobby(t), connect.NewRequest(&v1.CreateServerRequest{TemplateId: "survival", ActorUuid: ownerID}))
	code(t, err, connect.CodeResourceExhausted)
}

func TestGiftBeingDeletedDoesNotUseAPlanSlot(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		s, _ := testService(t)
		s.store = store
		gift, err := s.CreateServer(admin(t), connect.NewRequest(&v1.CreateServerRequest{
			TemplateId: "survival", ActorUuid: ownerID, DisplayName: "Gift",
		}))
		must(t, err)
		_, err = s.DeleteServer(lobby(t), connect.NewRequest(&v1.DeleteServerRequest{
			Id: gift.Msg.Server.Id, ActorUuid: ownerID,
		}))
		must(t, err)
		world := create(t, s, ownerID, "Own", v1.Visibility_VISIBILITY_PUBLIC)
		setPlan(t, s, ownerID, "free")
		if slices.Contains(ownedServers(t, s, ownerID)[world.Id].Tags, overQuotaTag) {
			t.Fatal("retiring gift displaced the player's own world")
		}
	})
}

func TestDeletedServerChargesQuotaUntilRetirementIsConfirmed(t *testing.T) {
	t.Parallel()
	s, _ := testService(t)
	purged := false
	s.UseSnapshotCleanup(SnapshotTarget{Bucket: "worlds"}, func(context.Context, SnapshotTarget, string) error {
		purged = true
		return nil
	})
	world := create(t, s, ownerID, "Stuck", v1.Visibility_VISIBILITY_PUBLIC)
	cr := kubeServer(t, s, world.Id)
	cr.Finalizers = []string{"test.nexus/hold"}
	must(t, s.kube.Update(t.Context(), cr))
	// The pod was never scheduled: no agent exists to produce a receipt.
	phase(t, s, world.Id, api.MinecraftServerStatus{Phase: api.PhasePending})

	_, err := s.DeleteServer(lobby(t), connect.NewRequest(&v1.DeleteServerRequest{Id: world.Id, ActorUuid: ownerID}))
	must(t, err)
	_, err = s.GetServer(lobby(t), connect.NewRequest(&v1.GetServerRequest{Id: world.Id}))
	code(t, err, connect.CodeNotFound)
	charged := func(want int32, stage string) {
		t.Helper()
		if got := profile(t, s, ownerID).OwnedServers; got != want {
			t.Fatalf("%s: owned servers = %d, want %d", stage, got, want)
		}
	}
	another := connect.NewRequest(&v1.CreateServerRequest{TemplateId: "survival", ActorUuid: ownerID, DisplayName: "Next"})
	for _, status := range []api.MinecraftServerStatus{
		{Phase: api.PhasePending},
		{Phase: api.PhaseHibernating, Message: "snapshot store unavailable"},
		// The pod was lost before the final save could be verified.
		{Phase: api.PhaseFailed},
	} {
		must(t, s.applyPending(t.Context()))
		phase(t, s, world.Id, status)
		charged(1, string(status.Phase))
		_, err = s.CreateServer(lobby(t), another)
		code(t, err, connect.CodeResourceExhausted)
	}
	// A confirmation for an earlier spec generation says nothing about this one.
	stale := kubeServer(t, s, world.Id)
	stale.Status.Phase = api.PhaseTerminated
	stale.Status.Conditions = []metav1.Condition{{
		Type: conditionRetirementConfirmed, Status: metav1.ConditionTrue, Reason: "Terminated",
		ObservedGeneration: stale.Generation - 1, LastTransitionTime: metav1.Now(),
	}}
	must(t, s.kube.Status().Update(t.Context(), stale))
	must(t, s.observeServer(t.Context(), stale))
	must(t, s.applyPending(t.Context()))
	charged(1, "stale confirmation")
	if err := s.kube.Get(t.Context(), client.ObjectKeyFromObject(stale), &api.MinecraftServer{}); err != nil {
		t.Fatalf("object was deleted without a current confirmation: %v", err)
	}
	must(t, s.cleanupSnapshots(t.Context()))
	if purged {
		t.Fatal("world storage was discarded before retirement")
	}

	phase(t, s, world.Id, api.MinecraftServerStatus{Phase: api.PhaseTerminated})
	must(t, s.applyPending(t.Context()))
	// Finalizers still hold the object, but the runtime is confirmed gone.
	held := kubeServer(t, s, world.Id)
	if held.DeletionTimestamp.IsZero() {
		t.Fatal("confirmed retirement did not delete the object")
	}
	charged(0, "confirmed")
	must(t, s.observeServer(t.Context(), held))
	charged(0, "deletion in progress")
	_, err = s.CreateServer(lobby(t), another)
	must(t, err)
	must(t, s.cleanupSnapshots(t.Context()))
	if purged {
		t.Fatal("world storage was discarded while the object still exists")
	}
	held.Finalizers = nil
	must(t, s.kube.Update(t.Context(), held))
	must(t, s.applyPending(t.Context()))
	must(t, s.cleanupSnapshots(t.Context()))
	if !purged {
		t.Fatal("deleted world was never purged")
	}
}

func TestRosterChangesNeedAPlayerBoundCaller(t *testing.T) {
	t.Parallel()
	s, bus := testService(t)
	world := create(t, s, ownerID, "World", v1.Visibility_VISIBILITY_PRIVATE)
	bus.locations = map[string]string{ownerID: world.Id}
	token := asRole(t.Context(), "server", "server:"+world.Id)
	token = context.WithValue(token, identityKey{}, platform.Claims{Role: "server", Subject: "server:" + world.Id, ServerUID: "uid"})
	for name, change := range map[string]*v1.UpdateServerRequest{
		"add member":    {AddMemberUuids: []string{friendID}},
		"remove member": {RemoveMemberUuids: []string{friendID}},
		"add admin":     {AddAdminMemberUuids: []string{friendID}},
		"remove admin":  {RemoveAdminMemberUuids: []string{friendID}},
	} {
		change.Id, change.ActorUuid = world.Id, ownerID
		_, err := s.UpdateServer(token, connect.NewRequest(change))
		if connect.CodeOf(err) != connect.CodePermissionDenied {
			t.Fatalf("%s through the world token: %v", name, err)
		}
	}
	web := context.WithValue(t.Context(), identityKey{}, platform.Claims{Role: "player", Subject: "player:" + ownerID})
	for _, trusted := range []context.Context{lobby(t), asRole(t.Context(), "proxy", "proxy:edge"), web, admin(t)} {
		_, err := s.UpdateServer(trusted, connect.NewRequest(&v1.UpdateServerRequest{
			Id: world.Id, ActorUuid: ownerID, AddMemberUuids: []string{friendID},
		}))
		must(t, err)
	}
	// The world token still serves the settings a present owner changes in game.
	motd := "Welcome"
	reply, err := s.UpdateServer(token, connect.NewRequest(&v1.UpdateServerRequest{Id: world.Id, ActorUuid: ownerID, Motd: &motd}))
	must(t, err)
	if reply.Msg.Server.Motd != motd || !slices.Equal(reply.Msg.Server.MemberUuids, []string{friendID}) {
		t.Fatalf("unexpected server %v", reply.Msg.Server)
	}
	bus.mu.Lock()
	bus.locations = nil
	bus.mu.Unlock()
	_, err = s.UpdateServer(token, connect.NewRequest(&v1.UpdateServerRequest{Id: world.Id, ActorUuid: ownerID, Motd: &motd}))
	code(t, err, connect.CodePermissionDenied)
}

func TestDeletionCleanupRunsToCompletion(t *testing.T) {
	t.Parallel()
	stores(t, func(t *testing.T, store Store) {
		s, bus := testServiceWith(t, store)
		now := time.Date(2026, 12, 1, 10, 0, 0, 0, time.UTC)
		s.now = func() time.Time { return now }
		original := SnapshotTarget{Endpoint: "https://s3.example", Region: "us-east", Bucket: "worlds-a"}
		var calls []string
		outage := true
		purge := func(_ context.Context, target SnapshotTarget, prefix string) error {
			calls = append(calls, target.Bucket+"/"+prefix)
			if outage {
				return errors.New("object store unavailable")
			}
			return nil
		}
		s.UseSnapshotCleanup(original, purge)
		world := create(t, s, ownerID, "Doomed", v1.Visibility_VISIBILITY_PUBLIC)
		if !regexp.MustCompile(`^srv-[0-9a-hjkmnp-tv-z]{26}$`).MatchString(world.Id) {
			t.Fatalf("server ID %q is not a 128-bit incarnation", world.Id)
		}
		stopAndHibernate(t, s, world.Id)
		_, err := s.DeleteServer(lobby(t), connect.NewRequest(&v1.DeleteServerRequest{Id: world.Id, ActorUuid: ownerID}))
		must(t, err)
		// A hibernated world's retirement is already confirmed, so its object goes at once.
		must(t, s.applyPending(t.Context()))
		if err := s.kube.Get(t.Context(), client.ObjectKey{Namespace: "nexus", Name: world.Id}, &api.MinecraftServer{}); !kerrors.IsNotFound(err) {
			t.Fatalf("object survived deletion: %v", err)
		}
		pending := func() snapshotCleanup {
			t.Helper()
			var row snapshotCleanup
			must(t, s.store.Read(t.Context(), func(tx transaction) error {
				var err error
				row, _, err = get[snapshotCleanup](tx, snapshotCleanups, world.Id)
				return err
			}))
			return row
		}
		if row := pending(); row.Prefix != "servers/"+world.Id+"/" || row.Target != original || !row.CompletedAt.IsZero() {
			t.Fatalf("deletion did not record its cleanup: %+v", row)
		}

		// The deployment moves to another bucket and restarts during the outage.
		restarted, err := NewService(DefaultConfig(), store, s.kube, bus, quietLogger())
		must(t, err)
		restarted.now = s.now
		restarted.UseSnapshotCleanup(SnapshotTarget{Bucket: "worlds-b"}, purge)
		if err := restarted.cleanupSnapshots(t.Context()); err == nil {
			t.Fatal("a failed purge was reported as success")
		}
		row := pending()
		if row.Attempts != 1 || row.LastError == "" || !row.NextAttempt.After(now) || !row.CompletedAt.IsZero() {
			t.Fatalf("failure was not recorded: %+v", row)
		}
		must(t, restarted.cleanupSnapshots(t.Context()))
		if len(calls) != 1 {
			t.Fatalf("cleanup ignored its backoff: %v", calls)
		}
		// Far beyond the old 30-day message retention the request is still there.
		now = now.Add(45 * 24 * time.Hour)
		outage = false
		must(t, restarted.cleanupSnapshots(t.Context()))
		row = pending()
		if row.CompletedAt.IsZero() || row.Attempts != 2 || row.LastError != "" {
			t.Fatalf("cleanup did not complete: %+v", row)
		}
		want := "worlds-a/servers/" + world.Id + "/"
		if !slices.Equal(calls, []string{want, want}) {
			t.Fatalf("cleanup addressed %v, want the world's original store %s", calls, want)
		}
		must(t, restarted.cleanupSnapshots(t.Context()))
		if len(calls) != 2 {
			t.Fatalf("completed cleanup ran again: %v", calls)
		}
		now = now.Add(cleanupRetention + time.Hour)
		must(t, restarted.cleanupSnapshots(t.Context()))
		if row := pending(); row.ServerID != "" {
			t.Fatalf("completed cleanup was never pruned: %+v", row)
		}
	})
}

func TestCleanupNeverPurgesALiveOrUndeletedWorld(t *testing.T) {
	t.Parallel()
	s, _ := testService(t)
	purged := 0
	s.UseSnapshotCleanup(SnapshotTarget{Bucket: "worlds"}, func(context.Context, SnapshotTarget, string) error {
		purged++
		return nil
	})
	// The object disappears without an owner's deletion: the world is kept.
	lost := create(t, s, ownerID, "Lost", v1.Visibility_VISIBILITY_PUBLIC)
	cr := kubeServer(t, s, lost.Id)
	must(t, s.kube.Delete(t.Context(), cr))
	must(t, s.finalizeDelete(t.Context(), lost.Id, string(cr.UID)))
	must(t, s.cleanupSnapshots(t.Context()))
	// A request naming an ID that a server still uses, or a foreign prefix, is refused.
	live := create(t, s, ownerID, "Live", v1.Visibility_VISIBILITY_PUBLIC)
	must(t, s.store.Write(t.Context(), func(tx transaction) error {
		if err := put(tx, snapshotCleanups, live.Id, cleanupPending, snapshotCleanup{
			ServerID: live.Id, Prefix: snapshotPrefix(live.Id),
		}); err != nil {
			return err
		}
		return put(tx, snapshotCleanups, "srv-other", cleanupPending, snapshotCleanup{
			ServerID: "srv-other", Prefix: snapshotPrefix(live.Id),
		})
	}))
	if err := s.cleanupSnapshots(t.Context()); err == nil {
		t.Fatal("unsafe cleanups were not reported")
	}
	if purged != 0 {
		t.Fatalf("purged %d prefixes that must be kept", purged)
	}
	must(t, s.store.Read(t.Context(), func(tx transaction) error {
		id, err := availableServerID(tx)
		if err == nil && (id == live.Id || id == "srv-other") {
			err = fmt.Errorf("reissued %s", id)
		}
		return err
	}))
}

func TestRegionRequiresCatalogAndPlan(t *testing.T) {
	t.Parallel()
	pinned := survivalTemplate()
	pinned.Name, pinned.Spec.Placement.Region = "pinned", "sgp"
	s, _ := testService(t, pinned)
	request := func(owner, template, region string) (*v1.Server, error) {
		reply, err := s.CreateServer(lobby(t), connect.NewRequest(&v1.CreateServerRequest{
			TemplateId: template, ActorUuid: owner, Region: region, DisplayName: region + " world",
		}))
		if err != nil {
			return nil, err
		}
		return reply.Msg.Server, nil
	}
	// Without a catalog, players cannot choose a region at all.
	_, err := request(ownerID, "survival", "fra")
	code(t, err, connect.CodeInvalidArgument)
	catalog, err := ParsePlacementCatalog(" ewr , fra=plus,sgp = pro ")
	must(t, err)
	s.UsePlacementCatalog(catalog)
	if _, err := ParsePlacementCatalog("bad region=plus"); err == nil {
		t.Fatal("malformed catalog was accepted")
	}
	_, err = request(ownerID, "survival", "mars")
	code(t, err, connect.CodeInvalidArgument)
	_, err = request(ownerID, "survival", "fra")
	code(t, err, connect.CodePermissionDenied)
	_, err = request(ownerID, "survival", "Not A Label")
	code(t, err, connect.CodeInvalidArgument)
	if profile(t, s, ownerID).OwnedServers != 0 {
		t.Fatal("a rejected region consumed quota")
	}
	free, err := request(ownerID, "survival", "ewr")
	must(t, err)
	if cr := kubeServer(t, s, free.Id); cr.Spec.Placement.Region != "ewr" || free.Region != "ewr" {
		t.Fatalf("region was not applied: %+v", cr.Spec.Placement)
	}
	// A template's own region needs no catalog entry or premium plan.
	template, err := request(otherID, "pinned", "")
	must(t, err)
	if template.Region != "sgp" {
		t.Fatalf("template region = %q", template.Region)
	}

	setPlan(t, s, friendID, "plus")
	premium, err := request(friendID, "survival", "fra")
	must(t, err)
	_, err = request(friendID, "survival", "sgp")
	code(t, err, connect.CodePermissionDenied)
	stopAndHibernateAs(t, s, premium.Id, friendID)
	setPlan(t, s, friendID, "free")
	_, err = start(t, s, premium.Id, friendID)
	code(t, err, connect.CodeFailedPrecondition)

	reply, err := s.CreateServer(admin(t), connect.NewRequest(&v1.CreateServerRequest{TemplateId: "survival", Region: "mars"}))
	must(t, err)
	if reply.Msg.Server.Region != "mars" {
		t.Fatalf("administrator region = %q", reply.Msg.Server.Region)
	}
}

func stopAndHibernateAs(t *testing.T, s *Service, id, owner string) {
	t.Helper()
	_, err := s.StopServer(lobby(t), connect.NewRequest(&v1.StopServerRequest{Id: id, ActorUuid: owner}))
	must(t, err)
	phase(t, s, id, api.MinecraftServerStatus{Phase: api.PhaseHibernated})
}

func TestGuestStartReturnsOnlyThePublicProjection(t *testing.T) {
	t.Parallel()
	s, _ := testService(t)
	world := create(t, s, ownerID, "Community", v1.Visibility_VISIBILITY_UNLISTED)
	motd := "members only notes"
	_, err := s.UpdateServer(lobby(t), connect.NewRequest(&v1.UpdateServerRequest{
		Id: world.Id, ActorUuid: ownerID, Motd: &motd, AddMemberUuids: []string{friendID},
	}))
	must(t, err)
	_, err = s.UpdateServer(lobby(t), connect.NewRequest(&v1.UpdateServerRequest{
		Id: world.Id, ActorUuid: ownerID, AddAdminMemberUuids: []string{friendID},
	}))
	must(t, err)
	for _, running := range []bool{false, true} {
		if running {
			phase(t, s, world.Id, api.MinecraftServerStatus{Phase: api.PhaseReady, PodIP: "10.0.0.7", Port: 25565})
		} else {
			stopAndHibernate(t, s, world.Id)
		}
		guest, err := start(t, s, world.Id, otherID)
		must(t, err)
		if guest.Id != world.Id || guest.Slug != world.Slug || guest.Phase == v1.ServerPhase_SERVER_PHASE_UNSPECIFIED {
			t.Fatalf("guest lost the wake status: %v", guest)
		}
		if len(guest.MemberUuids)+len(guest.AdminMemberUuids)+len(guest.Settings)+len(guest.Tags) != 0 ||
			guest.OwnerUuid != "" || guest.Motd != "" || guest.Address != nil || guest.Resources != nil ||
			guest.TemplateId != "" || guest.CreatedAt != nil || guest.LastActiveAt != nil {
			t.Fatalf("guest start disclosed private server data: %v", guest)
		}
		member, err := start(t, s, world.Id, friendID)
		must(t, err)
		if !slices.Equal(member.MemberUuids, []string{friendID}) || member.Settings["difficulty"] != "hard" || member.OwnerUuid != ownerID {
			t.Fatalf("member lost the full server: %v", member)
		}
	}
}

func TestCustomDomainLeaseChallengeAndRevalidation(t *testing.T) {
	t.Parallel()
	stores(t, func(t *testing.T, store Store) {
		s, bus := testServiceWith(t, store)
		now := time.Date(2026, 12, 1, 10, 0, 0, 0, time.UTC)
		s.now = func() time.Time { return now }
		dns := new(zoneDNS)
		s.resolve = dns
		setPlan(t, s, ownerID, "plus")
		setPlan(t, s, friendID, "plus")
		first := create(t, s, ownerID, "First", v1.Visibility_VISIBILITY_PUBLIC)
		second := create(t, s, friendID, "Second", v1.Visibility_VISIBILITY_PUBLIC)
		routed := func(host string) string {
			t.Helper()
			now = now.Add(16 * time.Second)
			return resolve(t, s, host, "", false, false).Server.GetId()
		}
		domains := func(owner string) int {
			t.Helper()
			var count int
			must(t, s.store.Read(t.Context(), func(tx transaction) error {
				var err error
				count, err = customDomainCount(tx, owner)
				return err
			}))
			return count
		}

		// An unverified claim holds the name for its lease only.
		const abandoned = "abandoned.example.net"
		stale := claim(t, s, first, abandoned)
		now = now.Add(domainLease - time.Hour)
		must(t, s.verifyDomains(t.Context()))
		if domains(ownerID) != 1 {
			t.Fatal("claim expired before its lease")
		}
		// Within the lease another server can only challenge. Past it, the name is free again.
		contested := claim(t, s, second, abandoned)
		if contested.VerificationToken == stale.VerificationToken || contested.CnameTarget != second.Hostnames[0] || domains(friendID) != 1 {
			t.Fatalf("challenge reused the holder's proof: %v", contested)
		}
		now = now.Add(2 * time.Hour)
		must(t, s.verifyDomains(t.Context()))
		if domains(ownerID) != 0 {
			t.Fatal("expired claim still counts against the plan")
		}
		fresh := claim(t, s, second, abandoned)
		if fresh.VerificationToken != contested.VerificationToken {
			t.Fatalf("renewing a challenge changed its token: %v", fresh)
		}

		// A verified route follows whoever DNS currently proves.
		const host = "play.example.net"
		proof := claim(t, s, first, host)
		dns.set(host, proof.VerificationToken, proof.CnameTarget+".")
		must(t, s.verifyDomains(t.Context()))
		if routed(host) != first.Id {
			t.Fatal("verified domain did not route")
		}
		challenge := claim(t, s, second, host)
		if challenge.VerificationToken == proof.VerificationToken || challenge.CnameTarget != second.Hostnames[0] {
			t.Fatalf("challenge = %v", challenge)
		}
		must(t, s.verifyDomains(t.Context()))
		if routed(host) != first.Id {
			t.Fatal("an unproven challenge took the route")
		}
		dns.set(host, challenge.VerificationToken, challenge.CnameTarget+".")
		now = now.Add(domainPendingMin) // the failed challenge backs off first
		must(t, s.verifyDomains(t.Context()))
		if routed(host) != second.Id {
			t.Fatal("fresh DNS proof did not move the route")
		}
		if owned := ownedServers(t, s, ownerID)[first.Id]; slices.Contains(owned.Hostnames, host) || domains(ownerID) != 0 {
			t.Fatalf("displaced holder kept the hostname: %v", owned)
		}

		// A verified route is revalidated. Resolver outages prove nothing.
		now = now.Add(domainRecheck + time.Minute)
		dns.outage(true)
		must(t, s.verifyDomains(t.Context()))
		dns.outage(false)
		if routed(host) != second.Id {
			t.Fatal("a resolver outage dropped the route")
		}
		dns.set(host, challenge.VerificationToken, "elsewhere.example.org.")
		for attempt := 1; attempt <= domainFailures; attempt++ {
			now = now.Add(domainRetry + time.Minute)
			must(t, s.verifyDomains(t.Context()))
			if got := routed(host); (got == second.Id) != (attempt < domainFailures) {
				t.Fatalf("after %d failed checks the route resolved to %q", attempt, got)
			}
		}
		// The former route is an ordinary claim again: provable, or gone after its lease.
		dns.set(host, challenge.VerificationToken, challenge.CnameTarget+".")
		must(t, s.verifyDomains(t.Context()))
		if routed(host) != second.Id {
			t.Fatal("restored DNS did not restore the route")
		}
		dns.set(host, "", "")
		now = now.Add(domainRecheck)
		for range domainFailures {
			now = now.Add(domainRetry + time.Minute)
			must(t, s.verifyDomains(t.Context()))
		}
		now = now.Add(domainLease + time.Hour)
		must(t, s.verifyDomains(t.Context()))
		if routed(host) != "" || domains(friendID) != 0 {
			t.Fatalf("lapsed claims were not released, %d domains remain", domains(friendID))
		}

		must(t, s.flushEvents(t.Context()))
		announced := make(map[string]bool)
		bus.mu.Lock()
		for _, event := range bus.events {
			announced[event.Subject] = true
		}
		bus.mu.Unlock()
		if !announced[lifecycleSubject] {
			t.Fatal("route changes were not announced")
		}
	})
}

func TestListServersPagesInTheStore(t *testing.T) {
	t.Parallel()
	stores(t, func(t *testing.T, store Store) {
		s, _ := testServiceWith(t, store)
		now := time.Date(2026, 12, 1, 10, 0, 0, 0, time.UTC)
		s.now = func() time.Time { return now }
		type fixture struct {
			name, owner string
			visibility  v1.Visibility
			online      int32
			phase       v1.ServerPhase
		}
		fixtures := []fixture{
			{"alpha", ownerID, v1.Visibility_VISIBILITY_PUBLIC, 5, v1.ServerPhase_SERVER_PHASE_READY},
			{"Alpha", friendID, v1.Visibility_VISIBILITY_PUBLIC, 5, v1.ServerPhase_SERVER_PHASE_READY},
			{"Émile's realm", ownerID, v1.Visibility_VISIBILITY_PUBLIC, 0, hibernated},
			{"bravo 100% _wild_", friendID, v1.Visibility_VISIBILITY_PRIVATE, 9, v1.ServerPhase_SERVER_PHASE_READY},
			{"Charlie", ownerID, v1.Visibility_VISIBILITY_UNLISTED, 2, hibernated},
			{"delta", friendID, v1.Visibility_VISIBILITY_PUBLIC, 0, pending},
			{"Zulu", ownerID, v1.Visibility_VISIBILITY_PRIVATE, 1, v1.ServerPhase_SERVER_PHASE_READY},
		}
		all := make(map[string]*v1.Server)
		for index, f := range fixtures {
			reply, err := s.CreateServer(admin(t), connect.NewRequest(&v1.CreateServerRequest{
				TemplateId: "survival", ActorUuid: f.owner, DisplayName: f.name, Visibility: f.visibility,
				Description: fmt.Sprintf("fixture %d", index),
			}))
			must(t, err)
			id := reply.Msg.Server.Id
			must(t, s.store.Write(t.Context(), func(tx transaction) error {
				record, err := readServer(tx, id)
				if err != nil {
					return err
				}
				record.Server.OnlinePlayers, record.Server.Phase = f.online, f.phase
				all[id] = record.Server
				return saveServer(tx, record)
			}))
			if index%2 == 0 {
				now = now.Add(time.Second) // some servers share a creation time
			}
		}
		var deleted, shared string
		for id, server := range all {
			switch server.DisplayName {
			case "delta":
				deleted = id
			case "bravo 100% _wild_":
				shared = id
			}
		}
		_, err := s.UpdateServer(lobby(t), connect.NewRequest(&v1.UpdateServerRequest{
			Id: shared, ActorUuid: friendID, AddMemberUuids: []string{ownerID},
		}))
		must(t, err)
		_, err = s.DeleteServer(admin(t), connect.NewRequest(&v1.DeleteServerRequest{Id: deleted}))
		must(t, err)
		delete(all, deleted)

		tests := map[string]struct {
			request *v1.ListServersRequest
			keep    func(*v1.Server) bool
		}{
			"everything":  {&v1.ListServersRequest{}, func(*v1.Server) bool { return true }},
			"public only": {&v1.ListServersRequest{PublicOnly: true}, func(v *v1.Server) bool { return v.Visibility == v1.Visibility_VISIBILITY_PUBLIC }},
			"owner":       {&v1.ListServersRequest{OwnerUuid: friendID}, func(v *v1.Server) bool { return v.OwnerUuid == friendID }},
			"viewer": {&v1.ListServersRequest{ViewerUuid: ownerID}, func(v *v1.Server) bool {
				return v.Visibility == v1.Visibility_VISIBILITY_PUBLIC || v.OwnerUuid == ownerID || v.Id == shared
			}},
			"stranger": {&v1.ListServersRequest{ViewerUuid: otherID}, func(v *v1.Server) bool {
				return v.Visibility == v1.Visibility_VISIBILITY_PUBLIC
			}},
			"phases": {&v1.ListServersRequest{Phases: []v1.ServerPhase{hibernated, pending}}, func(v *v1.Server) bool { return v.Phase == hibernated }},
			"kinds":  {&v1.ListServersRequest{Kinds: []v1.ServerKind{v1.ServerKind_SERVER_KIND_LOBBY}}, func(*v1.Server) bool { return false }},
			"games":  {&v1.ListServersRequest{GameTypes: []string{"survival", "uhc"}}, func(*v1.Server) bool { return true }},
			"search name": {&v1.ListServersRequest{Search: " ALPHA "}, func(v *v1.Server) bool {
				return strings.EqualFold(v.DisplayName, "alpha")
			}},
			"search is literal": {&v1.ListServersRequest{Search: "100% _W"}, func(v *v1.Server) bool { return v.Id == shared }},
			"search description": {&v1.ListServersRequest{Search: "fixture 4"}, func(v *v1.Server) bool {
				return v.DisplayName == "Charlie"
			}},
		}
		for name, test := range tests {
			for _, order := range []string{"players_desc", "created_desc", "name_asc"} {
				for _, size := range []int32{1, 2, 50} {
					t.Run(fmt.Sprintf("%s/%s/%d", name, order, size), func(t *testing.T) {
						var want []*v1.Server
						for _, server := range all {
							if test.keep(server) {
								want = append(want, server)
							}
						}
						slices.SortFunc(want, func(a, b *v1.Server) int {
							return compareCursor(cursorFor(a, order), cursorFor(b, order))
						})
						var got []string
						request := proto.CloneOf(test.request)
						request.OrderBy = order
						for pages := 0; ; pages++ {
							if pages > len(all)+1 {
								t.Fatal("pagination never ended")
							}
							request.Page = &v1.PageRequest{PageSize: size, PageToken: request.GetPage().GetPageToken()}
							reply, err := s.ListServers(lobby(t), connect.NewRequest(request))
							must(t, err)
							if len(reply.Msg.Servers) > int(size) {
								t.Fatalf("page of %d exceeds the limit %d", len(reply.Msg.Servers), size)
							}
							for _, server := range reply.Msg.Servers {
								got = append(got, server.DisplayName+"/"+server.Id)
							}
							if reply.Msg.NextPageToken == "" {
								break
							}
							request.Page.PageToken = reply.Msg.NextPageToken
						}
						var expected []string
						for _, server := range want {
							expected = append(expected, server.DisplayName+"/"+server.Id)
						}
						if !slices.Equal(got, expected) {
							t.Fatalf("pages returned\n%v\nwant\n%v", got, expected)
						}
					})
				}
			}
		}
		// Listings carry membership and routes for each returned server.
		reply, err := s.ListServers(lobby(t), connect.NewRequest(&v1.ListServersRequest{Search: "wild"}))
		must(t, err)
		if len(reply.Msg.Servers) != 1 || !slices.Equal(reply.Msg.Servers[0].MemberUuids, []string{ownerID}) ||
			len(reply.Msg.Servers[0].Hostnames) != 1 {
			t.Fatalf("listed server was not hydrated: %v", reply.Msg.Servers)
		}
		_, err = s.ListServers(lobby(t), connect.NewRequest(&v1.ListServersRequest{
			OrderBy: "name_asc", Page: &v1.PageRequest{PageToken: "bm90LWEtY3Vyc29y"},
		}))
		code(t, err, connect.CodeInvalidArgument)
	})
}
