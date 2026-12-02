package controlplane

import (
	"context"
	"fmt"
	"sync"
	"testing"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/stretchr/testify/require"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
)

func TestTournamentArenaUsesFreshCatalogAndPrivateRoster(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		ctx := t.Context()
		const id = "cup-overnight-1-1-1"
		const a, b, viewer = "10000000-0000-4000-8000-000000000001", "10000000-0000-4000-8000-000000000002", "10000000-0000-4000-8000-000000000003"
		template := &api.ServerTemplate{ObjectMeta: metav1.ObjectMeta{Name: "duels", Namespace: "nexus"},
			Spec: api.ServerTemplateSpec{Kind: api.KindMinigame, GameType: "duels", MaxPlayers: 16, MemoryMB: 2048}}
		s, bus := testServiceWith(t, store, template)
		sides := [2][]*v1.PlayerRef{{{Uuid: a}}, {{Uuid: b}}}
		ready, err := s.EnsureTournamentArena(ctx, id, "duels", "casual", sides, true)
		require.NoError(t, err)
		require.False(t, ready)
		cr := kubeServer(t, s, id)
		require.Equal(t, "2", cr.Spec.Settings["game.max-players"])
		require.EqualValues(t, 14, cr.Spec.MaxPlayers)
		require.Empty(t, cr.Spec.Fleet)
		require.True(t, officialGameWorkload(cr))
		require.True(t, matchesTournamentRoster(cr.Spec.Settings, map[string]bool{a: true, b: true}))
		require.False(t, matchesTournamentRoster(cr.Spec.Settings, map[string]bool{a: true, viewer: true}))
		cr.Status.Phase, cr.Status.PodIP, cr.Status.Port = api.PhaseReady, "127.0.0.1", 25571
		require.NoError(t, s.kube.Status().Update(ctx, cr))
		require.NoError(t, s.observeServer(ctx, cr))
		bus.live = []LiveServer{{Event: &v1.ServerHeartbeatEvent{ServerId: id,
			Kind: v1.ServerKind_SERVER_KIND_MINIGAME, Address: &v1.Address{Host: "127.0.0.1", Port: 25571},
			Heartbeat: &v1.InstanceHeartbeat{OpenSlots: 2, GameState: v1.GameState_GAME_STATE_WAITING},
		}}}
		ready, err = s.EnsureTournamentArena(ctx, id, "duels", "casual", sides, true)
		require.NoError(t, err)
		require.True(t, ready)
		get := func() *v1.Server {
			res, err := s.GetServer(ctx, connect.NewRequest(&v1.GetServerRequest{Id: id}))
			require.NoError(t, err)
			return res.Msg.Server
		}
		server := get()
		require.Equal(t, v1.Visibility_VISIBILITY_PRIVATE, server.Visibility)
		require.ElementsMatch(t, []string{a, b}, server.MemberUuids)
		require.Empty(t, server.Hostnames)
		require.NoError(t, s.AdmitTournamentSpectator(ctx, id, viewer))
		require.NoError(t, s.AdmitTournamentSpectator(ctx, id, viewer))
		require.ElementsMatch(t, []string{a, b, viewer}, get().MemberUuids)
		require.NoError(t, s.RetireTournamentArena(ctx, id))
		require.NoError(t, s.RetireTournamentArena(ctx, id))
		require.Equal(t, api.DesiredTerminated, kubeServer(t, s, id).Spec.Lifecycle.DesiredState)
	})
}

func TestTournamentArenaBudget(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		ctx := t.Context()
		template := &api.ServerTemplate{ObjectMeta: metav1.ObjectMeta{Name: "duels", Namespace: "nexus"},
			Spec: api.ServerTemplateSpec{Kind: api.KindMinigame, GameType: "duels", MaxPlayers: 8}}
		s, _ := testServiceWith(t, store, template)
		s.ConfigureTournamentArenas(1, nil)
		sides := [2][]*v1.PlayerRef{{{Uuid: ownerID}}, {{Uuid: friendID}}}
		ensure := func(id string) error {
			_, err := s.EnsureTournamentArena(ctx, id, "duels", "casual", sides, false)
			return err
		}

		var callers sync.WaitGroup
		var ids = make(chan string, 8)
		for i := range cap(ids) {
			callers.Go(func() {
				id := fmt.Sprintf("cup-budget-%d-1-1", i)
				err := ensure(id)
				if err == nil {
					ids <- id
				} else if connect.CodeOf(err) != connect.CodeResourceExhausted {
					t.Errorf("ensure arena %s: %v", id, err)
				}
			})
		}
		callers.Wait()
		close(ids)
		require.Len(t, ids, 1)
		id := <-ids
		require.NoError(t, ensure(id))
		require.NoError(t, s.RetireTournamentArena(ctx, id))
		require.Equal(t, connect.CodeResourceExhausted, connect.CodeOf(ensure("cup-next-1-1-1")))
		require.NoError(t, s.markRetired(ctx, id))
		require.NoError(t, ensure("cup-next-1-1-1"))
	})
}

func TestSeasonalQueueGate(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		ctx := t.Context()
		template := &api.ServerTemplate{ObjectMeta: metav1.ObjectMeta{Name: "duels", Namespace: "nexus"},
			Spec: api.ServerTemplateSpec{Kind: api.KindMinigame, GameType: "duels", MaxPlayers: 8}}
		normal := &api.ServerFleet{ObjectMeta: metav1.ObjectMeta{Name: "duels-casual", Namespace: "nexus"},
			Spec: api.ServerFleetSpec{TemplateRef: "duels"}}
		seasonal := &api.ServerFleet{ObjectMeta: metav1.ObjectMeta{Name: "duels-special", Namespace: "nexus",
			Annotations: map[string]string{seasonalOnlyAnnotation: "true"}},
			Spec: api.ServerFleetSpec{TemplateRef: "duels"}}
		s, _ := testServiceWith(t, store, template, normal, seasonal)
		open := false
		s.UseSeasonalModes(func(context.Context, time.Time) (map[string]bool, error) {
			return map[string]bool{"duels/casual": false, "duels/special": open}, nil
		})
		modes, err := s.GetQueues(ctx, connect.NewRequest(&v1.GetQueuesRequest{}))
		require.NoError(t, err)
		require.Len(t, modes.Msg.Queues, 1)
		require.Equal(t, "casual", modes.Msg.Queues[0].Mode)
		req := &v1.EnqueueRequest{GameType: "duels", Mode: "special", Players: []*v1.PlayerRef{{Uuid: ownerID, Name: "Player"}}}
		_, err = s.Enqueue(ctx, connect.NewRequest(req))
		code(t, err, connect.CodeFailedPrecondition)
		req.Mode = "casual"
		_, err = s.Enqueue(ctx, connect.NewRequest(req))
		require.NoError(t, err)
		require.NoError(t, s.kube.Delete(ctx, normal))
		// An accidental all-seasonal fleet configuration still leaves a queue open.
		modes, err = s.GetQueues(ctx, connect.NewRequest(&v1.GetQueuesRequest{}))
		require.NoError(t, err)
		require.Len(t, modes.Msg.Queues, 1)
		require.Equal(t, "special", modes.Msg.Queues[0].Mode)
		open = true
		req.Mode = "special"
		req.Players = []*v1.PlayerRef{{Uuid: friendID, Name: "Other"}}
		_, err = s.Enqueue(ctx, connect.NewRequest(req))
		require.NoError(t, err)
	})
}
