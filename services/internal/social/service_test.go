package social

import (
	"context"
	"crypto/ed25519"
	"net/http"
	"net/http/cookiejar"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/moderation"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/webauth"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

const (
	alexID  = "00000000-0000-0000-0000-000000000001"
	steveID = "00000000-0000-0000-0000-000000000002"
	samID   = "00000000-0000-0000-0000-000000000003"
)

type testDirectory struct {
	players  map[string]*v1.PlayerLocation
	joinable bool
}

func (d *testDirectory) Lookup(_ context.Context, input string) (*v1.PlayerRef, error) {
	for id, location := range d.players {
		if input == id || strings.EqualFold(input, location.Player.Name) {
			return location.Player, nil
		}
	}
	return nil, nil
}

func (d *testDirectory) Location(id string) *v1.PlayerLocation            { return d.players[id] }
func (d *testDirectory) Locations() (map[string]*v1.PlayerLocation, bool) { return d.players, true }
func (d *testDirectory) Server(_ context.Context, _ string, _ []string) (string, bool, bool, error) {
	return "uhc", true, d.joinable, nil
}

type fixture struct {
	service   *Service
	directory *testDirectory
	client    nexusv1connect.SocialServiceClient
	token     string
	key       ed25519.PrivateKey
	now       time.Time
	muted     map[string]bool
}

func newFixture(t *testing.T, store Store) *fixture {
	t.Helper()
	dir := &testDirectory{players: map[string]*v1.PlayerLocation{}, joinable: true}
	for id, name := range map[string]string{alexID: "Alex", steveID: "Steve", samID: "Sam"} {
		dir.players[id] = &v1.PlayerLocation{Player: &v1.PlayerRef{Uuid: id, Name: name}, ProxyId: "edge-a", ServerId: "uhc"}
	}
	dir.players[steveID].ProxyId = "edge-b"
	f := &fixture{directory: dir, now: time.Now().UTC(), muted: map[string]bool{}}
	cfg := DefaultConfig()
	cfg.MessageLimit = 2
	cfg.GuildXPPerLevel = 25
	cfg.Profanity = []string{"badword"}
	service, err := New(store, cfg, Dependencies{Directory: dir,
		Muted: func(_ context.Context, player, _ string, _ time.Time) (bool, error) { return f.muted[player], nil }})
	require.NoError(t, err)
	f.service = service
	f.service.now = func() time.Time { return f.now }
	public, key, err := ed25519.GenerateKey(nil)
	require.NoError(t, err)
	f.key = key
	path, handler := service.Handler(public)
	mux := http.NewServeMux()
	mux.Handle(path, handler)
	server := httptest.NewServer(mux)
	t.Cleanup(server.Close)
	f.client = nexusv1connect.NewSocialServiceClient(server.Client(), server.URL)
	f.token = f.credential(t, "proxy", "proxy:*")
	return f
}

func (f *fixture) credential(t *testing.T, role, subject string) string {
	t.Helper()
	token, err := platform.SignToken(f.key, platform.Claims{Role: role, Subject: subject})
	require.NoError(t, err)
	return token
}

func authorized[T any](request *T, token string) *connect.Request[T] {
	r := connect.NewRequest(request)
	r.Header().Set("Authorization", "Bearer "+token)
	return r
}

func (f *fixture) friend(ctx context.Context, actor, target string, action v1.FriendAction) error {
	_, err := f.client.ChangeFriend(ctx, authorized(&v1.ChangeFriendRequest{ActorUuid: actor, Target: target, Action: action}, f.token))
	return err
}

func (f *fixture) friends(t *testing.T, id string) *v1.GetFriendsResponse {
	t.Helper()
	res, err := f.client.GetFriends(t.Context(), authorized(&v1.GetFriendsRequest{ActorUuid: id}, f.token))
	require.NoError(t, err)
	return res.Msg
}

func (f *fixture) settings(t *testing.T, id string, settings *v1.SocialSettings) {
	t.Helper()
	_, err := f.client.UpdateSocialSettings(t.Context(), authorized(&v1.UpdateSocialSettingsRequest{
		ActorUuid: id, Settings: settings}, f.token))
	require.NoError(t, err)
}

func (f *fixture) dm(t *testing.T, actor, target, text string) (*connect.Response[v1.SendSocialMessageResponse], error) {
	t.Helper()
	return f.client.SendSocialMessage(t.Context(), authorized(&v1.SendSocialMessageRequest{
		ActorUuid: actor, Target: target, Text: text}, f.token))
}

func (f *fixture) guild(t *testing.T, actor string, action v1.SocialGuildAction, target, name, tag, text string) (*v1.SocialGuild, error) {
	t.Helper()
	res, err := f.client.ChangeSocialGuild(t.Context(), authorized(&v1.ChangeSocialGuildRequest{
		ActorUuid: actor, Action: action, Target: target, Name: name, Tag: tag, Text: text}, f.token))
	if err != nil {
		return nil, err
	}
	return res.Msg.Guild, nil
}

func (f *fixture) events(t *testing.T) []*v1.SocialEvent {
	t.Helper()
	var events []*v1.SocialEvent
	for {
		available, err := f.service.store.deliver(t.Context(), f.now, func(payload []byte) error {
			event := &v1.SocialEvent{}
			if err := proto.Unmarshal(payload, event); err != nil {
				return err
			}
			events = append(events, event)
			return nil
		})
		require.NoError(t, err)
		if !available {
			return events
		}
	}
}

func TestSocialStoreContracts(t *testing.T) {
	t.Run("memory", func(t *testing.T) {
		t.Run("friends and messages", func(t *testing.T) { exerciseFriendsAndMessages(t, NewMemoryStore()) })
		t.Run("guild roles and XP", func(t *testing.T) { exerciseGuild(t, NewMemoryStore()) })
	})
	t.Run("postgres", func(t *testing.T) {
		t.Run("friends and messages", func(t *testing.T) { exerciseFriendsAndMessages(t, testPostgres(t)) })
		t.Run("guild roles and XP", func(t *testing.T) { exerciseGuild(t, testPostgres(t)) })
	})
}

func testPostgres(t *testing.T) Store {
	t.Helper()
	dsn := os.Getenv("NEXUS_TEST_POSTGRES_URL")
	if dsn == "" {
		t.Skip("NEXUS_TEST_POSTGRES_URL is unset")
	}
	admin, err := pgxpool.New(t.Context(), dsn)
	require.NoError(t, err)
	schema := "social_test_" + strings.ReplaceAll(uuid.NewString(), "-", "")
	_, err = admin.Exec(t.Context(), "CREATE SCHEMA "+schema)
	require.NoError(t, err)
	t.Cleanup(func() {
		_, err := admin.Exec(context.Background(), "DROP SCHEMA "+schema+" CASCADE")
		require.NoError(t, err)
		admin.Close()
	})
	config, err := pgxpool.ParseConfig(dsn)
	require.NoError(t, err)
	config.ConnConfig.RuntimeParams["search_path"] = schema
	pool, err := pgxpool.NewWithConfig(t.Context(), config)
	require.NoError(t, err)
	t.Cleanup(pool.Close)
	store, err := NewPostgresStore(t.Context(), pool)
	require.NoError(t, err)
	return store
}

func exerciseFriendsAndMessages(t *testing.T, store Store) {
	f := newFixture(t, store)
	f.settings(t, steveID, &v1.SocialSettings{FriendRequests: v1.SocialPrivacy_SOCIAL_PRIVACY_NOBODY})
	require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(f.friend(t.Context(), alexID, steveID, v1.FriendAction_FRIEND_ACTION_REQUEST)))
	f.settings(t, steveID, &v1.SocialSettings{FriendRequests: v1.SocialPrivacy_SOCIAL_PRIVACY_EVERYONE,
		PrivateMessages: v1.SocialPrivacy_SOCIAL_PRIVACY_FRIENDS})
	_, err := f.dm(t, alexID, "steve", "stranger")
	require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
	require.NoError(t, f.friend(t.Context(), alexID, "Steve", v1.FriendAction_FRIEND_ACTION_REQUEST))
	require.Len(t, f.friends(t, steveID).Incoming, 1)
	require.NoError(t, f.friend(t.Context(), steveID, alexID, v1.FriendAction_FRIEND_ACTION_DENY))
	require.Empty(t, f.friends(t, alexID).Outgoing)
	require.NoError(t, f.friend(t.Context(), alexID, steveID, v1.FriendAction_FRIEND_ACTION_REQUEST))
	require.NoError(t, f.friend(t.Context(), steveID, alexID, v1.FriendAction_FRIEND_ACTION_ACCEPT))
	friend := f.friends(t, alexID).Friends[0]
	require.True(t, friend.Online)
	require.True(t, friend.Joinable)
	require.Equal(t, "uhc", friend.GameType)
	f.directory.joinable = false
	require.Equal(t, connect.CodeFailedPrecondition, connect.CodeOf(f.friend(t.Context(), alexID, steveID, v1.FriendAction_FRIEND_ACTION_JOIN)))
	f.directory.joinable = true
	require.NoError(t, f.friend(t.Context(), alexID, steveID, v1.FriendAction_FRIEND_ACTION_JOIN))

	// A specific proxy only acts for its own local players.
	_, err = f.client.GetFriends(t.Context(), authorized(&v1.GetFriendsRequest{ActorUuid: steveID},
		f.credential(t, "proxy", "proxy:edge-a")))
	require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
	f.muted[alexID] = true
	_, err = f.dm(t, alexID, steveID, "muted")
	require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
	delete(f.muted, alexID)
	dm, err := f.dm(t, alexID, steveID, "<red>hello")
	require.NoError(t, err)
	reply, err := f.dm(t, steveID, "", "reply")
	require.NoError(t, err)
	require.Equal(t, alexID, reply.Msg.Recipient.Uuid)
	_, err = f.dm(t, alexID, "", "second")
	require.NoError(t, err)
	_, err = f.dm(t, alexID, "", "limited")
	require.Equal(t, connect.CodeResourceExhausted, connect.CodeOf(err))

	staff, err := moderation.SignModeratorToken(f.key, "case-review", f.now, f.now.Add(time.Hour))
	require.NoError(t, err)
	req := &v1.GetSocialEvidenceRequest{EvidenceRef: dm.Msg.EvidenceRef}
	evidence, err := f.client.GetSocialEvidence(t.Context(), authorized(req, staff))
	require.NoError(t, err)
	require.Equal(t, "<red>hello", evidence.Msg.Message.Text)
	_, err = f.client.GetSocialEvidence(t.Context(), authorized(req, f.token))
	require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
	delegated, err := moderation.SignModeratorToken(f.key, "proxy/edge-a", f.now, f.now.Add(time.Hour))
	require.NoError(t, err)
	_, err = f.client.GetSocialEvidence(t.Context(), authorized(req, delegated))
	require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))

	off := false
	f.settings(t, steveID, &v1.SocialSettings{FriendNotifications: &off})
	require.NoError(t, f.service.notifyPresence(t.Context(), f.directory.players[alexID].Player, true))
	require.NoError(t, f.service.notifyPresence(t.Context(), f.directory.players[steveID].Player, false))
	events := f.events(t)
	var joined, left, gotMessage bool
	for _, event := range events {
		switch {
		case event.Kind == v1.SocialEventKind_SOCIAL_EVENT_KIND_FRIEND_ONLINE:
			t.Fatal("received a disabled presence notification")
		case event.Kind == v1.SocialEventKind_SOCIAL_EVENT_KIND_JOIN_FRIEND:
			joined = event.ServerId == "uhc" && event.RecipientUuids[0] == alexID
		case event.Kind == v1.SocialEventKind_SOCIAL_EVENT_KIND_FRIEND_OFFLINE:
			left = event.RecipientUuids[0] == alexID
		case event.EvidenceRef == dm.Msg.EvidenceRef:
			gotMessage = event.RecipientUuids[0] == steveID
		}
	}
	require.True(t, joined && left && gotMessage)

	f.now = f.now.Add(f.service.cfg.MessageWindow)
	require.NoError(t, f.friend(t.Context(), steveID, alexID, v1.FriendAction_FRIEND_ACTION_BLOCK))
	_, err = f.dm(t, alexID, steveID, "blocked")
	require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
	require.Empty(t, f.friends(t, alexID).Friends)
	require.Len(t, f.friends(t, steveID).Blocked, 1)
	f.settings(t, steveID, &v1.SocialSettings{PrivateMessages: v1.SocialPrivacy_SOCIAL_PRIVACY_EVERYONE})
	_, onlineErr := f.dm(t, alexID, "", "reply after block")
	require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(onlineErr))
	delete(f.directory.players, steveID)
	_, offlineErr := f.dm(t, alexID, "", "reply after disconnect")
	require.EqualError(t, offlineErr, onlineErr.Error())
	f.now = f.now.Add(f.service.cfg.EvidenceRetention)
	require.NoError(t, store.prune(t.Context(), f.now))
	_, err = f.client.GetSocialEvidence(t.Context(), authorized(req, f.credential(t, "admin", "admin:ops")))
	require.Equal(t, connect.CodeNotFound, connect.CodeOf(err))
}

