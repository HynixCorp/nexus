package controlplane

import (
	"context"
	"crypto/ed25519"
	"net/http/httptest"
	"testing"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/platform/sessionresult"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

type sessionTestBus struct {
	*fakeBus
	presence map[string]map[string]int64
	ready    bool
	reports  []*v1.VerifiedSessionResult
	fail     bool
}

func TestOfficialPersistentSessionAdmission(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		ctx := t.Context()
		s, fake := testServiceWith(t, store)
		var template api.ServerTemplate
		must(t, s.kube.Get(ctx, client.ObjectKey{Namespace: "nexus", Name: "survival"}, &template))
		template.Annotations = map[string]string{sessionResultsAnnotation: "enabled"}
		must(t, s.kube.Update(ctx, &template))
		must(t, s.UseOfficialServers(`{"official-world":{"template":"survival"}}`))
		must(t, s.reconcileOfficialServers(ctx))

		var official serverRecord
		must(t, s.store.Read(ctx, func(tx transaction) error {
			var err error
			official, err = tx.officialRealm("official-world")
			return err
		}))
		cr := kubeServer(t, s, official.Server.Id)
		cr.UID = "official-workload"
		must(t, s.kube.Update(ctx, cr))
		must(t, s.observeServer(ctx, cr))
		bus := &sessionTestBus{fakeBus: fake, ready: true, presence: map[string]map[string]int64{
			cr.Name: {ownerID: 45},
		}}
		s.bus = bus
		now := time.Now().UTC()
		start := now.Truncate(time.Minute).Add(-time.Minute)
		result := &v1.SessionResult{
			WindowStart: timestamppb.New(start),
			Stats:       map[string]*v1.StatDeltas{ownerID: {Deltas: map[string]int64{"blocks_mined": 4}}},
		}
		claims := platform.Claims{Role: "server", Subject: "server:" + cr.Name, ServerUID: string(cr.UID)}
		must(t, s.admitSession(ctx, claims, result))
		stats, err := s.GetStats(ctx, connect.NewRequest(&v1.GetStatsRequest{GameType: "survival", Uuid: ownerID}))
		must(t, err)
		if got := stats.Msg.GetStats().GetStats(); len(got) != 1 || got[0].GetValue() != 4 {
			t.Fatalf("expected four blocks mined from the official world, got %v", got)
		}
	})
}

func (b *sessionTestBus) sessionPlayerDurations(server string, players map[string]map[string]int64, _, _ time.Time) (map[string]int64, bool) {
	present := make(map[string]int64)
	for id := range players {
		if seconds := b.presence[server][id]; seconds >= 15 {
			present[id] = seconds
		}
	}
	return present, b.ready
}

func (b *sessionTestBus) publishVerifiedSession(_ context.Context, _ ed25519.PrivateKey, _ string, payload []byte) error {
	if b.fail {
		return context.DeadlineExceeded
	}
	event := new(v1.VerifiedSessionResult)
	if err := proto.Unmarshal(payload, event); err != nil {
		return err
	}
	b.reports = append(b.reports, event)
	return nil
}

