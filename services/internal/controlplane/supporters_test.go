package controlplane

import (
	"context"
	"errors"
	"testing"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
)

func TestSupporterQueuePriority(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		for _, tc := range []struct {
			name            string
			ranked, party   bool
			outage, expires bool
			otherRegion     bool
			wait            time.Duration
			priorityRating  int32
			openSlots       int
			wantPriority    bool
			wantPosition    int32
			readCalls       int
		}{
			{name: "priority moves ahead", openSlots: 1, wantPriority: true, wantPosition: 1, readCalls: 2},
			{name: "same class at the wait bound", wait: 30 * time.Second, openSlots: 1, wantPosition: 2, readCalls: 2},
			{name: "a member gives their entire party priority", party: true, openSlots: 2, wantPriority: true, wantPosition: 1, readCalls: 2},
			{name: "a priority party still needs enough seats", party: true, openSlots: 1, wantPosition: 1, readCalls: 2},
			{name: "ranked priority moves ahead within the rating window", ranked: true, priorityRating: 1225, openSlots: 1, wantPriority: true, wantPosition: 1, readCalls: 2},
			{name: "ranked priority cannot expand the rating window", ranked: true, priorityRating: 1500, openSlots: 1, wantPosition: 1, readCalls: 2},
			{name: "economy unavailable uses FIFO", outage: true, openSlots: 1, wantPosition: 2, readCalls: 4},
			{name: "priority stays within its regional queue", otherRegion: true, openSlots: 1, wantPosition: 1, readCalls: 2},
			{name: "a cached grant stops at its known expiry", expires: true, openSlots: 1, wantPosition: 2, readCalls: 2},
		} {
			t.Run(tc.name, func(t *testing.T) {
				template, fleet := skywars()
				mode := "solo"
				if tc.ranked {
					mode = "ranked"
					fleet.Name = "skywars-ranked"
				}
				s, bus := testServiceWith(t, store, template, fleet)
				s.config.PriorityMaxWait = 30 * time.Second
				now := time.Now().UTC()
				s.now = func() time.Time { return now }
				first := &v1.PlayerRef{Uuid: ownerID, Name: "Regular"}
				second := &v1.PlayerRef{Uuid: friendID, Name: "Second"}
				member := &v1.PlayerRef{Uuid: otherID, Name: "Member"}
				roster, supporter := []*v1.PlayerRef{second}, second.Uuid
				if tc.party {
					invite, err := s.InviteToParty(lobby(t), connect.NewRequest(&v1.InviteToPartyRequest{
						LeaderUuid: second.Uuid, Invitee: member,
					}))
					must(t, err)
					_, err = s.AcceptPartyInvite(lobby(t), connect.NewRequest(&v1.AcceptPartyInviteRequest{
						PlayerUuid: member.Uuid, PartyId: invite.Msg.Party.Id,
					}))
					must(t, err)
					roster, supporter = append(roster, member), member.Uuid
				}
				expires := now.Add(2 * time.Second)
				var reads int
				s.UseSupporterEntitlements(func(_ context.Context, ids []string, at time.Time) (map[string]*v1.EconomyEntitlements, error) {
					reads++
					if tc.outage {
						return nil, errors.New("economy unavailable")
					}
					result := make(map[string]*v1.EconomyEntitlements)
					for _, id := range ids {
						if id != supporter || tc.expires && !at.Before(expires) {
							continue
						}
						entitlement := &v1.EconomyEntitlements{Supporter: &v1.SupporterPerks{QueuePriority: true}}
						if tc.expires {
							entitlement.SupporterExpiresAt = timestamppb.New(expires)
						}
						result[id] = entitlement
					}
					return result, nil
				})
				defer func() {
					must(t, s.store.WriteMatches(t.Context(), func(tx transaction) error {
						for _, id := range []string{first.Uuid, second.Uuid} {
							ticket, err := matchTicketFor(tx, id)
							if err != nil {
								return err
							}
							if ticket.id != "" {
								if err := tx.removeMatchTicket(ticket.id); err != nil {
									return err
								}
								if err := tx.remove(matchReservations, ticket.id); err != nil {
									return err
								}
							}
						}
						return nil
					}))
					if tc.party {
						for _, id := range []string{member.Uuid, second.Uuid} {
							_, err := s.LeaveParty(lobby(t), connect.NewRequest(&v1.LeavePartyRequest{PlayerUuid: id}))
							must(t, err)
						}
					}
				}()

				enqueue := func(region string, players ...*v1.PlayerRef) *v1.EnqueueResponse {
					reply, err := s.Enqueue(lobby(t), connect.NewRequest(&v1.EnqueueRequest{
						GameType: "skywars", Mode: mode, Region: region, Players: players,
					}))
					must(t, err)
					return reply.Msg
				}
				old := enqueue("", first)
				now = now.Add(time.Second)
				region := ""
				if tc.otherRegion {
					region = "east"
				}
				newer := enqueue(region, roster...)
				if tc.expires {
					require.Equal(t, int32(1), newer.Position)
					now = expires
				}
				if tc.wait > 0 {
					now = now.Add(tc.wait - time.Second)
				}
				status, err := s.GetTicket(lobby(t), connect.NewRequest(&v1.GetTicketRequest{PlayerUuid: second.Uuid}))
				must(t, err)
				require.Equal(t, tc.wantPosition, status.Msg.Position)
				if tc.wait == 0 && !tc.expires {
					require.Equal(t, tc.wantPosition, newer.Position)
				}

				live := heartbeat("arena", fleet.Name, "", true, waiting, 0, tc.openSlots)
				if tc.ranked {
					live.Event.Heartbeat.Players = []*v1.PlayerRef{member}
					s.UseRankedMatchmaking(func(context.Context, string, string, []string, time.Time) (map[string]int32, error) {
						return map[string]int32{first.Uuid: 1200, second.Uuid: tc.priorityRating, member.Uuid: 1200}, nil
					}, RankedWindow{Initial: 100, Step: 50, Maximum: 600, Every: 15 * time.Second})
				}
				must(t, s.assignTickets(t.Context(), []LiveServer{live}))
				require.Len(t, bus.events, 1)
				assignment := new(v1.PlayerAssignmentEvent)
				must(t, proto.Unmarshal(bus.events[0].Payload, assignment))
				if tc.wantPriority {
					require.Equal(t, newer.TicketId, assignment.TicketId)
					require.Len(t, assignment.Players, len(roster))
				} else {
					require.Equal(t, old.TicketId, assignment.TicketId)
				}
				if tc.wait == 0 {
					require.Equal(t, tc.readCalls, reads)
				}
			})
		}
	})
}

