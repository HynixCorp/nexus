package controlplane

import (
	"context"
	"crypto/ed25519"
	"net/http/httptest"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/social"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/proto"
)

type partyDirectory map[string]*v1.PlayerLocation

func (d partyDirectory) Lookup(_ context.Context, query string) (*v1.PlayerRef, error) {
	for id, location := range d {
		if id == query || location.Player.Name == query {
			return location.Player, nil
		}
	}
	return nil, nil
}

func (d partyDirectory) Location(id string) *v1.PlayerLocation            { return d[id] }
func (d partyDirectory) Locations() (map[string]*v1.PlayerLocation, bool) { return d, true }
func (partyDirectory) Server(context.Context, string, []string) (string, bool, bool, error) {
	return "skywars", true, true, nil
}

func TestSocialPartySharesRosterAndMatchmaking(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		template, fleet := skywars()
		core, bus := testServiceWith(t, store, template, fleet)
		ctx := t.Context()
		directory := partyDirectory{}
		for id, name := range map[string]string{ownerID: "Leader", friendID: "Friend", otherID: "Other"} {
			directory[id] = &v1.PlayerLocation{ServerId: "lobby-1", ProxyId: "edge",
				Player: &v1.PlayerRef{Uuid: id, Name: name}}
		}
		cfg := social.DefaultConfig()
		cfg.PartySize = 2
		cfg.SupporterPartySizes = map[string]int{"lantern": 3}
		cfg.InviteTTL = time.Second
		service, err := social.New(social.NewMemoryStore(), cfg, social.Dependencies{
			Directory: directory, Parties: SocialParties{Service: core},
			SupporterRank: func(_ context.Context, player string) (string, error) {
				if player == ownerID {
					return "lantern", nil
				}
				return "", nil
			},
		})
		require.NoError(t, err)
		core.UseSocialPartyCommands(service.ChangeLegacyParty)
		pub, key, err := ed25519.GenerateKey(nil)
		require.NoError(t, err)
		_, handler := service.Handler(pub)
		http := httptest.NewServer(handler)
		defer http.Close()
		api := nexusv1connect.NewSocialServiceClient(http.Client(), http.URL)
		claims := platform.Claims{Role: "proxy", Subject: "proxy:edge"}
		token, err := platform.SignToken(key, claims)
		require.NoError(t, err)
		party := func(actor string, action v1.SocialPartyAction, target string) (*v1.SocialParty, error) {
			req := connect.NewRequest(&v1.ChangeSocialPartyRequest{ActorUuid: actor, Action: action, Target: target})
			req.Header().Set("Authorization", "Bearer "+token)
			response, err := api.ChangeSocialParty(ctx, req)
			if err != nil {
				return nil, err
			}
			return response.Msg.Party, nil
		}
		invite := v1.SocialPartyAction_SOCIAL_PARTY_ACTION_INVITE
		accept := v1.SocialPartyAction_SOCIAL_PARTY_ACTION_ACCEPT
		promote := v1.SocialPartyAction_SOCIAL_PARTY_ACTION_PROMOTE
		p, err := party(ownerID, invite, friendID)
		require.NoError(t, err)
		require.EqualValues(t, 3, p.SizeLimit)
		partyID := p.Id
		// Expire the invitation in the real persisted record without sleeping.
		require.NoError(t, store.Write(ctx, func(tx transaction) error {
			return put(tx, partyInvites, memberKey(partyID, friendID), partyID,
				inviteRecord{Invitee: directory[friendID].Player, Expires: time.Now().Add(-time.Second)})
		}))
		_, err = party(friendID, accept, partyID)
		code(t, err, connect.CodePermissionDenied)

		proxy := asRole(ctx, claims.Role, claims.Subject)
		_, err = core.InviteToParty(proxy, connect.NewRequest(&v1.InviteToPartyRequest{
			LeaderUuid: ownerID, Invitee: directory[friendID].Player,
		}))
		require.NoError(t, err)
		p, err = party(friendID, accept, "Leader")
		require.NoError(t, err)
		require.Equal(t, friendID, p.Members[1].Uuid)

		_, err = party(friendID, invite, otherID)
		code(t, err, connect.CodePermissionDenied)
		_, err = party(ownerID, invite, otherID)
		require.NoError(t, err)
		_, err = party(otherID, accept, partyID)
		require.NoError(t, err)
		_, err = party(ownerID, promote, friendID)
		code(t, err, connect.CodeFailedPrecondition)
		_, err = party(ownerID, v1.SocialPartyAction_SOCIAL_PARTY_ACTION_KICK, otherID)
		require.NoError(t, err)
		p, err = party(ownerID, promote, friendID)
		require.NoError(t, err)
		require.Equal(t, friendID, p.Members[0].Uuid)

		queue := connect.NewRequest(&v1.EnqueueSocialPartyRequest{ActorUuid: friendID, GameType: template.Spec.GameType, Mode: "solo"})
		queue.Header().Set("Authorization", "Bearer "+token)
		queued, err := api.EnqueueSocialParty(ctx, queue)
		require.NoError(t, err)
		ownerTicket, err := core.GetTicket(ctx, connect.NewRequest(&v1.GetTicketRequest{PlayerUuid: ownerID}))
		require.NoError(t, err)
		require.Equal(t, queued.Msg.Ticket.TicketId, ownerTicket.Msg.TicketId)
		legacy, err := core.GetParty(ctx, connect.NewRequest(&v1.GetPartyRequest{PlayerUuid: ownerID}))
		require.NoError(t, err)
		require.Equal(t, friendID, legacy.Msg.Party.Leader.Uuid)
		_, err = party(friendID, v1.SocialPartyAction_SOCIAL_PARTY_ACTION_DISBAND, "")
		require.NoError(t, err)
		ownerTicket, err = core.GetTicket(ctx, connect.NewRequest(&v1.GetTicketRequest{PlayerUuid: ownerID}))
		require.NoError(t, err)
		require.Empty(t, ownerTicket.Msg.TicketId)
		require.NoError(t, core.flushEvents(ctx))
		var found bool
		for _, record := range bus.events {
			var event v1.SocialEvent
			if record.Subject == "nexus.social.event" && proto.Unmarshal(record.Payload, &event) == nil &&
				event.Kind == v1.SocialEventKind_SOCIAL_EVENT_KIND_PARTY_CHANGED && event.Text == "disband" {
				found = true
			}
		}
		require.True(t, found)
	})
}
