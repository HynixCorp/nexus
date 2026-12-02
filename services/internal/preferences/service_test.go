package preferences

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"testing"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/webauth"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/stretchr/testify/require"
)

const (
	here = "d947f5fb-cc74-4989-8e63-744bfc417834"
	away = "7c828237-a79f-4f68-a468-5fe8d4900bee"
)

func eachStore(t *testing.T, run func(*testing.T, Store)) {
	t.Helper()
	t.Run("memory", func(t *testing.T) { run(t, NewMemoryStore()) })
	t.Run("postgres", func(t *testing.T) {
		dsn := os.Getenv("NEXUS_TEST_POSTGRES_URL")
		if dsn == "" {
			t.Skip("NEXUS_TEST_POSTGRES_URL is not set")
		}
		admin, err := pgxpool.New(t.Context(), dsn)
		require.NoError(t, err)
		t.Cleanup(admin.Close)
		schema := "preferences_test_" + strings.ReplaceAll(uuid.NewString(), "-", "")
		_, err = admin.Exec(t.Context(), "CREATE SCHEMA "+schema)
		require.NoError(t, err)
		t.Cleanup(func() {
			_, err := admin.Exec(context.Background(), "DROP SCHEMA "+schema+" CASCADE")
			require.NoError(t, err)
		})
		cfg, err := pgxpool.ParseConfig(dsn)
		require.NoError(t, err)
		cfg.ConnConfig.RuntimeParams["search_path"] = schema
		pool, err := pgxpool.NewWithConfig(t.Context(), cfg)
		require.NoError(t, err)
		t.Cleanup(pool.Close)
		store, err := NewPostgresStore(t.Context(), pool)
		require.NoError(t, err)
		_, err = NewPostgresStore(t.Context(), pool)
		require.NoError(t, err)
		run(t, store)
	})
}

type knownWorkloads struct{}

func (knownWorkloads) GameReadWorkload(_ context.Context, claims platform.Claims) (string, string, bool) {
	if claims.ServerUID != "current" {
		return "", "", false
	}
	switch claims.Subject {
	case "server:build-a", "server:build-b":
		return "buildbattle", "fleet:solo", true
	case "server:build-c":
		return "buildbattle", "fleet:doubles", true
	case "server:bridge":
		return "bridge", "fleet:bridge", true
	case "server:kitpvp":
		return "kitpvp", "fleet:kitpvp-ffa", true
	case "server:lobby":
		return "", "", true
	}
	return "", "", false
}

func (knownWorkloads) PlayerOnWorkload(_ platform.Claims, player string) bool { return player == here }

func credential(t *testing.T, key ed25519.PrivateKey, role, subject, uid string) string {
	t.Helper()
	token, err := platform.SignToken(key, platform.Claims{Role: role, Subject: subject, ServerUID: uid})
	require.NoError(t, err)
	return "Bearer " + token
}

func request[T any](msg *T, authorize func(http.Header)) *connect.Request[T] {
	r := connect.NewRequest(msg)
	authorize(r.Header())
	return r
}

func browser(t *testing.T, auth *webauth.Service, key ed25519.PrivateKey) func(http.Header) {
	t.Helper()
	const origin = "http://localhost"
	lobby := credential(t, key, "lobby", "server:lobby", "")
	issue := request(&v1.CreateLinkCodeRequest{Player: &v1.PlayerRef{Uuid: here, Name: "Tester"}},
		func(h http.Header) { h.Set("Authorization", lobby) })
	issued, err := auth.CreateLinkCode(t.Context(), issue)
	require.NoError(t, err)
	redeem := request(&v1.RedeemLinkCodeRequest{Code: issued.Msg.Code}, func(h http.Header) { h.Set("Origin", origin) })
	redeemed, err := auth.RedeemLinkCode(t.Context(), redeem)
	require.NoError(t, err)
	cookies := (&http.Response{Header: redeemed.Header()}).Cookies()
	require.NotEmpty(t, cookies)
	return func(h http.Header) {
		h.Set("Origin", origin)
		h.Set("Cookie", cookies[0].Name+"="+cookies[0].Value)
	}
}

