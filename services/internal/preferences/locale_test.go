package preferences

import (
	"crypto/ed25519"
	"net/http"
	"net/http/httptest"
	"testing"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/webauth"
	"github.com/stretchr/testify/require"
)

func TestShareLocaleAcrossWorkloadsAndWeb(t *testing.T) {
	public, key, err := ed25519.GenerateKey(nil)
	require.NoError(t, err)
	_, webKey, err := ed25519.GenerateKey(nil)
	require.NoError(t, err)
	web, err := webauth.New(webauth.Config{SigningKey: webKey, ServiceKey: public,
		Origin: "http://localhost", Store: webauth.NewMemoryStore()})
	require.NoError(t, err)
	_, handler := Handler(NewMemoryStore(), public, knownWorkloads{}, nil, nil)
	server := httptest.NewServer(web.Middleware(handler))
	t.Cleanup(server.Close)
	client := nexusv1connect.NewPreferencesServiceClient(server.Client(), server.URL)
	webAuth := browser(t, web, key)
	workloadAuth := func(role, subject string) func(http.Header) {
		signed := credential(t, key, role, subject, "current")
		return func(h http.Header) { h.Set("Authorization", signed) }
	}
	kitpvp := workloadAuth("server", "server:kitpvp")
	bridge := workloadAuth("server", "server:bridge")
	lobby := workloadAuth("lobby", "server:lobby")
	scope := &v1.PreferenceScope{PlayerUuid: here, Namespace: "ui.locale"}
	ctx := t.Context()

	first, err := client.PutPreference(ctx, request(&v1.PutPreferenceRequest{Scope: scope, Data: []byte("pt_BR")}, kitpvp))
	require.NoError(t, err)
	browserScope := &v1.PreferenceScope{Namespace: "ui.locale"}
	initial, err := client.ListPreferences(ctx, request(&v1.ListPreferencesRequest{Scope: browserScope}, webAuth))
	require.NoError(t, err)
	require.Len(t, initial.Msg.Documents, 1)
	require.Equal(t, "pt_BR", string(initial.Msg.Documents[0].Data))
	updated, err := client.PutPreference(ctx, request(&v1.PutPreferenceRequest{
		Scope: browserScope, ExpectedVersion: first.Msg.Document.Version, Data: []byte("fr_FR"),
	}, webAuth))
	require.NoError(t, err)
	for _, viewer := range []func(http.Header){bridge, lobby} {
		found, err := client.ListPreferences(ctx, request(&v1.ListPreferencesRequest{Scope: scope}, viewer))
		require.NoError(t, err)
		require.Len(t, found.Msg.Documents, 1)
		require.Equal(t, updated.Msg.Document.Version, found.Msg.Documents[0].Version)
		require.Equal(t, "fr_FR", string(found.Msg.Documents[0].Data))
	}

	for _, tc := range []struct {
		name  string
		scope *v1.PreferenceScope
		auth  func(http.Header)
	}{
		{"another player's locale from browser", &v1.PreferenceScope{Namespace: "ui.locale", PlayerUuid: away}, webAuth},
		{"off-server player's locale", &v1.PreferenceScope{Namespace: "ui.locale", PlayerUuid: away}, bridge},
		{"locale as a group document", &v1.PreferenceScope{Namespace: "ui.locale", ServerGroup: true}, kitpvp},
		{"unlisted UI namespace", &v1.PreferenceScope{Namespace: "ui.theme", PlayerUuid: here}, kitpvp},
	} {
		t.Run(tc.name, func(t *testing.T) {
			_, err := client.ListPreferences(ctx, request(&v1.ListPreferencesRequest{Scope: tc.scope}, tc.auth))
			require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
			_, err = client.PutPreference(ctx, request(&v1.PutPreferenceRequest{Scope: tc.scope, Data: []byte("de_DE")}, tc.auth))
			require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
		})
	}
}
