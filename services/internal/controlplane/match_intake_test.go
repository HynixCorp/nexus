package controlplane

import (
	"testing"

	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

func TestMatchPolicyUsesTemplateKindAndMode(t *testing.T) {
	for _, tc := range []struct {
		name                     string
		kind, templateKind       api.ServerKind
		policy, mode, resultMode string
		want                     bool
	}{
		{"official", api.KindMinigame, api.KindMinigame, "", "ranked", "ranked", true},
		{"disabled template", api.KindMinigame, api.KindMinigame, "disabled", "ranked", "ranked", false},
		{"wrong template kind", api.KindMinigame, api.KindPersistent, "", "casual", "casual", false},
		{"wrong mode", api.KindMinigame, api.KindMinigame, "", "casual", "ranked", false},
		{"custom by default", api.KindCustomGame, api.KindMinigame, "", "casual", "casual", false},
		{"custom opt-in", api.KindCustomGame, api.KindMinigame, "enabled", "casual", "casual", true},
		{"custom ranked opt-in", api.KindCustomGame, api.KindMinigame, "enabled", "ranked", "ranked", false},
		{"persistent by default", api.KindPersistent, api.KindPersistent, "", "casual", "casual", false},
		{"persistent opt-in", api.KindPersistent, api.KindPersistent, "enabled", "casual", "casual", true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			cr := &api.MinecraftServer{Spec: api.MinecraftServerSpec{
				Kind: tc.kind, GameType: "duels", Settings: map[string]string{"game.mode": tc.mode},
			}}
			template := &api.ServerTemplate{Spec: api.ServerTemplateSpec{Kind: tc.templateKind, GameType: "duels"}}
			if tc.policy != "" {
				template.Annotations = map[string]string{matchRewardsAnnotation: tc.policy}
			}
			result := &v1.MatchResult{GameType: "duels", Mode: tc.resultMode}
			if got := matchAllowed(cr, template, result); got != tc.want {
				t.Fatalf("template policy admitted = %v, want %v", got, tc.want)
			}
		})
	}
}

func TestRankedReviewAdmission(t *testing.T) {
	const id = "10000000-0000-4000-8000-000000000001"
	r := &v1.MatchResult{Mode: "solo-ranked", Participants: []*v1.PlayerRef{{Uuid: id}}, ReviewParticipantUuid: id}
	if _, err := matchRoster(r); err != nil {
		t.Fatal(err)
	}
	r.Mode = "casual"
	if _, err := matchRoster(r); err == nil {
		t.Fatal("accepted casual hold")
	}
	r.Mode = "ranked"
	r.Participants = nil
	if _, err := matchRoster(r); err == nil {
		t.Fatal("accepted nonparticipant hold")
	}
}