func TestPreferenceRPCContracts(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		public, key, err := ed25519.GenerateKey(nil)
		require.NoError(t, err)
		_, webKey, err := ed25519.GenerateKey(nil)
		require.NoError(t, err)
		auth, err := webauth.New(webauth.Config{SigningKey: webKey, ServiceKey: public,
			Origin: "http://localhost", Store: webauth.NewMemoryStore()})
		require.NoError(t, err)
		browserAuth := browser(t, auth, key)
		var extra atomic.Int32
		_, handler := Handler(store, public, knownWorkloads{}, func(_ context.Context, player string) (int32, error) {
			if player == here {
				return extra.Load(), nil
			}
			return 0, nil
		}, nil)
		server := httptest.NewServer(auth.Middleware(handler))
		t.Cleanup(server.Close)
		client := nexusv1connect.NewPreferencesServiceClient(server.Client(), server.URL)
		gameAuth := func(role, subject, uid string) func(http.Header) {
			token := credential(t, key, role, subject, uid)
			return func(h http.Header) { h.Set("Authorization", token) }
		}
		bridge := gameAuth("server", "server:bridge", "current")
		kitpvp := gameAuth("server", "server:kitpvp", "current")
		lobby := gameAuth("lobby", "server:lobby", "current")
		ctx := t.Context()
		own := &v1.PreferenceScope{PlayerUuid: here, Namespace: "bridge.hotbar"}
		for _, test := range []struct {
			name  string
			scope *v1.PreferenceScope
			auth  func(http.Header)
			code  connect.Code
		}{
			{"off-server player", &v1.PreferenceScope{PlayerUuid: away, Namespace: "bridge.hotbar"}, bridge, connect.CodePermissionDenied},
			{"off-server lobby", &v1.PreferenceScope{PlayerUuid: away, Namespace: "bridge.hotbar"}, lobby, connect.CodePermissionDenied},
			{"wrong game", &v1.PreferenceScope{PlayerUuid: here, Namespace: "bedwars.quickbuy"}, bridge, connect.CodePermissionDenied},
			{"another game's kit", &v1.PreferenceScope{PlayerUuid: here, Namespace: "kitpvp.kit.classic"}, bridge, connect.CodePermissionDenied},
			{"off-server kit", &v1.PreferenceScope{PlayerUuid: away, Namespace: "kitpvp.kit.classic"}, kitpvp, connect.CodePermissionDenied},
			{"similar prefix", &v1.PreferenceScope{PlayerUuid: here, Namespace: "kitpvp-other.kit.classic"}, kitpvp, connect.CodePermissionDenied},
			{"another game's layout", &v1.PreferenceScope{PlayerUuid: here, Namespace: "duels.kit.classic"}, kitpvp, connect.CodePermissionDenied},
			{"group namespace through player scope", &v1.PreferenceScope{PlayerUuid: here, Namespace: "buildbattle.recent-themes"},
				gameAuth("server", "server:build-a", "current"), connect.CodePermissionDenied},
			{"stale workload", own, gameAuth("server", "server:bridge", "revoked"), connect.CodePermissionDenied},
			{"unbound workload", own, gameAuth("server", "server:bridge", ""), connect.CodePermissionDenied},
			{"other browser player", &v1.PreferenceScope{PlayerUuid: away, Namespace: "bridge.hotbar"}, browserAuth, connect.CodePermissionDenied},
			{"untrusted operator", own, gameAuth("admin", "admin:staff", ""), connect.CodePermissionDenied},
			{"anonymous", own, func(http.Header) {}, connect.CodeUnauthenticated},
			{"invalid namespace", &v1.PreferenceScope{PlayerUuid: here, Namespace: "../bridge"}, bridge, connect.CodeInvalidArgument},
		} {
			t.Run(test.name, func(t *testing.T) {
				_, err := client.ListPreferences(ctx, request(&v1.ListPreferencesRequest{Scope: test.scope}, test.auth))
				require.Equal(t, test.code, connect.CodeOf(err), err)
				_, err = client.PutPreference(ctx, request(&v1.PutPreferenceRequest{Scope: test.scope, Data: []byte("value")}, test.auth))
				require.Equal(t, test.code, connect.CodeOf(err), err)
			})
		}
		put := func(in *v1.PutPreferenceRequest) (*connect.Response[v1.PutPreferenceResponse], error) {
			in.Scope = own
			return client.PutPreference(ctx, request(in, bridge))
		}
		for _, test := range []struct {
			name string
			msg  *v1.PutPreferenceRequest
			code connect.Code
		}{
			{"oversized", &v1.PutPreferenceRequest{Data: make([]byte, maxDocumentBytes+1)}, connect.CodeInvalidArgument},
			{"negative version", &v1.PutPreferenceRequest{ExpectedVersion: -1}, connect.CodeInvalidArgument},
			{"negative slot", &v1.PutPreferenceRequest{Slot: -1}, connect.CodeInvalidArgument},
			{"extra slot without entitlement", &v1.PutPreferenceRequest{Slot: 1}, connect.CodeResourceExhausted},
		} {
			t.Run(test.name, func(t *testing.T) {
				_, err := put(test.msg)
				require.Equal(t, test.code, connect.CodeOf(err), err)
			})
		}
		first, err := put(&v1.PutPreferenceRequest{Data: bytes.Repeat([]byte("x"), maxDocumentBytes)})
		require.NoError(t, err)
		version := first.Msg.Document.Version
		require.Positive(t, version)
		_, err = put(&v1.PutPreferenceRequest{})
		require.Equal(t, connect.CodeAborted, connect.CodeOf(err))
		extra.Store(3)
		kit := &v1.PreferenceScope{PlayerUuid: here, Namespace: "kitpvp.kit.classic"}
		_, err = client.PutPreference(ctx, request(&v1.PutPreferenceRequest{Scope: kit, Data: []byte("102345678")}, kitpvp))
		require.NoError(t, err)
		kitLayout, err := client.ListPreferences(ctx, request(&v1.ListPreferencesRequest{Scope: kit}, kitpvp))
		require.NoError(t, err)
		require.EqualValues(t, 1, kitLayout.Msg.WritableSlots)
		require.Len(t, kitLayout.Msg.Documents, 1)
		require.Equal(t, "102345678", string(kitLayout.Msg.Documents[0].Data))
		_, err = client.DeletePreference(ctx, request(&v1.DeletePreferenceRequest{
			Scope: kit, ExpectedVersion: kitLayout.Msg.Documents[0].Version,
		}, kitpvp))
		require.NoError(t, err)
		_, err = put(&v1.PutPreferenceRequest{Slot: 3, Data: []byte("extra")})
		require.NoError(t, err)
		extra.Store(0)
		portable, err := client.ListPreferences(ctx, request(&v1.ListPreferencesRequest{
			Scope: &v1.PreferenceScope{Namespace: "bridge.hotbar"}}, browserAuth))
		require.NoError(t, err)
		require.Len(t, portable.Msg.Documents, 2)
		require.EqualValues(t, 1, portable.Msg.WritableSlots)

		// The same revision cannot be won by two concurrent writers.
		results := make(chan error, 2)
		var group sync.WaitGroup
		for range 2 {
			group.Go(func() {
				_, err := put(&v1.PutPreferenceRequest{ExpectedVersion: version, Data: []byte("changed")})
				results <- err
			})
		}
		group.Wait()
		close(results)
		var wins int
		for err := range results {
			if err == nil {
				wins++
			} else {
				require.Equal(t, connect.CodeAborted, connect.CodeOf(err), err)
			}
		}
		require.Equal(t, 1, wins)
		_, err = client.DeletePreference(ctx, request(&v1.DeletePreferenceRequest{Scope: own, ExpectedVersion: version}, bridge))
		require.Equal(t, connect.CodeAborted, connect.CodeOf(err))
		_, err = client.DeletePreference(ctx, request(&v1.DeletePreferenceRequest{
			Scope: own, Slot: 3, ExpectedVersion: portable.Msg.Documents[1].Version}, browserAuth))
		require.NoError(t, err)
		updated, err := client.ListPreferences(ctx, request(&v1.ListPreferencesRequest{Scope: own}, bridge))
		require.NoError(t, err)
		require.Len(t, updated.Msg.Documents, 1)
		_, err = client.DeletePreference(ctx, request(&v1.DeletePreferenceRequest{
			Scope: own, ExpectedVersion: updated.Msg.Documents[0].Version}, bridge))
		require.NoError(t, err)
		recreated, err := client.PutPreference(ctx, request(&v1.PutPreferenceRequest{Scope: own}, browserAuth))
		require.NoError(t, err)
		require.Greater(t, recreated.Msg.Document.Version, updated.Msg.Documents[0].Version)

		groupScope := &v1.PreferenceScope{Namespace: groupNamespace, ServerGroup: true}
		a := gameAuth("server", "server:build-a", "current")
		_, err = client.PutPreference(ctx, request(&v1.PutPreferenceRequest{Scope: groupScope, Data: []byte("castle")}, a))
		require.NoError(t, err)
		for _, test := range []struct {
			name  string
			auth  func(http.Header)
			count int
			code  connect.Code
		}{
			{"same fleet", gameAuth("server", "server:build-b", "current"), 1, 0},
			{"different fleet", gameAuth("server", "server:build-c", "current"), 0, 0},
			{"other game", bridge, 0, connect.CodePermissionDenied},
			{"browser", browserAuth, 0, connect.CodePermissionDenied},
		} {
			t.Run(test.name, func(t *testing.T) {
				got, err := client.ListPreferences(ctx, request(&v1.ListPreferencesRequest{Scope: groupScope}, test.auth))
				if test.code != 0 {
					require.Equal(t, test.code, connect.CodeOf(err), err)
					return
				}
				require.NoError(t, err)
				require.Len(t, got.Msg.Documents, test.count)
			})
		}
		// One game cannot consume another game's quota or reserve.
		for i := range maxGameNamespaces + 1 {
			namespace := &v1.PreferenceScope{PlayerUuid: here, Namespace: fmt.Sprintf("kitpvp.namespace-%d", i)}
			_, err := client.PutPreference(ctx, request(&v1.PutPreferenceRequest{Scope: namespace}, kitpvp))
			if i == maxGameNamespaces {
				require.Equal(t, connect.CodeResourceExhausted, connect.CodeOf(err), err)
			} else {
				require.NoError(t, err)
			}
		}
		for i := range maxUnreservedNamespaces - maxGameNamespaces {
			namespace := &v1.PreferenceScope{Namespace: fmt.Sprintf("game%d.setting", i)}
			_, err := client.PutPreference(ctx, request(&v1.PutPreferenceRequest{Scope: namespace}, browserAuth))
			if i == maxUnreservedNamespaces-maxGameNamespaces-1 {
				require.Equal(t, connect.CodeResourceExhausted, connect.CodeOf(err), err)
			} else {
				require.NoError(t, err)
			}
		}
		for _, name := range []string{localeNamespace, visibilityNamespace} {
			_, err = client.PutPreference(ctx, request(&v1.PutPreferenceRequest{Scope: &v1.PreferenceScope{PlayerUuid: here, Namespace: name}}, kitpvp))
			require.NoError(t, err)
		}

		list := &v1.ListPreferenceNamespacesRequest{}
		_, err = client.ListPreferenceNamespaces(ctx, request(list, lobby))
		require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
		_, err = client.ListPreferenceNamespaces(ctx, connect.NewRequest(list))
		require.Equal(t, connect.CodeUnauthenticated, connect.CodeOf(err))
		all, err := client.ListPreferenceNamespaces(ctx, request(list, browserAuth))
		require.NoError(t, err)
		require.Len(t, all.Msg.Namespaces, maxUnreservedNamespaces+2)
		require.Equal(t, own.Namespace, all.Msg.Namespaces[0].Namespace)
		clear := &v1.ClearPreferenceNamespaceRequest{Namespace: own.Namespace, ExpectedVersion: recreated.Msg.Document.Version}
		_, err = client.ClearPreferenceNamespace(ctx, request(clear, bridge))
		require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
		extra.Store(3)
		newSlot, err := client.PutPreference(ctx, request(&v1.PutPreferenceRequest{Scope: own, Slot: 1}, bridge))
		require.NoError(t, err)
		_, err = client.ClearPreferenceNamespace(ctx, request(clear, browserAuth))
		require.Equal(t, connect.CodeAborted, connect.CodeOf(err))
		clear.ExpectedVersion = newSlot.Msg.Document.Version
		_, err = client.ClearPreferenceNamespace(ctx, request(clear, browserAuth))
		require.NoError(t, err)
		_, err = client.ClearPreferenceNamespace(ctx, request(clear, browserAuth))
		require.NoError(t, err)
		remaining, err := client.ListPreferences(ctx, request(&v1.ListPreferencesRequest{Scope: own}, bridge))
		require.NoError(t, err)
		require.Empty(t, remaining.Msg.Documents)
	})
}