func TestSupporterCustomGameQuota(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		template := &api.ServerTemplate{
			ObjectMeta: metav1.ObjectMeta{Name: "arena-custom", Namespace: "nexus"},
			Spec: api.ServerTemplateSpec{
				DisplayName: "Custom Arena", Kind: api.KindCustomGame, GameType: "arena",
				PlayerCreatable: true, Image: "nexus:dev", MaxPlayers: 8, MemoryMB: 1024,
				Lifecycle: api.LifecycleSpec{WakeOnPing: true},
			},
		}
		s, _ := testServiceWith(t, store, template)
		now := time.Now().UTC()
		expires := now.Add(time.Hour)
		s.now = func() time.Time { return now }
		s.UseSupporterEntitlements(func(_ context.Context, ids []string, at time.Time) (map[string]*v1.EconomyEntitlements, error) {
			require.Equal(t, []string{ownerID}, ids)
			if !at.Before(expires) {
				return nil, nil
			}
			return map[string]*v1.EconomyEntitlements{ownerID: {
				Supporter: &v1.SupporterPerks{ExtraPrivateGameSlots: 2}, SupporterExpiresAt: timestamppb.New(expires),
			}}, nil
		})
		makeGame := func(name string) (*v1.CreateServerResponse, error) {
			reply, err := s.CreateServer(lobby(t), connect.NewRequest(&v1.CreateServerRequest{
				ActorUuid: ownerID, TemplateId: template.Name, DisplayName: name, Visibility: v1.Visibility_VISIBILITY_PUBLIC,
			}))
			if err != nil {
				return nil, err
			}
			return reply.Msg, nil
		}
		world := create(t, s, ownerID, "World", v1.Visibility_VISIBILITY_PUBLIC)
		now = now.Add(time.Second)
		first, err := makeGame("First")
		must(t, err)
		now = now.Add(time.Second)
		second, err := makeGame("Second")
		must(t, err)
		_, err = makeGame("Over capacity")
		code(t, err, connect.CodeResourceExhausted)
		_, err = s.CreateServer(lobby(t), connect.NewRequest(&v1.CreateServerRequest{ActorUuid: ownerID, TemplateId: "survival"}))
		code(t, err, connect.CodeResourceExhausted)

		// Wake checks use the owner's current allowance. Hibernated projections
		// exercise the normal wake gates even though CustomGames end by termination.
		phase(t, s, first.Server.Id, api.MinecraftServerStatus{Phase: api.PhaseHibernated})
		_, err = start(t, s, first.Server.Id, ownerID)
		must(t, err)
		require.Equal(t, api.DesiredRunning, desired(t, s, first.Server.Id))
		phase(t, s, second.Server.Id, api.MinecraftServerStatus{Phase: api.PhaseHibernated})
		now = expires
		host := second.Server.Hostnames[0]
		reply := resolve(t, s, host, "", true, false)
		require.False(t, reply.GetWaking())
		require.Contains(t, reply.GetServer().GetTags(), overQuotaTag)
		require.Equal(t, pausedDeny, resolve(t, s, host, otherID, false, true).DenyReason)
		require.Equal(t, pausedDeny, resolve(t, s, host, ownerID, false, true).DenyReason)
		_, err = start(t, s, second.Server.Id, otherID)
		code(t, err, connect.CodeFailedPrecondition)
		_, err = start(t, s, first.Server.Id, ownerID)
		code(t, err, connect.CodeFailedPrecondition)

		// The leader also discovers expiry without any wake request.
		expires = now.Add(time.Hour)
		_, err = start(t, s, first.Server.Id, ownerID)
		must(t, err)
		_, err = start(t, s, second.Server.Id, ownerID)
		must(t, err)
		now = expires
		must(t, s.reconcilePrivateGameSlots(t.Context()))
		owned := ownedServers(t, s, ownerID)
		require.Len(t, owned, 3)
		require.NotContains(t, owned[world.Id].Tags, overQuotaTag)
		for _, id := range []string{first.Server.Id, second.Server.Id} {
			require.Contains(t, owned[id].Tags, overQuotaTag)
			require.Equal(t, api.DesiredTerminated, desired(t, s, id))
			phase(t, s, id, api.MinecraftServerStatus{Phase: api.PhaseTerminated})
			require.Contains(t, ownedServers(t, s, ownerID)[id].Tags, overQuotaTag)
		}
	})
}
