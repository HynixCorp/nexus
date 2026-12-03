package controlplane

import (
	"math"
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

func TestMatchStatBounds(t *testing.T) {
	result := &v1.MatchResult{DurationSeconds: 90, Participants: []*v1.PlayerRef{{Uuid: ownerID}}}
	for _, tc := range []struct {
		stat  string
		delta int64
		valid bool
	}{
		{"wins", 1, true}, {"losses", 0, true}, {"games_played", 2, false}, {"matches_played", -1, false},
		{"seconds_played", 90, true}, {"seconds_played", 91, false}, {"seconds_played", -1, false},
		{"best_time_ms", 85400, true}, {"adjustment", -1, true}, {"kills", math.MaxInt64, false}, {"adjustment", math.MinInt64, false},
	} {
		result.Stats = map[string]*v1.StatDeltas{ownerID: {Deltas: map[string]int64{tc.stat: tc.delta}}}
		_, err := matchRoster(result)
		if (err == nil) != tc.valid {
			t.Errorf("%s delta %d: %v", tc.stat, tc.delta, err)
		}
	}
}
