package controlplane

import (
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/proto"
)

func TestProfileTouchPreservesPlanAndRoles(t *testing.T) {
	t.Parallel()
	s, _ := testService(t)
	ctx := asRole(t.Context(), "proxy", "proxy:edge")
	now := time.Now()
	s.now = func() time.Time { return now }
	first, err := s.TouchProfile(ctx, connect.NewRequest(&v1.TouchProfileRequest{
		Player: &v1.PlayerRef{Uuid: ownerID, Name: "First"}, ProxyId: "edge",
	}))
	must(t, err)
	if first.Msg.Profile.Plan != "free" || first.Msg.Profile.MaxOwnedServers != 1 {
		t.Fatalf("unexpected default profile %v", first.Msg.Profile)
	}
	original := first.Msg.Profile.FirstSeen.AsTime()
	must(t, s.store.Write(t.Context(), func(tx transaction) error {
		profile := proto.CloneOf(first.Msg.Profile)
		profile.Plan, profile.Roles = "pro", []string{"host"}
		return put(tx, players, ownerID, "pro", profile)
	}))
	now = now.Add(time.Minute)
	second, err := s.TouchProfile(ctx, connect.NewRequest(&v1.TouchProfileRequest{
		Player: &v1.PlayerRef{Uuid: ownerID, Name: "Second"}, ProxyId: "edge", Locale: "es_EC",
	}))
	must(t, err)
	profile := second.Msg.Profile
	if profile.Name != "Second" || profile.Locale != "es_EC" || profile.Plan != "pro" ||
		len(profile.Roles) != 1 || profile.MaxOwnedServers != 10 ||
		!profile.FirstSeen.AsTime().Equal(original) || !profile.LastSeen.AsTime().Equal(now) {
		t.Fatalf("unexpected updated profile %v", profile)
	}
}

func TestPartyInviteExpiryAndLeaderDisband(t *testing.T) {
	t.Parallel()
	s, bus := testService(t)
	now := time.Now()
	s.now = func() time.Time { return now }
	invite := &v1.InviteToPartyRequest{LeaderUuid: ownerID, Invitee: &v1.PlayerRef{Uuid: friendID}}
	party, err := s.InviteToParty(lobby(t), connect.NewRequest(invite))
	must(t, err)
	accept := &v1.AcceptPartyInviteRequest{PlayerUuid: friendID, PartyId: party.Msg.Party.Id}
	now = now.Add(inviteTTL)
	_, err = s.AcceptPartyInvite(lobby(t), connect.NewRequest(accept))
	code(t, err, connect.CodePermissionDenied)
	must(t, s.expireInvites(t.Context()))
	_, err = s.InviteToParty(lobby(t), connect.NewRequest(invite))
	must(t, err)
	_, err = s.AcceptPartyInvite(lobby(t), connect.NewRequest(accept))
	must(t, err)
	_, err = s.InviteToParty(lobby(t), connect.NewRequest(&v1.InviteToPartyRequest{
		LeaderUuid: friendID, Invitee: &v1.PlayerRef{Uuid: otherID},
	}))
	code(t, err, connect.CodePermissionDenied)
	_, err = s.LeaveParty(lobby(t), connect.NewRequest(&v1.LeavePartyRequest{PlayerUuid: ownerID}))
	must(t, err)
	after, err := s.GetParty(lobby(t), connect.NewRequest(&v1.GetPartyRequest{PlayerUuid: friendID}))
	must(t, err)
	if after.Msg.Party != nil {
		t.Fatalf("disband left member in party %v", after.Msg.Party)
	}
	must(t, s.flushEvents(t.Context()))
	want := []string{"invite", "invite", "join", "disband"}
	if len(bus.events) != len(want) {
		t.Fatalf("unexpected number of party events: %d", len(bus.events))
	}
	for i, e := range bus.events {
		var event v1.PartyEvent
		must(t, proto.Unmarshal(e.Payload, &event))
		if e.Subject != partySubject+party.Msg.Party.Id || event.Type != want[i] {
			t.Fatalf("event %d after party mutation %v", i, &event)
		}
	}
}

func TestTouchProfileProxyIdentity(t *testing.T) {
	t.Parallel()
	s, _ := testService(t)
	for _, test := range []struct {
		subject, proxyID string
		want             connect.Code
	}{
		{subject: "proxy:edge-1", proxyID: "edge-1"},
		{subject: "proxy:*", proxyID: "edge-1"},
		{subject: "proxy:*", proxyID: "edge-2"},
		{subject: "proxy:edge-1", proxyID: "edge-2", want: connect.CodePermissionDenied},
		{subject: "proxy:*", proxyID: "", want: connect.CodeInvalidArgument},
	} {
		ctx := asRole(t.Context(), "proxy", test.subject)
		_, err := s.TouchProfile(ctx, connect.NewRequest(&v1.TouchProfileRequest{
			Player: &v1.PlayerRef{Uuid: ownerID}, ProxyId: test.proxyID,
		}))
		if test.want == 0 {
			must(t, err)
		} else {
			code(t, err, test.want)
		}
	}
}