func exerciseGuild(t *testing.T, store Store) {
	f := newFixture(t, store)
	create := v1.SocialGuildAction_SOCIAL_GUILD_ACTION_CREATE
	_, err := f.guild(t, alexID, create, "", "Bad-Word", "BW", "")
	require.Equal(t, connect.CodeInvalidArgument, connect.CodeOf(err))
	guild, err := f.guild(t, alexID, create, "", "The Watch", "TW", "")
	require.NoError(t, err)
	require.Equal(t, "TW", guild.Tag)
	_, err = f.guild(t, samID, create, "", "Another Guild", "tw", "")
	require.Equal(t, connect.CodeAlreadyExists, connect.CodeOf(err))

	_, err = f.guild(t, steveID, v1.SocialGuildAction_SOCIAL_GUILD_ACTION_REQUEST_JOIN, guild.Id, "", "", "")
	require.NoError(t, err)
	_, err = f.guild(t, alexID, v1.SocialGuildAction_SOCIAL_GUILD_ACTION_APPROVE_JOIN, steveID, "", "", "")
	require.NoError(t, err)
	_, err = f.guild(t, steveID, v1.SocialGuildAction_SOCIAL_GUILD_ACTION_SET_MOTD, "", "", "", "member cannot")
	require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
	_, err = f.guild(t, alexID, v1.SocialGuildAction_SOCIAL_GUILD_ACTION_PROMOTE, steveID, "", "", "")
	require.NoError(t, err)
	_, err = f.guild(t, steveID, v1.SocialGuildAction_SOCIAL_GUILD_ACTION_INVITE, samID, "", "", "")
	require.NoError(t, err)
	_, err = f.guild(t, samID, v1.SocialGuildAction_SOCIAL_GUILD_ACTION_ACCEPT_INVITE, guild.Id, "", "", "")
	require.NoError(t, err)
	_, err = f.guild(t, steveID, v1.SocialGuildAction_SOCIAL_GUILD_ACTION_KICK, alexID, "", "", "")
	require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
	_, err = f.guild(t, alexID, v1.SocialGuildAction_SOCIAL_GUILD_ACTION_TRANSFER, steveID, "", "", "")
	require.NoError(t, err)
	_, err = f.guild(t, alexID, v1.SocialGuildAction_SOCIAL_GUILD_ACTION_SET_MOTD, "", "", "", "Ready at dusk")
	require.NoError(t, err)

	match := &v1.MatchResultEvent{ServerId: "uhc", At: timestamppb.New(f.now.Add(time.Second)), Result: &v1.MatchResult{
		ResultId: "result-1", DurationSeconds: 40, Participants: []*v1.PlayerRef{{Uuid: alexID}, {Uuid: steveID}, {Uuid: steveID}},
		Winners: []*v1.PlayerRef{{Uuid: steveID}, {Uuid: samID}}}}
	require.NoError(t, f.service.applyMatch(t.Context(), match))
	require.NoError(t, f.service.applyMatch(t.Context(), match))
	board, err := f.client.GetGuildLeaderboard(t.Context(), authorized(&v1.GetGuildLeaderboardRequest{ActorUuid: alexID}, f.token))
	require.NoError(t, err)
	require.Len(t, board.Msg.Entries, 1)
	require.EqualValues(t, 25, board.Msg.Entries[0].Xp)
	require.EqualValues(t, 2, board.Msg.Entries[0].Level)
	tags, err := f.client.GetGuildTags(t.Context(), authorized(&v1.GetGuildTagsRequest{PlayerUuids: []string{alexID, alexID, samID}}, f.token))
	require.NoError(t, err)
	require.Len(t, tags.Msg.Tags, 2)
	require.Equal(t, "TW", tags.Msg.Tags[0].Tag)
	_, err = f.guild(t, steveID, v1.SocialGuildAction_SOCIAL_GUILD_ACTION_DISBAND, "", "", "", "")
	require.NoError(t, err)
	tags, err = f.client.GetGuildTags(t.Context(), authorized(&v1.GetGuildTagsRequest{PlayerUuids: []string{alexID, samID}}, f.token))
	require.NoError(t, err)
	require.Empty(t, tags.Msg.Tags)
}

