package controlplane

import (
	"context"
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

func TestSeasonalQueueGate(t *testing.T) {
	ctx := t.Context()
	template := &api.ServerTemplate{ObjectMeta: metav1.ObjectMeta{Name: "duels", Namespace: "nexus"},
		Spec: api.ServerTemplateSpec{Kind: api.KindMinigame, GameType: "duels", MaxPlayers: 8}}
	fleet := &api.ServerFleet{ObjectMeta: metav1.ObjectMeta{Name: "duels-casual", Namespace: "nexus"},
		Spec: api.ServerFleetSpec{TemplateRef: "duels"}}
	s, _ := testService(t, template, fleet)
	open := false
	s.UseSeasonalModes(func(context.Context, time.Time) (map[string]bool, error) {
		return map[string]bool{"duels/casual": open}, nil
	})
	modes, err := s.GetQueues(ctx, connect.NewRequest(&v1.GetQueuesRequest{}))
	require.NoError(t, err)
	require.Empty(t, modes.Msg.Queues)
	req := connect.NewRequest(&v1.EnqueueRequest{GameType: "duels", Mode: "casual",
		Players: []*v1.PlayerRef{{Uuid: "10000000-0000-4000-8000-000000000001", Name: "Player"}}})
	_, err = s.Enqueue(ctx, req)
	code(t, err, connect.CodeFailedPrecondition)
	open = true
	modes, err = s.GetQueues(ctx, connect.NewRequest(&v1.GetQueuesRequest{}))
	require.NoError(t, err)
	require.Len(t, modes.Msg.Queues, 1)
	_, err = s.Enqueue(ctx, req)
	require.NoError(t, err)
}
