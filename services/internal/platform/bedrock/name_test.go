package bedrock

import "testing"

func TestPlayerName(t *testing.T) {
	for _, tc := range []struct {
		name string
		want bool
	}{
		{"JavaAccount", true},
		{".Xbox_Player", true},
		{"+玩家", true},
		{"~Xbox", true},
		{"!Xbox", true},
		{".", false},
		{".GamertagWithMoreThan15Letters", false},
		{"/Xbox", false},
		{".Xbox Player", false},
		{".Xbox\nNext", false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if got := ValidPlayerName(tc.name); got != tc.want {
				t.Fatalf("ValidPlayerName(%q) = %v, want %v", tc.name, got, tc.want)
			}
		})
	}
}