func TestSessionAdmissionAndIdempotency(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		ctx := t.Context()
		template := &api.ServerTemplate{
			ObjectMeta: metav1.ObjectMeta{Name: "kitpvp", Namespace: "nexus", Annotations: map[string]string{sessionResultsAnnotation: "enabled"}},
			Spec:       api.ServerTemplateSpec{Kind: api.KindMinigame, GameType: "kitpvp", DefaultSettings: map[string]string{"game.mode": "ffa"}},
		}
		first := credentialServer("kitpvp-one", api.KindMinigame, api.PersistenceEphemeral)
		first.Spec.TemplateRef, first.Spec.GameType, first.Spec.Fleet = template.Name, template.Spec.GameType, "kitpvp-ffa"
		substitute := credentialServer("kitpvp-two", api.KindMinigame, api.PersistenceEphemeral)
		substitute.Spec = first.Spec
		substitute.Spec.ServerID = substitute.Name
		hosted := credentialServer("hosted", api.KindMinigame, api.PersistenceEphemeral)
		hosted.Spec.TemplateRef, hosted.Spec.GameType, hosted.Spec.OwnerUUID = template.Name, template.Spec.GameType, ownerID
		s, fake := testServiceWith(t, store, template, first, substitute, hosted)
		bus := &sessionTestBus{fakeBus: fake, ready: true, presence: map[string]map[string]int64{
			first.Name:      {ownerID: 47, friendID: 14},
			substitute.Name: {ownerID: 15, otherID: 20},
		}}
		s.bus = bus
		now := time.Now().UTC().Truncate(time.Minute).Add(8 * time.Second)
		start := now.Truncate(time.Minute).Add(-time.Minute)
		s.now = func() time.Time { return now }
		public, private, err := ed25519.GenerateKey(nil)
		must(t, err)
		s.UseCredentialIssuance(private, nil)
		t.Cleanup(s.credentials.queue.ShutDown)
		endpoint := httptest.NewServer(s.Handler(public, nil))
		defer endpoint.Close()
		rpc := connect.NewClient[v1.SessionResultReport, v1.ReportSessionResultResponse](endpoint.Client(), endpoint.URL+sessionresult.Procedure)
		token := func(cr *api.MinecraftServer, uid string, generation int64) string {
			t.Helper()
			signed, err := platform.SignToken(private, platform.Claims{
				Role: "server", Subject: "server:" + cr.Name, ServerUID: uid,
				Generation: generation, IssuedAt: now.Add(-time.Minute).Unix(), ExpiresAt: now.Add(time.Hour).Unix(),
			})
			must(t, err)
			return signed
		}
		report := func(id, signed string, at time.Time, stats map[string]*v1.StatDeltas) error {
			_, err := rpc.CallUnary(ctx, bearer(&v1.SessionResultReport{ServerId: id, Result: &v1.SessionResult{
				WindowStart: timestamppb.New(at), Stats: stats,
			}}, signed))
			return err
		}
		ok := token(first, string(first.UID), 0)
		delta := func(value int64) *v1.StatDeltas {
			return &v1.StatDeltas{Deltas: map[string]int64{"kills": value}}
		}
		one := map[string]*v1.StatDeltas{ownerID: delta(2)}
		code(t, report(substitute.Name, ok, start, one), connect.CodeUnauthenticated)
		code(t, report(first.Name, token(first, "replaced", 0), start, one), connect.CodeUnauthenticated)
		code(t, report(first.Name, token(first, string(first.UID), 9), start, one), connect.CodeUnauthenticated)
		code(t, report(first.Name, ok, start.Add(-3*time.Minute), one), connect.CodeInvalidArgument)
		code(t, report(first.Name, ok, start.Add(time.Minute), one), connect.CodeInvalidArgument)
		code(t, report(first.Name, ok, start.Add(time.Second), one), connect.CodeInvalidArgument)
		code(t, report(first.Name, ok, start, map[string]*v1.StatDeltas{ownerID: delta(65)}), connect.CodeInvalidArgument)
		code(t, report(first.Name, ok, start, map[string]*v1.StatDeltas{ownerID: {Deltas: map[string]int64{
			"one": 64, "two": 64, "three": 64, "four": 64, "five": 1,
		}}}), connect.CodeInvalidArgument)
		code(t, report(first.Name, ok, start, map[string]*v1.StatDeltas{friendID: delta(2), otherID: delta(2)}), connect.CodeFailedPrecondition)
		code(t, report(hosted.Name, token(hosted, string(hosted.UID), 0), start, one), connect.CodePermissionDenied)

		template.Annotations = nil
		must(t, s.kube.Update(ctx, template))
		code(t, report(first.Name, ok, start, one), connect.CodePermissionDenied)
		template.Annotations = map[string]string{sessionResultsAnnotation: "enabled"}
		must(t, s.kube.Update(ctx, template))

		bus.ready = false
		code(t, report(first.Name, ok, start, one), connect.CodeUnavailable)
		bus.ready = true
		mixed := map[string]*v1.StatDeltas{ownerID: delta(2), friendID: delta(2), otherID: delta(2)}
		must(t, report(first.Name, ok, start, mixed))
		bus.ready = false
		must(t, report(first.Name, ok, start, mixed))
		code(t, report(first.Name, ok, start, one), connect.CodeAlreadyExists)
		bus.ready = true
		must(t, report(substitute.Name, token(substitute, string(substitute.UID), 0), start,
			map[string]*v1.StatDeltas{ownerID: delta(5), otherID: delta(7)}))

		bus.fail = true
		if err := s.flushEvents(ctx); err == nil {
			t.Fatal("outbox acknowledged a failed broker publication")
		}
		bus.fail = false
		must(t, s.flushEvents(ctx))
		must(t, s.flushEvents(ctx))
		if len(bus.reports) != 2 || len(bus.reports[0].Players) != 1 || len(bus.reports[1].Players) != 1 ||
			bus.reports[0].Players[ownerID].GetPresentSeconds() != 47 ||
			bus.reports[1].Players[otherID].GetStats().GetDeltas()["kills"] != 7 {
			t.Fatalf("incorrect verified outbox reports: %v", bus.reports)
		}
		for id, want := range map[string]int64{ownerID: 2, otherID: 7, friendID: 0} {
			got, err := s.GetStats(ctx, connect.NewRequest(&v1.GetStatsRequest{GameType: "kitpvp", Uuid: id}))
			must(t, err)
			if rows := got.Msg.Stats.Stats; want == 0 && len(rows) != 0 ||
				want > 0 && (len(rows) != 1 || rows[0].Value != want) {
				t.Fatalf("player %s stats = %v, expected %d kills", id, rows, want)
			}
		}
		now = now.Add(20 * time.Minute)
		must(t, s.pruneSessionReceipts(ctx))
		must(t, s.store.Read(ctx, func(tx transaction) error {
			rows, err := tx.scan(sessionReceipts, "")
			if len(rows) != 0 {
				t.Fatalf("expired receipts remained: %v", rows)
			}
			return err
		}))
	})
}

func TestSessionPresenceClipsToWindowAndBackend(t *testing.T) {
	start := time.Unix(1_000, 0)
	end := start.Add(time.Minute)
	for _, tc := range []struct {
		name           string
		backend        string
		arrive, depart time.Duration
		want           time.Duration
	}{
		{"already present", "arena", -5 * time.Second, 80 * time.Second, time.Minute},
		{"departed", "arena", -5 * time.Second, 20 * time.Second, 20 * time.Second},
		{"short visit", "arena", 30 * time.Second, 42 * time.Second, 12 * time.Second},
		{"wrong backend", "lobby", 0, time.Minute, 0},
		{"older window", "arena", -time.Minute, -time.Second, 0},
	} {
		t.Run(tc.name, func(t *testing.T) {
			interval := matchPresence{tc.backend, start.Add(tc.arrive), start.Add(tc.depart)}
			if got := sessionPresenceDuration(interval, "arena", start, end); got != tc.want {
				t.Fatalf("presence duration = %s, want %s", got, tc.want)
			}
		})
	}
}
