package controlplane

import (
	"testing"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

const xboxID = "00000000-0000-0000-0009-01f328ef7a12"

type editionBus struct {
	*fakeBus
	bedrockID string
}

func (b *editionBus) BedrockPlayer(id string) bool { return id == b.bedrockID }

func TestBedrockQueueAdmission(t *testing.T) {
	for _, tc := range []struct {
		name, mode, id        string
		linked                bool
		template, fleet       string
		wantJavaOnlyRejection bool
	}{
		{name: "casual defaults mixed", mode: "solo", id: xboxID},
		{name: "ranked excludes unlinked", mode: "ranked", id: xboxID, wantJavaOnlyRejection: true},
		{name: "ranked excludes linked session", mode: "solo-ranked", id: ownerID, linked: true, wantJavaOnlyRejection: true},
		{name: "ranked accepts Java even with same linked UUID", mode: "ranked", id: ownerID},
		{name: "fleet enables mixed ranked", mode: "ranked", id: ownerID, linked: true, fleet: "true"},
		{name: "template disables casual Bedrock", mode: "solo", id: xboxID, template: "false", wantJavaOnlyRejection: true},
		{name: "fleet overrides template", mode: "ranked", id: xboxID, template: "true", fleet: "false", wantJavaOnlyRejection: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			template, fleet := skywars()
			fleet.Name = "skywars-" + tc.mode
			if tc.template != "" {
				template.Spec.DefaultSettings = map[string]string{"bedrock.allowed": tc.template}
			}
			if tc.fleet != "" {
				fleet.Spec.Settings = map[string]string{"bedrock.allowed": tc.fleet}
			}
			s, bus := testService(t, template, fleet)
			if tc.linked {
				s.bus = &editionBus{fakeBus: bus, bedrockID: tc.id}
			}
			_, err := s.Enqueue(lobby(t), connect.NewRequest(&v1.EnqueueRequest{
				GameType: "skywars", Mode: tc.mode, Players: []*v1.PlayerRef{{Uuid: tc.id}},
			}))
			if tc.wantJavaOnlyRejection {
				code(t, err, connect.CodeFailedPrecondition)
			} else {
				must(t, err)
			}
		})
	}
}

func TestBedrockProfile(t *testing.T) {
	s, _ := testService(t)
	ctx := asRole(t.Context(), "proxy", "proxy:edge")
	ref := &v1.PlayerRef{Uuid: xboxID, Name: ".Xbox_Player"}
	touched, err := s.TouchProfile(ctx, connect.NewRequest(&v1.TouchProfileRequest{ProxyId: "edge", Player: ref}))
	must(t, err)
	profile, err := s.GetProfile(ctx, connect.NewRequest(&v1.GetProfileRequest{Uuid: xboxID}))
	must(t, err)
	if touched.Msg.Profile.Name != ref.Name || profile.Msg.Profile.Uuid != ref.Uuid || profile.Msg.Profile.Name != ref.Name {
		t.Fatalf("profile did not retain authenticated Bedrock identity: %v", profile.Msg.Profile)
	}
}

func TestDispatchDropsRankedTicketWhenLinkedPlayerReturnsOnBedrock(t *testing.T) {
	template, fleet := skywars()
	fleet.Name = "skywars-ranked"
	s, fake := testService(t, template, fleet)
	bus := &editionBus{fakeBus: fake}
	s.bus = bus
	queued, err := s.Enqueue(lobby(t), connect.NewRequest(&v1.EnqueueRequest{
		GameType: "skywars", Mode: "ranked", Players: []*v1.PlayerRef{{Uuid: ownerID}},
	}))
	must(t, err)
	if queued.Msg.TicketId == "" {
		t.Fatal("Java login did not receive a ranked ticket")
	}
	bus.bedrockID = ownerID
	must(t, s.assignTickets(t.Context(), nil))
	ticket, err := s.GetTicket(lobby(t), connect.NewRequest(&v1.GetTicketRequest{PlayerUuid: ownerID}))
	must(t, err)
	if ticket.Msg.TicketId != "" {
		t.Fatalf("Bedrock session retained its Java-only ticket: %v", ticket.Msg)
	}
}