func TestLegacyNamespaceOverageLeavesRoomForOtherGamesAndSharedSettings(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		ctx := t.Context()
		owner := "player:" + here
		for i := range maxNamespaces {
			ns := fmt.Sprintf("kitpvp.legacy-%d", i)
			switch backend := store.(type) {
			case *MemoryStore:
				if backend.rows[owner] == nil {
					backend.rows[owner] = make(map[string]map[int32]document)
				}
				backend.version++
				backend.rows[owner][ns] = map[int32]document{0: {version: backend.version}}
			case *PostgresStore:
				_, err := backend.pool.Exec(ctx, `INSERT INTO preference_documents(owner_key, namespace, slot, data)
					VALUES ($1, $2, 0, ''::bytea)`, owner, ns)
				require.NoError(t, err)
			}
		}
		for _, ns := range []string{"prison.autosell", localeNamespace, visibilityNamespace} {
			_, err := store.put(ctx, scope{owner, ns}, document{data: []byte("setting")})
			require.NoError(t, err)
		}
		_, err := store.put(ctx, scope{owner, "kitpvp.new"}, document{})
		require.ErrorIs(t, err, errLimit)
		kept, err := store.list(ctx, scope{owner, "kitpvp.legacy-63"})
		require.NoError(t, err)
		require.Len(t, kept, 1)
		_, err = store.put(ctx, scope{owner, "kitpvp.legacy-63"}, document{version: kept[0].version})
		require.NoError(t, err)
	})
}
