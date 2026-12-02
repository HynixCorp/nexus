package social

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
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/proto"
)

func TestPublicGuildStandings(t *testing.T) {
	for _, test := range []struct {
		name  string
		store func(*testing.T) Store
	}{
		{"memory", func(*testing.T) Store { return NewMemoryStore() }},
		{"postgres", testPostgres},
	} {
		t.Run(test.name, func(t *testing.T) {
			f := newFixture(t, test.store(t))
			f.now = f.now.Truncate(time.Minute).Add(time.Second)
			guild, err := f.guild(t, alexID, v1.SocialGuildAction_SOCIAL_GUILD_ACTION_CREATE, "", "Example Guild", "EG", "")
			require.NoError(t, err)
			ctx := t.Context()
			for _, test := range []struct {
				name  string
				limit int32
				code  connect.Code
			}{
				{"default", 0, 0}, {"one", 1, 0}, {"invalid", 101, connect.CodeInvalidArgument},
			} {
				t.Run(test.name, func(t *testing.T) {
					// Public standings are independent of an actor supplied by a caller.
					standings, err := f.client.GetGuildLeaderboard(ctx, connect.NewRequest(&v1.GetGuildLeaderboardRequest{
						ActorUuid: steveID, Limit: test.limit,
					}))
					if test.code != 0 {
						require.Equal(t, test.code, connect.CodeOf(err), err)
						return
					}
					require.NoError(t, err)
					require.Len(t, standings.Msg.Entries, 1)
					require.Equal(t, guild.Id, standings.Msg.Entries[0].GuildId)
					require.Equal(t, "EG", standings.Msg.Entries[0].Tag)
				})
			}
			request := connect.NewRequest(&v1.GetGuildLeaderboardRequest{})
			request.Header().Set("Authorization", "Bearer invalid")
			_, err = f.client.GetGuildLeaderboard(ctx, request)
			require.Equal(t, connect.CodeUnauthenticated, connect.CodeOf(err), err)
			_, err = f.client.GetSocialGuild(ctx, connect.NewRequest(&v1.GetSocialGuildRequest{ActorUuid: alexID}))
			require.Equal(t, connect.CodeUnauthenticated, connect.CodeOf(err), err)
			_, err = f.client.ChangeSocialGuild(ctx, connect.NewRequest(&v1.ChangeSocialGuildRequest{
				ActorUuid: alexID, Action: v1.SocialGuildAction_SOCIAL_GUILD_ACTION_DISBAND,
			}))
			require.Equal(t, connect.CodeUnauthenticated, connect.CodeOf(err), err)
			for i := 3; i < 60; i++ {
				_, err = f.client.GetGuildLeaderboard(ctx, connect.NewRequest(&v1.GetGuildLeaderboardRequest{}))
				require.NoError(t, err)
			}
			request = connect.NewRequest(&v1.GetGuildLeaderboardRequest{})
			request.Header().Set("X-Forwarded-For", "203.0.113.99")
			_, err = f.client.GetGuildLeaderboard(ctx, request)
			require.Equal(t, connect.CodeResourceExhausted, connect.CodeOf(err), err)
			f.now = f.now.Add(time.Minute)
			_, err = f.client.GetGuildLeaderboard(ctx, connect.NewRequest(&v1.GetGuildLeaderboardRequest{}))
			require.NoError(t, err)
		})
	}
}

func TestWorkloadGuildTagsScope(t *testing.T) {
	f := newFixture(t, NewMemoryStore())
	// Construct the dependency before mounting the handler used by this test.
	s, err := New(f.service.store, f.service.cfg, Dependencies{Directory: f.directory, PaperGuildTags: func(
		_ context.Context, claims platform.Claims, ids []string,
	) bool {
		return claims.ServerUID == "valid" && len(ids) == 1 && ids[0] == alexID
	}})
	require.NoError(t, err)
	_, handler := s.Handler(f.key.Public().(ed25519.PublicKey))
	server := httptest.NewServer(handler)
	t.Cleanup(server.Close)
	client := nexusv1connect.NewSocialServiceClient(server.Client(), server.URL)
	for _, test := range []struct {
		name string
		ids  []string
		uid  string
		code connect.Code
	}{
		{"on-server", []string{alexID}, "valid", 0},
		{"other server", []string{steveID}, "valid", connect.CodePermissionDenied},
		{"mixed", []string{alexID, steveID}, "valid", connect.CodePermissionDenied},
		{"stale", []string{alexID}, "revoked", connect.CodePermissionDenied},
		{"unbound", []string{alexID}, "", connect.CodePermissionDenied},
	} {
		t.Run(test.name, func(t *testing.T) {
			token, err := platform.SignToken(f.key, platform.Claims{Role: "server", Subject: "server:game", ServerUID: test.uid})
			require.NoError(t, err)
			_, err = client.GetGuildTags(t.Context(), authorized(&v1.GetGuildTagsRequest{PlayerUuids: test.ids}, token))
			if test.code == 0 {
				require.NoError(t, err)
				_, err = client.GetSocialGuild(t.Context(), authorized(&v1.GetSocialGuildRequest{ActorUuid: alexID}, token))
				require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), err)
			} else {
				require.Equal(t, test.code, connect.CodeOf(err), err)
			}
		})
	}
}

func TestGuildTagInvalidationContainsOnlyDisplayRecipients(t *testing.T) {
	for _, test := range []struct {
		name     string
		kind     v1.SocialEventKind
		action   string
		affected []string
	}{
		{"join", v1.SocialEventKind_SOCIAL_EVENT_KIND_GUILD_CHANGED, "join", []string{steveID}},
		{"kick", v1.SocialEventKind_SOCIAL_EVENT_KIND_GUILD_CHANGED, "kick", []string{steveID}},
		{"disband", v1.SocialEventKind_SOCIAL_EVENT_KIND_GUILD_CHANGED, "disband", []string{alexID, steveID}},
		{"motd", v1.SocialEventKind_SOCIAL_EVENT_KIND_GUILD_CHANGED, "motd", nil},
		{"DM", v1.SocialEventKind_SOCIAL_EVENT_KIND_PRIVATE_MESSAGE, "private", nil},
	} {
		t.Run(test.name, func(t *testing.T) {
			event := &v1.SocialEvent{Kind: test.kind, RecipientUuids: []string{alexID, steveID}, Text: test.action,
				Actor: &v1.PlayerRef{Uuid: steveID}, EvidenceRef: "reference"}
			data, err := proto.Marshal(event)
			require.NoError(t, err)
			calls := map[string]*v1.SocialEvent{}
			err = publishSocialEvent(t.Context(), publishFunc(func(_ context.Context, subject string, data []byte) error {
				calls[subject] = new(v1.SocialEvent)
				return proto.Unmarshal(data, calls[subject])
			}), data)
			require.NoError(t, err)
			require.True(t, proto.Equal(event, calls[eventSubject]))
			if len(test.affected) > 0 {
				require.True(t, proto.Equal(&v1.SocialEvent{
					Kind: test.kind, RecipientUuids: test.affected,
				}, calls[GuildTagsSubject]))
			} else {
				require.NotContains(t, calls, GuildTagsSubject)
			}
		})
	}
}