func TestWebSocialSessionOverridesActor(t *testing.T) {
	f := newFixture(t, NewMemoryStore())
	const origin = "http://localhost:5173"
	_, webKey, err := ed25519.GenerateKey(nil)
	require.NoError(t, err)
	serviceKey := f.key.Public().(ed25519.PublicKey)
	auth, err := webauth.New(webauth.Config{Origin: origin, SigningKey: webKey,
		ServiceKey: serviceKey, Store: webauth.NewMemoryStore()})
	require.NoError(t, err)
	mux := http.NewServeMux()
	mux.Handle(auth.Handler())
	mux.Handle(f.service.Handler(serviceKey))
	server := httptest.NewServer(auth.Middleware(mux))
	defer server.Close()
	client := server.Client()
	client.Jar, err = cookiejar.New(nil)
	require.NoError(t, err)
	login := nexusv1connect.NewAuthServiceClient(client, server.URL)
	issued, err := login.CreateLinkCode(t.Context(), authorized(&v1.CreateLinkCodeRequest{
		Player: f.directory.players[alexID].Player}, f.credential(t, "proxy", "proxy:test")))
	require.NoError(t, err)
	redeem := connect.NewRequest(&v1.RedeemLinkCodeRequest{Code: issued.Msg.Code})
	redeem.Header().Set("Origin", origin)
	_, err = login.RedeemLinkCode(t.Context(), redeem)
	require.NoError(t, err)

	api := nexusv1connect.NewSocialServiceClient(client, server.URL)
	change := connect.NewRequest(&v1.ChangeFriendRequest{ActorUuid: steveID, Target: samID,
		Action: v1.FriendAction_FRIEND_ACTION_REQUEST})
	change.Header().Set("Origin", origin)
	_, err = api.ChangeFriend(t.Context(), change)
	require.NoError(t, err)
	require.Len(t, f.friends(t, alexID).Outgoing, 1)
	require.Empty(t, f.friends(t, steveID).Outgoing)
	change.Header().Del("Origin")
	_, err = api.ChangeFriend(t.Context(), change)
	require.Equal(t, connect.CodeUnauthenticated, connect.CodeOf(err))
}
