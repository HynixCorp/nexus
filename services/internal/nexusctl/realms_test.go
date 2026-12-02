package nexusctl

import (
	"bytes"
	"context"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
)

type realmDirectory struct {
	nexusv1connect.UnimplementedServerServiceHandler
}

func (realmDirectory) ListServers(_ context.Context, req *connect.Request[v1.ListServersRequest]) (*connect.Response[v1.ListServersResponse], error) {
	if !req.Msg.OfficialOnly || req.Header().Get("Authorization") != "Bearer test-token" {
		return nil, connect.NewError(connect.CodePermissionDenied, nil)
	}
	response := &v1.ListServersResponse{}
	if req.Msg.GetPage().GetPageToken() == "" {
		response.Servers = []*v1.Server{{Id: "srv-kit", Slug: "kit", Tags: []string{"official-realm"}}}
		response.NextPageToken = "next"
	} else {
		response.Servers = []*v1.Server{{Id: "srv-prison", Slug: "prison-one", Tags: []string{"official-realm"},
			Phase: v1.ServerPhase_SERVER_PHASE_READY, OnlinePlayers: 7, MaxPlayers: 60}}
	}
	return connect.NewResponse(response), nil
}

func TestRealmCLI(t *testing.T) {
	mux := http.NewServeMux()
	mux.Handle(nexusv1connect.NewServerServiceHandler(realmDirectory{}))
	server := httptest.NewServer(mux)
	defer server.Close()
	t.Setenv("NEXUS_CONTROLPLANE_URL", server.URL)
	t.Setenv("NEXUS_TOKEN", "test-token")
	for _, tc := range []struct {
		args []string
		want []string
	}{
		{[]string{"realms", "list"}, []string{"srv-kit", "srv-prison", "7/60"}},
		{[]string{"realms", "status", "-o", "json", "prison-one"}, []string{`"srv-prison"`, `"prison-one"`, `"phase"`}},
		{[]string{"realms", "status", "srv-prison"}, []string{"srv-prison", "READY"}},
	} {
		var stdout, stderr bytes.Buffer
		if err := Run(t.Context(), tc.args, &stdout, &stderr); err != nil {
			t.Fatalf("%v: %v (%s)", tc.args, err, stderr.String())
		}
		for _, want := range tc.want {
			if !strings.Contains(stdout.String(), want) {
				t.Fatalf("%v: expected %q in %s", tc.args, want, stdout.String())
			}
		}
	}
}
