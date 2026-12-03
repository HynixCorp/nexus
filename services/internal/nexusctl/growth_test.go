package nexusctl

import (
	"bytes"
	"context"
	"errors"
	"net/http/httptest"
	"testing"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/stretchr/testify/require"
)

const growthDeletePlayer = "10000000-0000-4000-8000-000000000001"

type testGrowthDeletion struct {
	nexusv1connect.UnimplementedGrowthServiceHandler
}

func (testGrowthDeletion) DeleteGrowthPlayerData(_ context.Context, req *connect.Request[v1.DeleteGrowthPlayerDataRequest]) (*connect.Response[v1.DeleteGrowthPlayerDataResponse], error) {
	if req.Header().Get("Authorization") != "Bearer operator-token" || req.Msg.PlayerUuid != growthDeletePlayer {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("unexpected player or credential"))
	}
	return connect.NewResponse(&v1.DeleteGrowthPlayerDataResponse{PlayerUuid: req.Msg.PlayerUuid}), nil
}

func TestGrowthDeletePlayerData(t *testing.T) {
	_, handler := nexusv1connect.NewGrowthServiceHandler(testGrowthDeletion{})
	server := httptest.NewServer(handler)
	defer server.Close()
	t.Setenv("NEXUS_TOKEN", "operator-token")
	t.Setenv("NEXUS_CONTROLPLANE_URL", server.URL)
	for _, tc := range []struct{ format, want string }{
		{"table", "Deleted growth data for"},
		{"json", `"playerUuid"`},
	} {
		t.Run(tc.format, func(t *testing.T) {
			var stdout, stderr bytes.Buffer
			err := Run(t.Context(), []string{"growth", "delete-player-data", "-confirm", "-o", tc.format, growthDeletePlayer}, &stdout, &stderr)
			require.NoError(t, err, stderr.String())
			require.Contains(t, stdout.String(), tc.want)
			require.Contains(t, stdout.String(), growthDeletePlayer)
		})
	}
}
